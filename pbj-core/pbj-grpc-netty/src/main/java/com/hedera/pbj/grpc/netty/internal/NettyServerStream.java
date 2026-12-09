// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.server.GrpcServerCall;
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
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * The Netty side of one gRPC server stream. Owned by the connection's {@link GrpcHttp2Handler} and driven by a
 * {@link GrpcServerCall}.
 *
 * <p>Send methods may be called from any thread and never block: work for the event loop is handed to the handler,
 * which runs it at once on the event loop, or queues it for the event loop in order. Outbound backpressure counts the
 * bytes of response messages not yet written to the socket. An application thread waits in {@link #awaitWritable()}
 * while that count is above the per-stream limit, and the stream is cancelled if it waits longer than the write
 * timeout. On the event loop nothing waits; the stream is cancelled if the count passes twice the limit.
 *
 * <p>Inbound credit returned by {@link #messageConsumed(int)} from other threads is added up and returned to the
 * HTTP/2 flow controller by one event loop task.
 */
final class NettyServerStream implements ServerStreamTransport {
    private final GrpcHttp2Handler handler;
    private final Http2Stream stream;
    private final EventExecutor eventLoop;
    private final Executor callbackExecutor;
    private final long maxPendingBytes;
    private final long writeTimeoutNanos;

    /** Bytes of response messages handed to Netty and not yet written to the socket, or dropped. */
    private final AtomicLong pendingBytes = new AtomicLong();

    /** Inbound credit from other threads not yet returned on the event loop. */
    private final AtomicInteger pendingCredit = new AtomicInteger();

    private final Runnable returnCredit = this::returnPendingCredit;

    /** The application thread waiting in {@link #awaitWritable()}, if any. */
    @Nullable
    private volatile Thread waiter;

    /** Set once the stream is closed, reset or failed; nothing more is written. */
    private volatile boolean closed;

    /** The call; set on the event loop before the call starts. */
    private volatile GrpcServerCall call;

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
        this.handler = requireNonNull(handler);
        this.stream = requireNonNull(stream);
        this.eventLoop = handler.eventLoop();
        this.callbackExecutor = requireNonNull(callbackExecutor);
        this.maxPendingBytes = maxPendingBytes;
        this.writeTimeoutNanos = writeTimeoutNanos;
    }

    /** Start the call. Called on the event loop. */
    void start(@NonNull final GrpcServerCall serverCall) {
        this.call = requireNonNull(serverCall);
        serverCall.start();
    }

    /** Deliver request data to the call. Called on the event loop. */
    void onData(@NonNull final GrpcDeframer.Input data, final boolean endOfStream) {
        call.onData(data, endOfStream);
    }

    /**
     * The HTTP/2 stream closed: by a reset from the client, the connection closing, a GOAWAY covering it, or normally.
     * If the call has not completed, it is cancelled. Called on the event loop.
     */
    void onClosed() {
        closed = true;
        wakeWaiter();
        final GrpcServerCall current = call;
        if (current != null && !current.isCompleted()) {
            current.onCancel(GrpcStatus.CANCELLED);
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // ServerStreamTransport

    @Override
    public void sendHeaders(
            @NonNull final String contentType, @NonNull final String encoding, @NonNull final String acceptEncoding) {
        final Http2Headers headers = NettyHeaders.responseHeaders(contentType, encoding, acceptEncoding);
        handler.write(() -> {
            if (canSend()) {
                handler.writeHeaders(stream.id(), headers, false);
            }
        });
    }

    @Override
    public void awaitWritable() {
        if (eventLoop.inEventLoop() || pendingBytes.get() <= maxPendingBytes || closed) {
            return;
        }
        final Thread current = Thread.currentThread();
        final long deadline = System.nanoTime() + writeTimeoutNanos;
        // Publish the waiter before checking again, so a write completing in between always wakes it.
        waiter = current;
        try {
            while (pendingBytes.get() > maxPendingBytes && !closed) {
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
            waiter = null;
        }
    }

    @Override
    public void sendMessage(@NonNull final Bytes payload, final boolean compressed) {
        if (closed) {
            return;
        }
        final int length = (int) payload.length();
        final int size = GrpcDeframer.PREFIX_LENGTH + length;
        final long pending = pendingBytes.addAndGet(size);
        if (pending > 2 * maxPendingBytes && eventLoop.inEventLoop()) {
            // The event loop cannot wait, and the reader is far behind: give up on this stream.
            pendingBytes.addAndGet(-size);
            fail();
            return;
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
        handler.write(() -> writeMessage(buf, size));
    }

    /** Write one framed message. Runs on the event loop. */
    private void writeMessage(@NonNull final ByteBuf buf, final int size) {
        if (!canSend()) {
            buf.release();
            written(size);
            return;
        }
        handler.writeData(
                stream.id(), buf, handler.newPromise().addListener((ChannelFutureListener) _ -> written(size)));
    }

    @Override
    public void sendTrailers(
            @NonNull final GrpcStatus status,
            @Nullable final String message,
            final boolean trailersOnly,
            final int httpStatus) {
        final Http2Headers trailers = NettyHeaders.trailers(status, message, trailersOnly, httpStatus);
        handler.write(() -> {
            if (canSend()) {
                handler.writeHeaders(stream.id(), trailers, true);
            }
        });
    }

    @Override
    public void reset() {
        handler.write(() -> {
            if (stream.state() != Http2Stream.State.CLOSED) {
                handler.resetStream(stream.id());
            }
        });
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
            eventLoop.execute(returnCredit);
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
            wakeWaiter();
        }
    }

    private void wakeWaiter() {
        final Thread thread = waiter;
        if (thread != null) {
            LockSupport.unpark(thread);
        }
    }

    /** The reader is too slow: reset the stream and cancel the call. Nothing more is written. */
    private void fail() {
        closed = true;
        handler.write(() -> {
            if (stream.state() != Http2Stream.State.CLOSED) {
                handler.resetStream(stream.id());
            }
        });
        call.onCancel(GrpcStatus.CANCELLED);
    }
}
