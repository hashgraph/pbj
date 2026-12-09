// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.WARNING;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.GrpcHeaderNames;
import com.hedera.pbj.grpc.common.server.DeadlineScheduler;
import com.hedera.pbj.grpc.common.server.GrpcRouter;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.common.web.GrpcWebCodec;
import com.hedera.pbj.grpc.netty.HttpRouteRequest;
import com.hedera.pbj.grpc.netty.HttpRouteResponse;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import java.security.cert.Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Serves HTTP/1.1 requests on one connection. Each request is classified ({@link RequestClassifier}): plain HTTP
 * routes run on the listener's route executor; native gRPC, which needs HTTP/2, is answered {@code 505}; gRPC-Web
 * calls go to a {@link GrpcWebCall} over a {@link GrpcWebHttp1Stream}, and gRPC-Web CORS preflights are answered at
 * once.
 *
 * <p>Requests are aggregated into {@link FullHttpRequest}s, except gRPC-Web calls, whose body is streamed to the call
 * as it arrives (see {@link Http1Pipeline}). A route request's body is not passed on, only its size limited (by the
 * aggregator, which answers {@code 413}).
 *
 * <p>Requests are answered one at a time, in order, as HTTP/1.1 requires. While one is being answered, reading stops
 * once another request arrives, and requests already read wait in a queue, with any gRPC-Web body bytes that came
 * with them. The connection is closed after a response when the handler asks for it, the client did not ask to keep
 * it open, or a gRPC-Web call ended before its request body did. Event loop only, except for handler runs.
 */
final class Http1Handler extends ChannelInboundHandlerAdapter implements GrpcWebHttp1Stream.Owner {
    private static final System.Logger LOGGER = System.getLogger(Http1Handler.class.getName());

    private static final HttpRouteResponse BAD_REQUEST = HttpRouteResponse.status(400, "Bad Request");
    private static final HttpRouteResponse GRPC_NEEDS_HTTP2 = HttpRouteResponse.status(505, "gRPC requires HTTP/2");
    private static final String ORIGIN = "origin";

    private final ListenerContext listener;

    /** Requests read while another is being answered, in order. */
    private final Queue<Request> pending = new ArrayDeque<>();

    /** Whether a request is being answered. */
    private boolean busy;

    /** Whether the connection closes after the response being written; later requests are dropped. */
    private boolean closing;

    /** The gRPC-Web request whose body is arriving, or null. */
    @Nullable
    private WebBody receiving;

    /** The stream of the gRPC-Web call being answered, or null. */
    @Nullable
    private GrpcWebHttp1Stream activeWeb;

    /**
     * A request, without its body.
     *
     * @param route the request for a route handler, or null if the request could not be decoded
     * @param contentType the {@code content-type}, or null
     * @param keepAlive whether the client asked to keep the connection open
     * @param head whether the method is {@code HEAD}, whose response has no body
     * @param http10 whether the request is HTTP/1.0, which needs an explicit {@code Connection: keep-alive}
     * @param web the body of a gRPC-Web call, or null for other requests
     */
    private record Request(
            @Nullable HttpRouteRequest route,
            @Nullable String contentType,
            boolean keepAlive,
            boolean head,
            boolean http10,
            @Nullable WebBody web) {}

    /** The body of a gRPC-Web call: what arrived before the call started, then the call's stream. Event loop only. */
    private static final class WebBody {
        /** Body bytes that arrived before the call started. */
        private final List<byte[]> early = new ArrayList<>();

        /** Whether the client asked for {@code 100 Continue} before sending the body. */
        private final boolean expectContinue;

        /** Whether the body has ended. */
        private boolean ended;

        /** The call's stream, once it has started. */
        @Nullable
        private GrpcWebHttp1Stream stream;

        WebBody(final boolean expectContinue) {
            this.expectContinue = expectContinue;
        }
    }

    /**
     * Create the handler for a new HTTP/1.1 connection.
     *
     * @param listener the listener the connection was accepted on
     */
    Http1Handler(@NonNull final ListenerContext listener) {
        this.listener = requireNonNull(listener);
    }

    /**
     * Check whether a request is a gRPC-Web call whose body is streamed to the call rather than aggregated.
     *
     * @param request the request head
     * @param listener the listener
     * @return true for a gRPC-Web {@code POST}
     */
    static boolean isStreamedGrpcWeb(@NonNull final HttpRequest request, @NonNull final ListenerContext listener) {
        return listener.grpcWeb() != null
                && request.decoderResult().isSuccess()
                && HttpMethod.POST.equals(request.method())
                && classify(request, listener) == RequestClassifier.Kind.GRPC_WEB;
    }

    @NonNull
    private static RequestClassifier.Kind classify(
            @NonNull final HttpRequest request, @NonNull final ListenerContext listener) {
        return RequestClassifier.classify(
                request.method().name(),
                HttpRouteTable.pathOf(request.uri()),
                request.headers().get(HttpHeaderNames.CONTENT_TYPE),
                listener.router(),
                listener.grpcWeb() != null,
                false);
    }

    @Override
    public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
        final Request request;
        try {
            if (closing || !(msg instanceof HttpObject http)) {
                return;
            }
            if (msg instanceof final HttpContent content && !(msg instanceof FullHttpRequest)) {
                onWebBody(ctx, content);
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

    /** Copy what is needed from a request; a route request's body is dropped. */
    @NonNull
    private Request toRequest(@NonNull final HttpObject http) {
        if (!(http instanceof final HttpRequest request) || http.decoderResult().isFailure()) {
            return new Request(null, null, false, false, false, null);
        }
        final HttpHeaders headers = request.headers();
        final HttpVersion version = request.protocolVersion();
        final HttpRouteRequest route = new HttpRouteRequest(
                request.method().name(),
                HttpRouteTable.pathOf(request.uri()),
                version.text(),
                new Http1RequestHeaders(headers));
        WebBody web = null;
        if (request instanceof final FullHttpRequest full) {
            if (listener.grpcWeb() != null
                    && HttpMethod.POST.equals(request.method())
                    && classify(request, listener) == RequestClassifier.Kind.GRPC_WEB) {
                // Aggregated before it reached this handler, for example by a declined upgrade.
                web = new WebBody(false);
                web.early.add(ByteBufUtil.getBytes(full.content()));
                web.ended = true;
            }
        } else if (isStreamedGrpcWeb(request, listener)) {
            web = new WebBody(HttpUtil.is100ContinueExpected(request));
            receiving = web;
        } else {
            return new Request(null, null, false, false, false, null);
        }
        return new Request(
                route,
                headers.get(HttpHeaderNames.CONTENT_TYPE),
                HttpUtil.isKeepAlive(request),
                HttpMethod.HEAD.equals(request.method()),
                HttpVersion.HTTP_1_0.equals(version),
                web);
    }

    /** Body bytes of the gRPC-Web request being received: to its call, or kept until the call starts. */
    private void onWebBody(@NonNull final ChannelHandlerContext ctx, @NonNull final HttpContent content) {
        final WebBody body = receiving;
        if (body == null) {
            return;
        }
        if (content.decoderResult().isFailure()) {
            // A malformed body, such as broken chunked encoding: the connection cannot continue. Closing it cancels
            // the call.
            LOGGER.log(
                    DEBUG,
                    "Closing HTTP/1.1 connection after a malformed gRPC-Web body",
                    content.decoderResult().cause());
            closing = true;
            pending.clear();
            receiving = null;
            ctx.close();
            return;
        }
        final boolean last = content instanceof LastHttpContent;
        if (last) {
            receiving = null;
            body.ended = true;
        }
        if (body.stream != null) {
            body.stream.onBody(content.content(), last);
        } else if (content.content().isReadable()) {
            body.early.add(ByteBufUtil.getBytes(content.content()));
        }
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
        if (request.web() != null) {
            startWebCall(ctx, request, route);
            return;
        }
        switch (RequestClassifier.classify(
                route.method(),
                route.path(),
                request.contentType(),
                listener.router(),
                listener.grpcWeb() != null,
                false)) {
            case GRPC -> onEventLoop(ctx, request, GRPC_NEEDS_HTTP2);
            case GRPC_WEB -> preflight(ctx, request, route);
            case HTTP_ROUTE ->
                listener.httpRoutes()
                        .dispatch(route, listener.routeExecutor(), response -> onEventLoop(ctx, request, response));
        }
    }

    /** Answer a gRPC-Web CORS preflight request. */
    private void preflight(
            @NonNull final ChannelHandlerContext ctx,
            @NonNull final Request request,
            @NonNull final HttpRouteRequest route) {
        final GrpcWebContext web = requireNonNull(listener.grpcWeb());
        final List<String> headers = new ArrayList<>();
        final int status = GrpcWebFormat.preflight(web.cors(), route.headers().get(ORIGIN), (name, value) -> {
            headers.add(name);
            headers.add(value);
        });
        respond(ctx, request, status, null, new byte[0], false, headers);
    }

    /** Start a gRPC-Web call, replaying any body bytes that arrived before it. */
    private void startWebCall(
            @NonNull final ChannelHandlerContext ctx,
            @NonNull final Request request,
            @NonNull final HttpRouteRequest route) {
        final GrpcWebContext web = requireNonNull(listener.grpcWeb());
        final WebBody body = requireNonNull(request.web());
        final GrpcWebFormat format = GrpcWebFormat.negotiate(web.cors(), route.headers());
        final GrpcRouter.Route nativeRoute = listener.router().lookup(route.path());
        if (nativeRoute == null) {
            final List<String> headers = new ArrayList<>();
            headers.add(GrpcHeaderNames.GRPC_STATUS);
            headers.add(Integer.toString(GrpcStatus.UNIMPLEMENTED.ordinal()));
            headers.add(GrpcHeaderNames.GRPC_MESSAGE);
            headers.add(GrpcWebCodec.percentEncode("Method not found: " + route.path()));
            format.forEachCorsHeader((name, value) -> {
                headers.add(name);
                headers.add(value);
            });
            // The rest of an unread request body cannot be skipped, so the connection must close.
            respond(ctx, request, 200, format.contentType(), new byte[0], !body.ended, headers);
            return;
        }
        if (body.expectContinue) {
            ctx.writeAndFlush(new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE, Unpooled.EMPTY_BUFFER));
        }
        final GrpcRouter.Route callRoute = web.webRoute(nativeRoute);
        final Executor executor = listener.executorFor(callRoute);
        final GrpcWebHttp1Stream stream = new GrpcWebHttp1Stream(
                ctx,
                format,
                request.keepAlive() && !request.http10(),
                executor == GrpcServiceOptions.DIRECT_EXECUTOR
                        ? executor
                        : new SerialExecutor(executor, ctx.executor(), () -> listener.metrics()
                                .executorSaturated(GrpcWebCall.TRANSPORT)),
                listener.listener().connection().maxPendingOutboundBytesPerStream(),
                listener.listener().connection().writeTimeout().toNanos(),
                this);
        final DeadlineScheduler deadlines = (delayNanos, task) -> {
            final ScheduledFuture<?> future = ctx.executor().schedule(task, delayNanos, TimeUnit.NANOSECONDS);
            return () -> future.cancel(false);
        };
        final GrpcWebCall call = new GrpcWebCall(
                callRoute,
                route.headers(),
                format,
                web,
                route.headers().get("host"),
                ctx.channel().remoteAddress(),
                GrpcHttp2Handler.peerCertificates(ctx).map(Certificate[]::clone),
                stream,
                deadlines,
                listener.metrics());
        activeWeb = stream;
        body.stream = stream;
        try {
            stream.start(call);
            for (final byte[] chunk : body.early) {
                stream.onBody(Unpooled.wrappedBuffer(chunk), false);
            }
            body.early.clear();
            if (body.ended) {
                stream.onBody(Unpooled.EMPTY_BUFFER, true);
            }
        } catch (final RuntimeException e) {
            LOGGER.log(WARNING, "Failed to start gRPC-Web call " + route.path(), e);
            ctx.close();
        }
    }

    @Override
    public void responseEnded(@NonNull final GrpcWebHttp1Stream stream, final boolean closeConnection) {
        if (stream != activeWeb) {
            return;
        }
        activeWeb = null;
        // The response is written: disarm the call.
        stream.onClosed();
        final ChannelHandlerContext ctx = stream.context();
        if (closeConnection) {
            closing = true;
            pending.clear();
            receiving = null;
            ctx.close();
        } else {
            answerNext(ctx);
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

    /** Write a route response, then close the connection or answer the next request. Event loop only. */
    private void respond(
            @NonNull final ChannelHandlerContext ctx,
            @NonNull final Request request,
            @NonNull final HttpRouteResponse response,
            final boolean forceClose) {
        respond(
                ctx,
                request,
                response.status(),
                response.contentType(),
                response.body(),
                forceClose || response.closeConnection(),
                List.of());
    }

    /**
     * Write a complete response, then close the connection or answer the next request. Event loop only.
     *
     * @param headerList more headers, as alternating names and values
     */
    private void respond(
            @NonNull final ChannelHandlerContext ctx,
            @NonNull final Request request,
            final int status,
            @Nullable final String contentType,
            @NonNull final byte[] body,
            final boolean forceClose,
            @NonNull final List<String> headerList) {
        if (ctx.isRemoved() || !ctx.channel().isActive()) {
            return;
        }
        final boolean close = forceClose || !request.keepAlive();
        final boolean bodyless = HttpRouteTable.isBodyless(status);
        final FullHttpResponse http = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(status),
                request.head() || bodyless || body.length == 0 ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(body));
        final HttpHeaders headers = http.headers();
        if (contentType != null) {
            headers.set(HttpHeaderNames.CONTENT_TYPE, contentType);
        }
        for (int i = 0; i < headerList.size(); i += 2) {
            headers.add(headerList.get(i), headerList.get(i + 1));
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
            receiving = null;
            written.addListener(ChannelFutureListener.CLOSE);
        } else {
            answerNext(ctx);
        }
    }

    @Override
    public void channelInactive(final ChannelHandlerContext ctx) throws Exception {
        closing = true;
        pending.clear();
        receiving = null;
        cancelActiveWeb();
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(final ChannelHandlerContext ctx) {
        // Replaced by HTTP/2 after an h2c upgrade: make sure the new handlers can read.
        pending.clear();
        receiving = null;
        cancelActiveWeb();
        ctx.channel().config().setAutoRead(true);
    }

    /** The connection is gone: cancel the gRPC-Web call being answered, if any. */
    private void cancelActiveWeb() {
        final GrpcWebHttp1Stream stream = activeWeb;
        if (stream != null) {
            activeWeb = null;
            stream.onClosed();
        }
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
        LOGGER.log(DEBUG, "Closing HTTP/1.1 connection after error", cause);
        ctx.close();
    }
}
