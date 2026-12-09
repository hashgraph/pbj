// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.codec.http2.Http2ServerUpgradeCodec;
import io.netty.util.AsciiString;
import io.netty.util.ReferenceCountUtil;
import java.util.Collection;

/**
 * The handlers of an HTTP/1.1 connection: {@link HttpServerCodec}, then on plaintext connections an
 * {@link HttpServerUpgradeHandler} that switches to HTTP/2 ({@code Upgrade: h2c}) with a fresh
 * {@link GrpcHttp2Handler}, then the HTTP/1.1 request handler from {@link #newHttp1Handler}.
 *
 * <p>An upgrade request is answered {@code 101 Switching Protocols}; the HTTP/1.1 handlers are removed and the request
 * itself is served as HTTP/2 stream 1, so a gRPC call may arrive as the upgrade request.
 */
final class Http1Pipeline {
    private static final String CODEC = "pbj-http1-codec";
    private static final String UPGRADE = "pbj-h2c-upgrade";
    private static final String HANDLER = "pbj-http1";

    /** The gRPC message header length, added to the message size limit for an upgrade request's body. */
    private static final int GRPC_FRAME_HEADER_LENGTH = 5;

    private Http1Pipeline() {}

    /**
     * Add the HTTP/1.1 handlers after a handler that is about to remove itself.
     *
     * @param ctx the context of the handler to add after
     * @param listener the listener the connection was accepted on
     * @param h2cUpgrade whether clients may upgrade to HTTP/2; only for plaintext connections
     */
    static void addAfter(
            @NonNull final ChannelHandlerContext ctx,
            @NonNull final ListenerContext listener,
            final boolean h2cUpgrade) {
        final ChannelPipeline pipeline = ctx.pipeline();
        final HttpServerCodec codec = new HttpServerCodec();
        pipeline.addAfter(ctx.name(), CODEC, codec);
        String last = CODEC;
        if (h2cUpgrade) {
            final int maxBody = (int) Math.min(
                    Integer.MAX_VALUE, (long) listener.listener().maxMessageSizeBytes() + GRPC_FRAME_HEADER_LENGTH);
            pipeline.addAfter(
                    CODEC,
                    UPGRADE,
                    new HttpServerUpgradeHandler(
                            codec,
                            protocol -> AsciiString.contentEquals(Http2CodecUtil.HTTP_UPGRADE_PROTOCOL_NAME, protocol)
                                    ? new H2cUpgradeCodec(
                                            new Http2ServerUpgradeCodec(GrpcHttp2Handler.create(listener)))
                                    : null,
                            maxBody));
            last = UPGRADE;
        }
        pipeline.addAfter(last, HANDLER, newHttp1Handler());
    }

    /** Create the handler for HTTP/1.1 requests. */
    @NonNull
    private static ChannelHandler newHttp1Handler() {
        return new Http1NotSupportedHandler();
    }

    /**
     * Upgrades to HTTP/2 with a new {@link GrpcHttp2Handler}, then removes the HTTP/1.1 request handler.
     *
     * @param http2 Netty's upgrade codec for the new handler
     */
    private record H2cUpgradeCodec(@NonNull Http2ServerUpgradeCodec http2)
            implements HttpServerUpgradeHandler.UpgradeCodec {
        @Override
        public Collection<CharSequence> requiredUpgradeHeaders() {
            return http2.requiredUpgradeHeaders();
        }

        @Override
        public boolean prepareUpgradeResponse(
                final ChannelHandlerContext ctx, final FullHttpRequest upgradeRequest, final HttpHeaders headers) {
            return http2.prepareUpgradeResponse(ctx, upgradeRequest, headers);
        }

        @Override
        public void upgradeTo(final ChannelHandlerContext ctx, final FullHttpRequest upgradeRequest) {
            http2.upgradeTo(ctx, upgradeRequest);
            ctx.pipeline().remove(HANDLER);
        }
    }

    /**
     * Answers every HTTP/1.1 request with {@code 505 HTTP Version Not Supported} and closes the connection. A
     * placeholder until HTTP/1.1 requests are served.
     */
    private static final class Http1NotSupportedHandler extends ChannelInboundHandlerAdapter {
        private static final System.Logger LOGGER = System.getLogger(Http1NotSupportedHandler.class.getName());

        private boolean responded;

        @Override
        public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
            ReferenceCountUtil.release(msg);
            if (msg instanceof HttpRequest && !responded) {
                responded = true;
                final FullHttpResponse response = new DefaultFullHttpResponse(
                        HttpVersion.HTTP_1_1, HttpResponseStatus.HTTP_VERSION_NOT_SUPPORTED, Unpooled.EMPTY_BUFFER);
                response.headers()
                        .set(HttpHeaderNames.CONTENT_LENGTH, 0)
                        .set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
                ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
            }
        }

        @Override
        public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
            LOGGER.log(DEBUG, "Closing HTTP/1.1 connection after error", cause);
            ctx.close();
        }
    }
}
