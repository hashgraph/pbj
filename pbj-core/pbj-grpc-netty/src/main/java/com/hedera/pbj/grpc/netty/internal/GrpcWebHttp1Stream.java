// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.GrpcHeaderNames;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.common.server.GrpcWebServerCall;
import com.hedera.pbj.grpc.common.server.ServerStreamCall;
import com.hedera.pbj.grpc.common.server.ServerStreamTransport;
import com.hedera.pbj.grpc.common.web.GrpcWebCodec;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.concurrent.EventExecutor;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * The HTTP/1.1 side of one gRPC-Web call, driven by a {@link GrpcWebServerCall}. The response is chunked: headers, one chunk
 * per message, and the trailer frame in the last chunk; a call that sends no message is answered with a Trailers-Only
 * response. The connection is closed after the response if the request body had not ended (it cannot be skipped) or
 * the client did not ask to keep it open.
 *
 * <p>Send methods may be called from any thread and never block: each becomes an event loop task, submitted in call
 * order, so writes keep their order. Outbound backpressure works as in {@link NettyServerStream}: application threads
 * wait in {@link #awaitWritable()} while the bytes not yet written to the socket are above the limit, and the call is
 * cancelled and the connection closed if one waits longer than the write timeout; on any Netty event loop nothing
 * waits, and the call fails if the pending bytes pass twice the limit.
 */
final class GrpcWebHttp1Stream implements ServerStreamTransport {
    private static final System.Logger LOGGER = System.getLogger(GrpcWebHttp1Stream.class.getName());

    /** Told when the response has been written, or failed to be. */
    interface Owner {
        /**
         * The response of a stream ended. Called on the event loop.
         *
         * @param stream the stream
         * @param closeConnection whether the connection must close, rather than serve the next request
         */
        void responseEnded(@NonNull GrpcWebHttp1Stream stream, boolean closeConnection);
    }

    private final ChannelHandlerContext ctx;
    private final EventExecutor eventLoop;
    private final GrpcWebFormat format;
    private final boolean keepAlive;
    private final Executor callbackExecutor;
    private final boolean direct;
    private final long maxPendingBytes;
    private final long writeTimeoutNanos;
    private final Owner owner;
    private final ByteBufInput input = new ByteBufInput();

    /** Bytes of response messages handed to Netty and not yet written to the socket, or dropped. */
    private final AtomicLong pendingBytes = new AtomicLong();

    /** Application threads waiting in {@link #awaitWritable()}. */
    private final Queue<Thread> waiters = new ConcurrentLinkedQueue<>();

    /** Set once the connection closed, the call failed, or the response ended; nothing more is written. */
    private volatile boolean closed;

    /** Set once the trailers are queued; no message follows them, so writers stop waiting. */
    private volatile boolean trailersQueued;

    /** The call; set on the event loop before it starts. */
    private volatile ServerStreamCall call;

    /** Whether the request body has ended. Event loop only. */
    private boolean bodyEnded;

    /** Whether the response was ended. Event loop only. */
    private boolean responseEnded;

    /**
     * Create a stream.
     *
     * @param ctx the context of the connection's HTTP/1.1 handler, which writes the response
     * @param format how the call is answered
     * @param keepAlive whether the client asked to keep the connection open
     * @param callbackExecutor the executor for the call's application callbacks
     * @param maxPendingBytes the outbound bytes above which application writes wait
     * @param writeTimeoutNanos how long an application write may wait before the call is cancelled
     * @param owner told when the response ends
     */
    GrpcWebHttp1Stream(
            @NonNull final ChannelHandlerContext ctx,
            @NonNull final GrpcWebFormat format,
            final boolean keepAlive,
            @NonNull final Executor callbackExecutor,
            final long maxPendingBytes,
            final long writeTimeoutNanos,
            @NonNull final Owner owner) {
        this.ctx = requireNonNull(ctx);
        this.eventLoop = ctx.executor();
        this.format = requireNonNull(format);
        this.keepAlive = keepAlive;
        this.callbackExecutor = requireNonNull(callbackExecutor);
        this.direct = callbackExecutor == GrpcServiceOptions.DIRECT_EXECUTOR;
        this.maxPendingBytes = maxPendingBytes;
        this.writeTimeoutNanos = writeTimeoutNanos;
        this.owner = requireNonNull(owner);
    }

    /** The context of the connection's HTTP/1.1 handler. */
    @NonNull
    ChannelHandlerContext context() {
        return ctx;
    }

    /** Start the call. Event loop only. */
    void start(@NonNull final ServerStreamCall streamCall) {
        this.call = requireNonNull(streamCall);
        streamCall.start();
    }

    /**
     * Deliver request body bytes to the call. Event loop only.
     *
     * @param content the bytes; the caller keeps ownership
     * @param last whether the body ends here
     */
    void onBody(@NonNull final ByteBuf content, final boolean last) {
        if (last) {
            bodyEnded = true;
        }
        try {
            call.onData(input.reset(content), last);
        } finally {
            input.clear();
        }
    }

    /**
     * The exchange is over: its connection closed, or its response was written. Disarms the call and, if it had not
     * completed, cancels it and tells the application, on the callback executor in offload modes. Event loop only.
     */
    void onClosed() {
        markClosed();
        final Runnable notifyApp = call.claimCancel(GrpcStatus.CANCELLED);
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
        final HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        final HttpHeaders headers = response.headers();
        headers.set(HttpHeaderNames.CONTENT_TYPE, contentType);
        headers.set(GrpcHeaderNames.GRPC_ENCODING, encoding);
        headers.set(GrpcHeaderNames.GRPC_ACCEPT_ENCODING, acceptEncoding);
        format.forEachCorsHeader(headers::add);
        headers.set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
        onEventLoop(new Write() {
            @Override
            public void run() {
                if (!closed) {
                    ctx.write(response);
                }
            }
        });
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
        final ByteBuf buf = format.message(ctx.alloc(), payload, compressed);
        final int size = buf.readableBytes();
        final long pending = pendingBytes.addAndGet(size);
        if (pending > 2 * maxPendingBytes && NettyThreads.isEventLoop()) {
            // The event loop cannot wait, and the reader is far behind: give up on this call.
            buf.release();
            pendingBytes.addAndGet(-size);
            fail();
            return false;
        }
        onEventLoop(new Write() {
            @Override
            public void run() {
                if (closed) {
                    abort();
                    return;
                }
                ctx.writeAndFlush(new DefaultHttpContent(buf)).addListener((ChannelFutureListener) _ -> written(size));
            }

            @Override
            public void abort() {
                buf.release();
                written(size);
            }
        });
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
        onEventLoop(new Write() {
            @Override
            public void run() {
                if (closed) {
                    return;
                }
                // The rest of an unread request body cannot be skipped, so the connection must close.
                final boolean close = !bodyEnded || !keepAlive;
                final Object last = trailersOnly
                        ? trailersOnlyResponse(status, message, httpStatus, close)
                        : new DefaultLastHttpContent(format.trailerFrame(status, message));
                final ChannelFuture written = ctx.writeAndFlush(last);
                written.addListener((ChannelFutureListener) future -> endResponse(close || !future.isSuccess()));
            }
        });
    }

    @NonNull
    private FullHttpResponse trailersOnlyResponse(
            @NonNull final GrpcStatus status,
            @Nullable final String message,
            final int httpStatus,
            final boolean close) {
        final FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(httpStatus), Unpooled.EMPTY_BUFFER);
        final HttpHeaders headers = response.headers();
        headers.set(HttpHeaderNames.CONTENT_TYPE, format.contentType());
        headers.set(GrpcHeaderNames.GRPC_STATUS, Integer.toString(status.ordinal()));
        if (message != null) {
            headers.set(GrpcHeaderNames.GRPC_MESSAGE, GrpcWebCodec.percentEncode(message));
        }
        format.forEachCorsHeader(headers::add);
        headers.setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
        if (close) {
            headers.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        }
        return response;
    }

    /** The last write of the response completed. Event loop only. */
    private void endResponse(final boolean closeConnection) {
        if (responseEnded) {
            return;
        }
        responseEnded = true;
        owner.responseEnded(this, closeConnection);
    }

    /** Abandon an unfinished response by closing the connection. */
    @Override
    public void reset() {
        onEventLoop(new Write() {
            @Override
            public void run() {
                if (!responseEnded) {
                    markClosed();
                    ctx.channel().close();
                }
            }
        });
    }

    @Override
    public void closeConnection() {
        ctx.channel().close();
    }

    @Override
    public void messageConsumed(final int wireBytes) {
        // HTTP/1.1 has no flow-control credit; the request body is bounded by the call.
    }

    @NonNull
    @Override
    public Executor callbackExecutor() {
        return callbackExecutor;
    }

    // -----------------------------------------------------------------------------------------------------------------

    /** A write for the event loop, which can be dropped, releasing what it holds, if the event loop has stopped. */
    private abstract static class Write implements Runnable {
        void abort() {}
    }

    /**
     * Run a write on the event loop. Always submitted as a task, even on the event loop, so writes from any thread
     * keep the order in which they were made.
     */
    private void onEventLoop(@NonNull final Write write) {
        try {
            eventLoop.execute(write);
        } catch (final RejectedExecutionException e) {
            // The event loop has stopped, so the connection is gone.
            LOGGER.log(DEBUG, "Dropping gRPC-Web response write: event loop stopped", e);
            markClosed();
            write.abort();
        }
    }

    /** A message's bytes left the queue: written, failed or dropped. */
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
     * The reader is too slow: end the call as cancelled and close the connection. On an application thread the
     * application is told there; on any Netty event loop it is told later, on the callback executor in offload modes.
     */
    private void fail() {
        markClosed();
        final Runnable notifyApp = call.claimCancel(GrpcStatus.CANCELLED);
        ctx.channel().close();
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
}
