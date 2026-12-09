// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.netty.HttpRouteRequest;
import com.hedera.pbj.grpc.netty.HttpRouteResponse;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.RejectedExecutionException;

/**
 * Serves HTTP/1.1 requests, aggregated into {@link FullHttpRequest}s, on one connection. Each request is classified
 * ({@link RequestClassifier}); plain HTTP routes run on the listener's route executor, and native gRPC, which needs
 * HTTP/2, is answered {@code 505}.
 *
 * <p>Requests are answered one at a time, in order, as HTTP/1.1 requires. While one is being answered, reading stops,
 * and requests already read wait in a queue. A request body is not passed on, only its size limited (by the
 * aggregator, which answers {@code 413}). The connection is closed after a response when the handler asks for it, or
 * the client did not ask to keep it open. Event loop only, except for handler runs.
 */
final class Http1Handler extends ChannelInboundHandlerAdapter {
    private static final System.Logger LOGGER = System.getLogger(Http1Handler.class.getName());

    private static final HttpRouteResponse BAD_REQUEST = HttpRouteResponse.status(400, "Bad Request");
    private static final HttpRouteResponse GRPC_NEEDS_HTTP2 = HttpRouteResponse.status(505, "gRPC requires HTTP/2");

    private final ListenerContext listener;

    /** Requests read while another is being answered, in order. */
    private final Queue<Request> pending = new ArrayDeque<>();

    /** Whether a request is being answered. */
    private boolean busy;

    /** Whether the connection closes after the response being written; later requests are dropped. */
    private boolean closing;

    /**
     * A request, without its body.
     *
     * @param route the request for a route handler, or null if the request could not be decoded
     * @param contentType the {@code content-type}, or null
     * @param keepAlive whether the client asked to keep the connection open
     * @param head whether the method is {@code HEAD}, whose response has no body
     * @param http10 whether the request is HTTP/1.0, which needs an explicit {@code Connection: keep-alive}
     */
    private record Request(
            @Nullable HttpRouteRequest route,
            @Nullable String contentType,
            boolean keepAlive,
            boolean head,
            boolean http10) {}

    /**
     * Create the handler for a new HTTP/1.1 connection.
     *
     * @param listener the listener the connection was accepted on
     */
    Http1Handler(@NonNull final ListenerContext listener) {
        this.listener = requireNonNull(listener);
    }

    @Override
    public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
        final Request request;
        try {
            if (closing || !(msg instanceof HttpObject http)) {
                return;
            }
            request = toRequest(http);
        } finally {
            ReferenceCountUtil.release(msg);
        }
        pending.add(request);
        if (busy) {
            // Stop reading until the request in progress is answered, so the queue stays small.
            ctx.channel().config().setAutoRead(false);
        } else {
            answerNext(ctx);
        }
    }

    /** Copy what is needed from a request; its body is dropped. */
    @NonNull
    private static Request toRequest(@NonNull final HttpObject http) {
        if (!(http instanceof final FullHttpRequest request)
                || http.decoderResult().isFailure()) {
            return new Request(null, null, false, false, false);
        }
        final HttpHeaders headers = request.headers();
        final HttpVersion version = request.protocolVersion();
        final HttpRouteRequest route = new HttpRouteRequest(
                request.method().name(),
                HttpRouteTable.pathOf(request.uri()),
                version.text(),
                new Http1RequestHeaders(headers));
        return new Request(
                route,
                headers.get(HttpHeaderNames.CONTENT_TYPE),
                HttpUtil.isKeepAlive(request),
                HttpMethod.HEAD.equals(request.method()),
                HttpVersion.HTTP_1_0.equals(version));
    }

    /** Start answering the next queued request, or resume reading if there is none. */
    private void answerNext(@NonNull final ChannelHandlerContext ctx) {
        final Request request = pending.poll();
        if (request == null) {
            busy = false;
            ctx.channel().config().setAutoRead(true);
            return;
        }
        busy = true;
        final HttpRouteRequest route = request.route();
        if (route == null) {
            respond(ctx, request, BAD_REQUEST, true);
            return;
        }
        switch (RequestClassifier.classify(route.method(), route.path(), request.contentType(), listener.router())) {
            case GRPC -> onEventLoop(ctx, request, GRPC_NEEDS_HTTP2);
            case HTTP_ROUTE ->
                listener.httpRoutes()
                        .dispatch(route, listener.routeExecutor(), response -> onEventLoop(ctx, request, response));
        }
    }

    /** Write a response on the event loop, in a new task so a run of queued requests does not recurse. */
    private void onEventLoop(
            @NonNull final ChannelHandlerContext ctx,
            @NonNull final Request request,
            @NonNull final HttpRouteResponse response) {
        try {
            ctx.executor().execute(() -> respond(ctx, request, response, false));
        } catch (final RejectedExecutionException e) {
            // The event loop has stopped, so the connection is gone.
            LOGGER.log(DEBUG, "Dropping HTTP/1.1 response: event loop stopped", e);
        }
    }

    /** Write a response, then close the connection or answer the next request. Event loop only. */
    private void respond(
            @NonNull final ChannelHandlerContext ctx,
            @NonNull final Request request,
            @NonNull final HttpRouteResponse response,
            final boolean forceClose) {
        if (ctx.isRemoved() || !ctx.channel().isActive()) {
            return;
        }
        final boolean close = forceClose || response.closeConnection() || !request.keepAlive();
        final boolean bodyless = HttpRouteTable.isBodyless(response.status());
        final byte[] body = response.body();
        final FullHttpResponse http = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(response.status()),
                request.head() || bodyless || body.length == 0 ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(body));
        final HttpHeaders headers = http.headers();
        if (response.contentType() != null) {
            headers.set(HttpHeaderNames.CONTENT_TYPE, response.contentType());
        }
        if (!bodyless) {
            headers.setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
        }
        if (close) {
            headers.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
        } else if (request.http10()) {
            headers.set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        }
        final ChannelFuture written = ctx.writeAndFlush(http);
        if (close) {
            closing = true;
            pending.clear();
            written.addListener(ChannelFutureListener.CLOSE);
        } else {
            answerNext(ctx);
        }
    }

    @Override
    public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
        closing = true;
        pending.clear();
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(final ChannelHandlerContext ctx) {
        // Replaced by HTTP/2 after an h2c upgrade: make sure the new handlers can read.
        pending.clear();
        ctx.channel().config().setAutoRead(true);
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
        LOGGER.log(DEBUG, "Closing HTTP/1.1 connection after error", cause);
        ctx.close();
    }
}
