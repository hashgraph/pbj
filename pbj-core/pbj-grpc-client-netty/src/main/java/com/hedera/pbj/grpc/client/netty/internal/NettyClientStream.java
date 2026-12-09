// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.GrpcHeaderNames;
import com.hedera.pbj.grpc.common.client.ClientStreamTransport;
import com.hedera.pbj.grpc.common.client.GrpcClientCall;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.util.AsciiString;
import io.netty.util.concurrent.EventExecutor;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * The Netty side of one client call: an HTTP/2 stream on the client's connection, driven by a {@link GrpcClientCall}.
 *
 * <p>The stream is created before its connection is ready. Its writes go on its own queue, drained in order on the
 * connection's event loop once the stream is {@linkplain #connected attached}; if connecting fails, the queue is
 * dropped and the call fails with {@code UNAVAILABLE}. Send methods may be called from any thread and never block.
 *
 * <p>Outbound backpressure counts the bytes of request messages not yet written to the socket. Application threads
 * wait in {@link #awaitWritable()} while that count is above the limit; the call fails if one waits longer than the
 * write timeout. On any Netty event loop nothing waits; the call fails if the count passes twice the limit.
 *
 * <p>Inbound credit for a whole reply is returned only once the application has handled it ({@link #messageConsumed});
 * see {@link com.hedera.pbj.grpc.common.InboundCredit} for the bytes of a partial reply. Credit from other threads is
 * added up and returned by one event loop task.
 *
 * <p>Transparent re-dispatch: until its request headers are written to the socket, the server has never seen the
 * stream, so if it cannot be opened (the connection got {@code GOAWAY} or closed, or a stream waiting for the server's
 * {@code MAX_CONCURRENT_STREAMS} was failed by {@code GOAWAY}), it moves to a new connection rather than failing the
 * call. Until then it keeps what it has written (headers, messages, half-close) to write again there. Once the headers
 * are written it never moves, so a call that may have reached the server is never sent twice. All connections of a
 * client share one event loop, so the stream keeps its event loop, callback executor and deadline when it moves.
 */
final class NettyClientStream implements ClientStreamTransport {
    private static final AsciiString USER_AGENT = AsciiString.cached("user-agent");
    private static final AsciiString USER_AGENT_VALUE = AsciiString.cached("pbj-grpc-client-netty");
    private static final AsciiString HTTP = AsciiString.cached("http");
    private static final AsciiString HTTPS = AsciiString.cached("https");
    private static final AsciiString STATUS_OK = AsciiString.cached("200");

    /** How many times a stream may move to a new connection before its call fails. */
    static final int MAX_REDISPATCHES = 4;

    private final EventExecutor eventLoop;
    private final Executor callbackExecutor;
    private final AsciiString scheme;
    private final ClientSettings settings;
    private final long maxPendingBytes;
    private final long writeTimeoutNanos;
    private final Consumer<NettyClientStream> onFinished;
    private final Consumer<NettyClientStream> redispatcher;

    /** How long the call may receive nothing before it fails, or 0 for no limit. */
    private final long idleTimeoutNanos;

    private final Runnable idleCheck = this::checkIdle;

    /** Writes not yet run, drained in order on the event loop once attached. */
    private final Queue<Write> writes = new ConcurrentLinkedQueue<>();

    private final AtomicBoolean drainScheduled = new AtomicBoolean();
    private final Runnable drainTask = this::drainScheduled;

    /** Bytes of request messages queued or handed to Netty and not yet written to the socket, or dropped. */
    private final AtomicLong pendingBytes = new AtomicLong();

    /** Inbound credit from other threads not yet returned on the event loop. */
    private final AtomicInteger pendingCredit = new AtomicInteger();

    private final Runnable returnCredit = this::returnPendingCredit;

    /** Application threads waiting in {@link #awaitWritable()}. */
    private final Queue<Thread> waiters = new ConcurrentLinkedQueue<>();

    private final AtomicBoolean finished = new AtomicBoolean();

    /** Set once nothing more may be written: cancelled, failed or the stream closed. */
    private volatile boolean closed;

    /** The connection, once ready. Set on the event loop. */
    @Nullable
    private volatile ClientHttp2Handler handler;

    /** The call; set before it starts. */
    private GrpcClientCall<?, ?> call;

    /** The idle timeout check, while one is scheduled. */
    @Nullable
    private volatile Future<?> idleFuture;

    // Event loop only.
    private int streamId;
    private boolean headersReceived;
    private long resetCode = -1;

    /** Whether the request headers were written to the socket, so the server may have seen the stream. */
    private boolean committed;

    /** Writes run on the current connection before the stream was committed, kept to write again if it moves. */
    private final List<Write> replay = new ArrayList<>();

    /** Writes to run again first, on the next connection, after the stream moved. */
    private final Deque<Write> retry = new ArrayDeque<>();

    private int redispatches;

    /** When the stream was opened or last received anything, for the idle timeout. */
    private long lastInboundNanos;

    /**
     * Create a stream for a call.
     *
     * @param eventLoop the event loop of the connection the stream will be on
     * @param callbackExecutor the executor for the call's reply callbacks
     * @param settings the client settings
     * @param onFinished called once when the stream is finished with, to stop tracking it
     * @param redispatcher called on the event loop to find a new connection for a stream that never reached the
     *     server, which must then call {@link #connected}
     */
    NettyClientStream(
            @NonNull final EventExecutor eventLoop,
            @NonNull final Executor callbackExecutor,
            @NonNull final ClientSettings settings,
            @NonNull final Consumer<NettyClientStream> onFinished,
            @NonNull final Consumer<NettyClientStream> redispatcher) {
        this.eventLoop = requireNonNull(eventLoop);
        this.callbackExecutor = requireNonNull(callbackExecutor);
        this.settings = requireNonNull(settings);
        this.scheme = settings.sslContext() == null ? HTTP : HTTPS;
        this.maxPendingBytes = settings.maxPendingOutboundBytesPerStream();
        this.writeTimeoutNanos = settings.writeTimeout().toNanos();
        this.onFinished = requireNonNull(onFinished);
        this.redispatcher = requireNonNull(redispatcher);
        this.idleTimeoutNanos =
                settings.idleTimeout() == null ? 0 : settings.idleTimeout().toNanos();
    }

    /**
     * Set the call this stream serves. Must be called before the call starts.
     *
     * @param clientCall the call
     */
    void bind(@NonNull final GrpcClientCall<?, ?> clientCall) {
        this.call = requireNonNull(clientCall);
    }

    /** Cancel the call, as the application would. May be called from any thread. */
    void cancelCall() {
        call.cancel();
    }

    /**
     * The connection is ready, or failed. Attaches this stream to it and runs the queued writes, or fails the call.
     * May be called from any thread; the work runs on the event loop.
     *
     * @param connection the connection, or null if connecting failed
     * @param failure why connecting failed, or null
     */
    void connected(@Nullable final ClientHttp2Handler connection, @Nullable final Throwable failure) {
        runOnEventLoop(() -> {
            if (closed) {
                // Cancelled or failed while connecting: nothing is sent.
                releaseKept();
                abortWrites();
                finish();
            } else if (connection != null) {
                handler = connection;
                drainWrites();
            } else {
                connectFailed(failure);
            }
        });
    }

    private void connectFailed(@Nullable final Throwable failure) {
        markClosed();
        releaseKept();
        abortWrites();
        call.onTransportError(GrpcStatus.UNAVAILABLE, failure);
        finish();
    }

    // -----------------------------------------------------------------------------------------------------------------
    // ClientStreamTransport

    @Override
    public void sendHeaders(@NonNull final Iterable<Map.Entry<String, String>> headers) {
        final Http2Headers http2Headers = new DefaultHttp2Headers(true, 10);
        for (final Map.Entry<String, String> header : headers) {
            http2Headers.add(header.getKey(), header.getValue());
        }
        if (http2Headers.authority() == null) {
            http2Headers.authority(settings.authority());
        }
        http2Headers.scheme(scheme);
        http2Headers.add(USER_AGENT, USER_AGENT_VALUE);
        write(new HeadersWrite(http2Headers));
    }

    @Override
    public void awaitWritable() {
        if (NettyThreads.isEventLoop() || pendingBytes.get() <= maxPendingBytes || closed) {
            return;
        }
        final Thread current = Thread.currentThread();
        final long deadline = System.nanoTime() + writeTimeoutNanos;
        // Register before checking again, so a write completing in between always wakes this thread.
        waiters.add(current);
        try {
            while (pendingBytes.get() > maxPendingBytes && !closed) {
                final long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    fail(new TimeoutException("Timed out waiting to send a request: the server is not reading"));
                    return;
                }
                if (current.isInterrupted()) {
                    // Keep the interrupt for the application; stop waiting.
                    return;
                }
                LockSupport.parkNanos(this, remaining);
            }
        } finally {
            waiters.remove(current);
        }
    }

    @Override
    public void sendMessage(@NonNull final Bytes payload, final boolean compressed, final boolean endOfStream) {
        if (closed) {
            return;
        }
        final int length = (int) payload.length();
        final int size = GrpcDeframer.PREFIX_LENGTH + length;
        final long pending = pendingBytes.addAndGet(size);
        if (pending > 2 * maxPendingBytes && NettyThreads.isEventLoop()) {
            // An event loop cannot wait, and the server is far behind: give up on this call.
            pendingBytes.addAndGet(-size);
            fail(new IOException("Too many request bytes waiting to be sent: the server is not reading"));
            return;
        }
        final ByteBuf buf = settings.allocator().buffer(size);
        try {
            buf.writeByte(compressed ? 1 : 0);
            buf.writeInt(length);
            payload.writeTo(buf.nioBuffer(buf.writerIndex(), length));
            buf.writerIndex(buf.writerIndex() + length);
        } catch (final RuntimeException e) {
            buf.release();
            written(size);
            throw e;
        }
        write(new MessageWrite(buf, size, endOfStream));
    }

    @Override
    public void halfClose() {
        write(new HalfCloseWrite());
    }

    @Override
    public void cancel() {
        markClosed();
        write(new ResetWrite());
    }

    @NonNull
    @Override
    public Executor callbackExecutor() {
        return callbackExecutor;
    }

    @Override
    public void messageConsumed(final int wireBytes) {
        if (wireBytes <= 0) {
            return;
        }
        if (eventLoop.inEventLoop()) {
            consumeBytes(wireBytes);
        } else if (pendingCredit.getAndAdd(wireBytes) == 0) {
            try {
                eventLoop.execute(returnCredit);
            } catch (final RejectedExecutionException e) {
                // The event loop has stopped, so the connection is gone and its credit no longer matters.
                pendingCredit.set(0);
            }
        }
    }

    /** Request bytes queued or handed to Netty and not yet written or dropped, for tests. */
    long pendingOutboundBytes() {
        return pendingBytes.get();
    }

    private void returnPendingCredit() {
        final int credit = pendingCredit.getAndSet(0);
        if (credit > 0) {
            consumeBytes(credit);
        }
    }

    private void consumeBytes(final int bytes) {
        final ClientHttp2Handler connection = handler;
        if (connection != null && streamId > 0) {
            connection.consumeBytes(streamId, bytes);
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Inbound, from the connection on the event loop

    /**
     * The connection gave the stream an id, before writing its headers. Event loop only.
     *
     * @param id the stream id
     */
    void opened(final int id) {
        streamId = id;
        if (idleTimeoutNanos > 0) {
            lastInboundNanos = System.nanoTime();
            if (idleFuture == null) {
                scheduleIdleCheck(idleTimeoutNanos);
            }
        }
    }

    /**
     * The request headers were written to the socket, so the server may have seen the stream: from now on it stays on
     * this connection. Event loop only.
     *
     * @param id the stream id the headers were written for
     */
    void headersWritten(final int id) {
        if (id != streamId || committed) {
            return;
        }
        committed = true;
        // Nothing will be written again: release what was kept for that.
        for (final Write write : replay) {
            write.committed();
        }
        replay.clear();
    }

    /** Response headers, or trailers if headers were already received. */
    void onHeaders(@NonNull final Http2Headers headers, final boolean endOfStream) {
        if (idleTimeoutNanos > 0) {
            lastInboundNanos = System.nanoTime();
        }
        if (headersReceived) {
            call.onTrailers(new ResponseHeaders(headers));
            return;
        }
        headersReceived = true;
        final CharSequence status = headers.status();
        if (status != null && !STATUS_OK.contentEquals(status) && headers.get(GrpcHeaderNames.GRPC_STATUS) == null) {
            // Not a gRPC response, for example a proxy error: fail with the status gRPC gives the HTTP status.
            call.onTransportError(httpStatusToGrpc(status), new IOException("HTTP status " + status));
            resetNow();
            return;
        }
        call.onHeaders(new ResponseHeaders(headers));
        if (endOfStream && !call.isCompleted()) {
            call.onData(EmptyInput.INSTANCE, true);
        }
    }

    /** Response bytes from a DATA frame. */
    void onData(@NonNull final GrpcDeframer.Input data, final boolean endOfStream) {
        if (idleTimeoutNanos > 0) {
            lastInboundNanos = System.nanoTime();
        }
        call.onData(data, endOfStream);
    }

    /** The server reset the stream. Its close follows. */
    void onReset(final long errorCode) {
        resetCode = errorCode;
    }

    /**
     * The stream closed or will never open: normally, by a reset, or with the connection. Fails the call if it has not
     * ended, or moves it to a new connection if the server never saw it.
     */
    void onClosed() {
        if (resetCode < 0 && canRedispatch()) {
            // Closed with its connection, or by GOAWAY, before the headers were written.
            redispatch();
            return;
        }
        markClosed();
        releaseKept();
        finish();
        if (!call.isCompleted()) {
            if (resetCode >= 0) {
                call.onTransportError(
                        resetCodeToGrpc(resetCode),
                        new IOException("Stream reset by the server with HTTP/2 error code " + resetCode));
            } else {
                call.onTransportError(GrpcStatus.UNAVAILABLE, new IOException("Connection closed"));
            }
        }
    }

    /**
     * The stream could not be opened, or its headers were never written, so the server never saw it: move it to a new
     * connection, or fail the call if it has moved too often.
     */
    void onStartFailed(@Nullable final Throwable cause) {
        if (canRedispatch()) {
            redispatch();
            return;
        }
        markClosed();
        releaseKept();
        finish();
        call.onTransportError(GrpcStatus.UNAVAILABLE, cause);
    }

    /** Whether the stream may move to a new connection: the server never saw it and the call is still going. */
    private boolean canRedispatch() {
        return !closed && !committed && redispatches < MAX_REDISPATCHES && !call.isCompleted();
    }

    /**
     * Move to a new connection: write everything written so far again there, before anything not yet written. The
     * connection is found in a later event loop task, never inside the current connection's callbacks.
     */
    private void redispatch() {
        redispatches++;
        streamId = 0;
        handler = null;
        for (int i = replay.size() - 1; i >= 0; i--) {
            retry.addFirst(replay.get(i));
        }
        replay.clear();
        try {
            eventLoop.execute(() -> {
                if (closed) {
                    // Cancelled meanwhile: no new connection is needed.
                    releaseKept();
                    finish();
                } else {
                    redispatcher.accept(this);
                }
            });
        } catch (final RejectedExecutionException e) {
            // The event loop has stopped: the client is closing.
            connectFailed(e);
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Idle timeout

    private void scheduleIdleCheck(final long delayNanos) {
        try {
            idleFuture = eventLoop.schedule(idleCheck, delayNanos, TimeUnit.NANOSECONDS);
        } catch (final RejectedExecutionException e) {
            // The event loop has stopped, which ends the call anyway.
        }
    }

    /** Fail the call if nothing was received for the idle timeout. Event loop only. */
    private void checkIdle() {
        idleFuture = null;
        if (closed) {
            return;
        }
        final long remaining = lastInboundNanos + idleTimeoutNanos - System.nanoTime();
        if (remaining > 0) {
            scheduleIdleCheck(remaining);
        } else {
            fail(new TimeoutException(
                    "No response received for " + TimeUnit.NANOSECONDS.toMillis(idleTimeoutNanos) + " ms"));
        }
    }

    // -----------------------------------------------------------------------------------------------------------------

    /** Send nothing more, and release every waiting sender. */
    private void markClosed() {
        closed = true;
        final Future<?> idle = idleFuture;
        if (idle != null) {
            idle.cancel(false);
        }
        for (final Thread thread : waiters) {
            LockSupport.unpark(thread);
        }
    }

    /** Release the writes kept for writing again. Event loop only. */
    private void releaseKept() {
        for (final Write write : replay) {
            write.abort();
        }
        replay.clear();
        Write write;
        while ((write = retry.poll()) != null) {
            write.abort();
        }
    }

    private void finish() {
        if (finished.compareAndSet(false, true)) {
            onFinished.accept(this);
        }
    }

    /** The server is not reading: fail the call and reset the stream. */
    private void fail(@NonNull final Exception cause) {
        markClosed();
        // The real cause first, so the stream closing after the reset cannot report a generic one.
        call.onTransportError(GrpcStatus.UNAVAILABLE, cause);
        write(new ResetWrite());
    }

    /** Reset the stream now. Event loop only. */
    private void resetNow() {
        markClosed();
        new ResetWrite().run();
    }

    /** A request message's bytes left this stream: written, failed or dropped. */
    private void written(final int size) {
        if (pendingBytes.addAndGet(-size) <= maxPendingBytes) {
            for (final Thread thread : waiters) {
                LockSupport.unpark(thread);
            }
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Write queue

    /**
     * Run a write on the event loop, after any writes already queued. Runs it at once when called on the event loop
     * with nothing queued and the connection ready.
     */
    private void write(@NonNull final Write write) {
        if (eventLoop.inEventLoop() && handler != null && writes.isEmpty() && retry.isEmpty()) {
            runWrite(write);
            return;
        }
        writes.add(write);
        if (closed && handler == null) {
            // Connecting failed, maybe while this write was being prepared, and nothing will drain the queue.
            abortWrites();
            return;
        }
        if (drainScheduled.compareAndSet(false, true)) {
            try {
                eventLoop.execute(drainTask);
            } catch (final RejectedExecutionException e) {
                // The event loop has stopped, so the connection is gone.
                drainScheduled.set(false);
                abortWrites();
                markClosed();
            }
        }
    }

    private void drainScheduled() {
        drainScheduled.set(false);
        drainWrites();
    }

    /**
     * Run every write to run again, then every queued write, in order, while the stream has a connection. Event loop
     * only.
     */
    private void drainWrites() {
        if (handler == null) {
            if (closed) {
                // Connecting failed: drop what was queued after the failure.
                abortWrites();
            }
            // Otherwise not connected yet, or moving to a new connection; connected() drains.
            return;
        }
        while (handler != null) {
            Write write = retry.poll();
            if (write == null) {
                write = writes.poll();
            }
            if (write == null) {
                return;
            }
            runWrite(write);
        }
    }

    /** Run a write on the current connection. It may move the stream to a new connection. Event loop only. */
    private void runWrite(@NonNull final Write write) {
        final ClientHttp2Handler connection = requireNonNull(handler);
        if (!committed && write.keptUntilCommitted()) {
            // Kept first, so it is written again if the stream moves while it runs.
            replay.add(write);
        }
        try {
            write.run();
        } catch (final RuntimeException e) {
            // Not a connection failure: fail the call rather than move it.
            replay.remove(write);
            write.abort();
            redispatches = MAX_REDISPATCHES;
            onStartFailed(e);
        }
        connection.requestFlush();
    }

    /** Drop every queued write, releasing its buffer. */
    private void abortWrites() {
        Write write;
        while ((write = writes.poll()) != null) {
            write.abort();
        }
    }

    private void runOnEventLoop(@NonNull final Runnable task) {
        if (eventLoop.inEventLoop()) {
            task.run();
            return;
        }
        try {
            eventLoop.execute(task);
        } catch (final RejectedExecutionException e) {
            // The event loop has stopped: nothing can be sent, so fail here.
            connectFailed(e);
        }
    }

    /** Whether frames may still be sent on the stream. Event loop only. */
    private boolean canSend() {
        return !closed && streamId > 0;
    }

    /** A write for the event loop, which releases what it holds if it is dropped. */
    private interface Write extends Runnable {
        /** Drop the write without running it, or without running it again. */
        default void abort() {}

        /** Whether the write is kept to run again until the stream is committed. */
        default boolean keptUntilCommitted() {
            return true;
        }

        /** The stream was committed after this write ran, so it will not run again. */
        default void committed() {}
    }

    /** Open the stream with the request headers. */
    private final class HeadersWrite implements Write {
        private final Http2Headers headers;

        HeadersWrite(@NonNull final Http2Headers headers) {
            this.headers = headers;
        }

        @Override
        public void run() {
            if (!closed) {
                requireNonNull(handler).createStream(NettyClientStream.this, headers);
            }
        }
    }

    /**
     * One framed request message, which owns its buffer until written or dropped. Before the stream is committed it
     * writes a copy that shares the buffer and keeps the buffer, so it can be written again on another connection.
     */
    private final class MessageWrite implements Write {
        private final ByteBuf buf;
        private final int size;
        private final boolean endOfStream;

        MessageWrite(@NonNull final ByteBuf buf, final int size, final boolean endOfStream) {
            this.buf = buf;
            this.size = size;
            this.endOfStream = endOfStream;
        }

        @Override
        public void run() {
            if (!canSend()) {
                replay.remove(this);
                abort();
                return;
            }
            if (committed) {
                requireNonNull(handler).writeData(streamId, buf, endOfStream, () -> written(size));
            } else {
                // Kept in the replay list, which releases the buffer and counts it written once committed. Until
                // then the bytes count against the pending limit, so senders wait while the stream is not open.
                requireNonNull(handler).writeData(streamId, buf.retainedDuplicate(), endOfStream, () -> {});
            }
        }

        @Override
        public void abort() {
            buf.release();
            written(size);
        }

        @Override
        public void committed() {
            abort();
        }
    }

    /** End the request stream. */
    private final class HalfCloseWrite implements Write {
        @Override
        public void run() {
            if (canSend()) {
                requireNonNull(handler).writeData(streamId, Unpooled.EMPTY_BUFFER, true, () -> {});
            }
        }
    }

    /** RST_STREAM CANCEL, if the stream was opened. */
    private final class ResetWrite implements Write {
        @Override
        public boolean keptUntilCommitted() {
            return false;
        }

        @Override
        public void run() {
            final ClientHttp2Handler connection = handler;
            if (streamId > 0 && connection != null) {
                // Closing the stream releases what was kept.
                connection.resetStream(NettyClientStream.this, streamId);
            } else {
                // Never opened: nothing to reset.
                releaseKept();
                finish();
            }
        }

        @Override
        public void abort() {
            finish();
        }
    }

    // -----------------------------------------------------------------------------------------------------------------

    /** The gRPC status of an HTTP status that is not 200, as gRPC clients map it. */
    @NonNull
    static GrpcStatus httpStatusToGrpc(@NonNull final CharSequence httpStatus) {
        return switch (httpStatus.toString()) {
            case "400" -> GrpcStatus.INTERNAL;
            case "401" -> GrpcStatus.UNAUTHENTICATED;
            case "403" -> GrpcStatus.PERMISSION_DENIED;
            case "404" -> GrpcStatus.UNIMPLEMENTED;
            case "429", "502", "503", "504" -> GrpcStatus.UNAVAILABLE;
            default -> GrpcStatus.UNKNOWN;
        };
    }

    /** The gRPC status of a stream reset by the server, as gRPC clients map it. */
    @NonNull
    static GrpcStatus resetCodeToGrpc(final long errorCode) {
        if (errorCode == Http2Error.CANCEL.code()) {
            return GrpcStatus.CANCELLED;
        } else if (errorCode == Http2Error.REFUSED_STREAM.code()) {
            return GrpcStatus.UNAVAILABLE;
        } else if (errorCode == Http2Error.ENHANCE_YOUR_CALM.code()) {
            return GrpcStatus.RESOURCE_EXHAUSTED;
        } else {
            return GrpcStatus.INTERNAL;
        }
    }

    /** No bytes, to end a response that had no trailers. */
    private static final class EmptyInput implements GrpcDeframer.Input {
        static final EmptyInput INSTANCE = new EmptyInput();

        @Override
        public int available() {
            return 0;
        }

        @Override
        public int read() {
            throw new IllegalStateException("No bytes");
        }

        @Override
        public void read(final byte[] destination, final int offset, final int length) {
            throw new IllegalStateException("No bytes");
        }
    }
}
