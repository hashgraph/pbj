// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.server.GrpcServerCall;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.common.server.GrpcWebServerCall;
import com.hedera.pbj.grpc.common.server.ServerStreamCall;
import com.hedera.pbj.grpc.common.server.ServerStreamTransport;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.util.concurrent.EventExecutor;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * The Netty side of one gRPC or gRPC-Web server stream. Owned by the connection's {@link GrpcHttp2Handler} and driven
 * by a {@link GrpcServerCall} or a {@link GrpcWebServerCall}. A gRPC-Web stream writes its headers with CORS headers, its
 * messages in the negotiated transfer mode, and its status as a final trailer frame in the body, or as a
 * Trailers-Only response if it sent no message.
 *
 * <p>Send methods may be called from any thread and never block: work for the event loop is handed to the handler,
 * which runs it at once on the event loop, or queues it for the event loop in order. Outbound backpressure counts the
 * bytes of response messages not yet written to the socket. Application threads wait in {@link #awaitWritable()}
 * while that count is above the per-stream limit, and the stream is cancelled if one waits longer than the write
 * timeout. On any Netty event loop, this stream's or another's, nothing waits; the stream is cancelled if the
 * count passes twice the limit.
 *
 * <p>Cancelling the call has two parts. The call is ended as cancelled at once, wherever the cancellation is found,
 * so a later completion by the application cannot win. Telling the application (the response subscription's
 * {@code cancel()} and the request pipeline's {@code onError}) runs application code, so in offload modes it happens
 * on the stream's callback executor, never on the event loop.
 *
 * <p>Inbound credit returned by {@link #messageConsumed(int)} from other threads is added up and returned to the
 * HTTP/2 flow controller by one event loop task.
 */
final class NettyServerStream implements ServerStreamTransport {
    private final GrpcHttp2Handler handler;
    private final Http2Stream stream;
    private final EventExecutor eventLoop;
    private final Executor callbackExecutor;
    private final boolean direct;
    private final long maxPendingBytes;
    private final long writeTimeoutNanos;

    /** The gRPC-Web response format, or null for native gRPC. */
    @Nullable
    private final GrpcWebFormat web;

    /** Bytes of response messages handed to Netty and not yet written to the socket, or dropped. */
    private final AtomicLong pendingBytes = new AtomicLong();

    /** Inbound credit from other threads not yet returned on the event loop. */
    private final AtomicInteger pendingCredit = new AtomicInteger();

    private final Runnable returnCredit = this::returnPendingCredit;

    /** Application threads waiting in {@link #awaitWritable()}. */
    private final Queue<Thread> waiters = new ConcurrentLinkedQueue<>();

    /** Set once the stream is closed, reset or failed; nothing more is written. */
    private volatile boolean closed;

    /** Set once the trailers are queued; no message follows them, so writers stop waiting. */
    private volatile boolean trailersQueued;

    /** The call; set on the event loop before the call starts. */
    private volatile ServerStreamCall call;

    /**
     * Create a stream.
     *
     * @param handler the connection's handler
     * @param stream the HTTP/2 stream
     * @param callbackExecutor the executor for the call's application callbacks
     * @param maxPendingBytes the outbound bytes above which application writes wait
     * @param writeTimeoutNanos how long an application write may wait before the stream is cancelled
     */
    NettyServerStream(
            @NonNull final GrpcHttp2Handler handler,
            @NonNull final Http2Stream stream,
            @NonNull final Executor callbackExecutor,
            final long maxPendingBytes,
            final long writeTimeoutNanos) {
        this(handler, stream, callbackExecutor, maxPendingBytes, writeTimeoutNanos, null);
    }

    /**
     * Create a stream.
     *
     * @param handler the connection's handler
     * @param stream the HTTP/2 stream
     * @param callbackExecutor the executor for the call's application callbacks
     * @param maxPendingBytes the outbound bytes above which application writes wait
     * @param writeTimeoutNanos how long an application write may wait before the stream is cancelled
     * @param web the gRPC-Web response format, or null for native gRPC
     */
    NettyServerStream(
            @NonNull final GrpcHttp2Handler handler,
            @NonNull final Http2Stream stream,
            @NonNull final Executor callbackExecutor,
            final long maxPendingBytes,
            final long writeTimeoutNanos,
            @Nullable final GrpcWebFormat web) {
        this.web = web;
        this.handler = requireNonNull(handler);
        this.stream = requireNonNull(stream);
        this.eventLoop = handler.eventLoop();
        this.callbackExecutor = requireNonNull(callbackExecutor);
        this.direct = callbackExecutor == GrpcServiceOptions.DIRECT_EXECUTOR;
        this.maxPendingBytes = maxPendingBytes;
        this.writeTimeoutNanos = writeTimeoutNanos;
    }

    /** Start the call. Called on the event loop. */
    void start(@NonNull final ServerStreamCall serverCall) {
        this.call = requireNonNull(serverCall);
        serverCall.start();
    }

    /** Deliver request data to the call. Called on the event loop. */
    void onData(@NonNull final GrpcDeframer.Input data, final boolean endOfStream) {
        call.onData(data, endOfStream);
    }

    /**
     * The HTTP/2 stream closed: by a reset from the client, the connection closing, a GOAWAY covering it, or normally.
     * Parked writers are woken at once; if the call has not completed, it is ended as cancelled now and the
     * application is told, on the callback executor in offload modes. Called on the event loop.
     */
    void onClosed() {
        markClosed();
        final ServerStreamCall current = call;
        final Runnable notifyApp = current == null ? null : current.claimCancel(GrpcStatus.CANCELLED);
        if (notifyApp == null) {
            return;
        }
        if (direct) {
            notifyApp.run();
        } else {
            callbackExecutor.execute(notifyApp);
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // ServerStreamTransport

    @Override
    public void sendHeaders(
            @NonNull final String contentType, @NonNull final String encoding, @NonNull final String acceptEncoding) {
        final Http2Headers headers = web == null
                ? NettyHeaders.responseHeaders(contentType, encoding, acceptEncoding)
                : web.http2Headers(encoding, acceptEncoding);
        handler.write(new HeadersWrite(headers, false));
    }

    @Override
    public void awaitWritable() {
        if (NettyThreads.isEventLoop() || !mustWait()) {
            return;
        }
        final Thread current = Thread.currentThread();
        final long deadline = System.nanoTime() + writeTimeoutNanos;
        // Register before checking again, so a write completing in between always wakes this thread.
        waiters.add(current);
        try {
            while (mustWait()) {
                final long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    fail();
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

    /** Whether an application writer must wait: too many bytes are pending, and more may still be written. */
    private boolean mustWait() {
        return pendingBytes.get() > maxPendingBytes && !closed && !trailersQueued;
    }

    @Override
    public boolean sendMessage(@NonNull final Bytes payload, final boolean compressed) {
        if (closed) {
            return false;
        }
        if (web != null) {
            return sendWebMessage(payload, compressed);
        }
        final int length = (int) payload.length();
        final int size = GrpcDeframer.PREFIX_LENGTH + length;
        final long pending = pendingBytes.addAndGet(size);
        if (pending > 2 * maxPendingBytes && NettyThreads.isEventLoop()) {
            // The event loop cannot wait, and the reader is far behind: give up on this stream.
            pendingBytes.addAndGet(-size);
            fail();
            return false;
        }
        final ByteBuf buf = handler.alloc().buffer(size);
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
        handler.write(new MessageWrite(buf, size));
        return true;
    }

    /** Send a gRPC-Web message, base64 encoded in text mode. Backpressure counts the encoded bytes. */
    private boolean sendWebMessage(@NonNull final Bytes payload, final boolean compressed) {
        final ByteBuf buf = web.message(handler.alloc(), payload, compressed);
        final int size = buf.readableBytes();
        final long pending = pendingBytes.addAndGet(size);
        if (pending > 2 * maxPendingBytes && NettyThreads.isEventLoop()) {
            buf.release();
            pendingBytes.addAndGet(-size);
            fail();
            return false;
        }
        handler.write(new MessageWrite(buf, size));
        return true;
    }

    @Override
    public void sendTrailers(
            @NonNull final GrpcStatus status,
            @Nullable final String message,
            final boolean trailersOnly,
            final int httpStatus) {
        trailersQueued = true;
        wakeWaiters();
        if (web == null) {
            handler.write(new HeadersWrite(NettyHeaders.trailers(status, message, trailersOnly, httpStatus), true));
        } else if (trailersOnly) {
            handler.write(new HeadersWrite(web.http2TrailersOnly(status, message, httpStatus), true));
        } else {
            handler.write(new TrailerFrameWrite(web.trailerFrame(status, message)));
        }
    }

    @Override
    public void reset() {
        handler.write(new ResetWrite());
    }

    @Override
    public void closeConnection() {
        handler.closeConnection();
    }

    @Override
    public void messageConsumed(final int wireBytes) {
        if (wireBytes <= 0) {
            return;
        }
        if (eventLoop.inEventLoop()) {
            handler.consumeBytes(stream, wireBytes);
        } else if (pendingCredit.getAndAdd(wireBytes) == 0) {
            try {
                eventLoop.execute(returnCredit);
            } catch (final RejectedExecutionException e) {
                // The event loop has stopped, so the connection is gone and its credit no longer matters.
                pendingCredit.set(0);
            }
        }
    }

    private void returnPendingCredit() {
        final int credit = pendingCredit.getAndSet(0);
        if (credit > 0) {
            handler.consumeBytes(stream, credit);
        }
    }

    @NonNull
    @Override
    public Executor callbackExecutor() {
        return callbackExecutor;
    }

    // -----------------------------------------------------------------------------------------------------------------

    /** Whether frames may still be sent: the stream is open and we have not ended it. Event loop only. */
    private boolean canSend() {
        final Http2Stream.State state = stream.state();
        return !closed && (state == Http2Stream.State.OPEN || state == Http2Stream.State.HALF_CLOSED_REMOTE);
    }

    /** A message's bytes left the stream's queue: written, failed or dropped. */
    private void written(final int size) {
        if (pendingBytes.addAndGet(-size) <= maxPendingBytes) {
            wakeWaiters();
        }
    }

    /** Nothing more is written; release every waiting writer. */
    private void markClosed() {
        closed = true;
        wakeWaiters();
    }

    private void wakeWaiters() {
        for (final Thread thread : waiters) {
            LockSupport.unpark(thread);
        }
    }

    /**
     * The reader is too slow: end the call as cancelled and reset the stream. Nothing more is written. On an
     * application thread the application is told there. On any Netty event loop, telling it is deferred, so application
     * code is not re-entered from inside its own {@code onNext}, and in offload modes it runs on the callback
     * executor.
     */
    private void fail() {
        markClosed();
        // Claimed before the reset, which may close the stream at once: onClosed then finds the call already ended.
        final Runnable notifyApp = call.claimCancel(GrpcStatus.CANCELLED);
        handler.write(new ResetWrite());
        if (notifyApp == null) {
            return;
        }
        if (!NettyThreads.isEventLoop()) {
            notifyApp.run();
        } else if (direct) {
            eventLoop.execute(notifyApp);
        } else {
            callbackExecutor.execute(notifyApp);
        }
    }

    /** A write of this stream for the event loop. If the event loop can no longer run it, the stream is closed. */
    private abstract class StreamWrite implements GrpcHttp2Handler.Write {
        @Override
        public void abort() {
            markClosed();
        }
    }

    /** Response headers or trailers. */
    private final class HeadersWrite extends StreamWrite {
        private final Http2Headers headers;
        private final boolean endOfStream;

        HeadersWrite(@NonNull final Http2Headers headers, final boolean endOfStream) {
            this.headers = headers;
            this.endOfStream = endOfStream;
        }

        @Override
        public void run() {
            if (canSend()) {
                handler.writeHeaders(stream.id(), headers, endOfStream);
            }
        }
    }

    /** One framed response message, which owns its buffer until written or dropped. */
    private final class MessageWrite extends StreamWrite {
        private final ByteBuf buf;
        private final int size;

        MessageWrite(@NonNull final ByteBuf buf, final int size) {
            this.buf = buf;
            this.size = size;
        }

        @Override
        public void run() {
            if (!canSend()) {
                buf.release();
                written(size);
                return;
            }
            handler.writeData(
                    stream.id(), buf, handler.newPromise().addListener((ChannelFutureListener) _ -> written(size)));
        }

        @Override
        public void abort() {
            buf.release();
            written(size);
            super.abort();
        }
    }

    /** The gRPC-Web trailer frame, which ends the stream; owns its buffer until written or dropped. */
    private final class TrailerFrameWrite extends StreamWrite {
        private final ByteBuf buf;

        TrailerFrameWrite(@NonNull final ByteBuf buf) {
            this.buf = buf;
        }

        @Override
        public void run() {
            if (canSend()) {
                handler.writeData(stream.id(), buf, true, handler.newPromise());
            } else {
                buf.release();
            }
        }

        @Override
        public void abort() {
            buf.release();
            super.abort();
        }
    }

    /** RST_STREAM CANCEL, unless the stream is already closed. */
    private final class ResetWrite extends StreamWrite {
        @Override
        public void run() {
            if (stream.state() != Http2Stream.State.CLOSED) {
                handler.resetStream(stream.id());
            }
        }
    }
}
