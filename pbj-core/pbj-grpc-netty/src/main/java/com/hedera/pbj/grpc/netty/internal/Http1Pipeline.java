// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpObject;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.codec.http2.Http2ServerUpgradeCodec;
import io.netty.util.AsciiString;
import java.util.Collection;

/**
 * The handlers of an HTTP/1.1 connection: {@link HttpServerCodec}, then on plaintext connections an
 * {@link HttpServerUpgradeHandler} that switches to HTTP/2 ({@code Upgrade: h2c}) with a fresh
 * {@link GrpcHttp2Handler}, then an {@link HttpObjectAggregator} that limits request bodies to the listener's
 * {@code maxMessageSizeBytes} (answering {@code 413} past it), then the {@link Http1Handler}. gRPC-Web calls are not
 * aggregated: their body is streamed to the call, which bounds it.
 *
 * <p>An upgrade request is answered {@code 101 Switching Protocols}; the HTTP/1.1 handlers are removed and the request
 * itself is served as HTTP/2 stream 1, so a gRPC call may arrive as the upgrade request.
 */
final class Http1Pipeline {
    private static final String CODEC = "pbj-http1-codec";
    private static final String UPGRADE = "pbj-h2c-upgrade";
    private static final String AGGREGATOR = "pbj-http1-aggregator";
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
        pipeline.addAfter(last, AGGREGATOR, new Aggregator(listener));
        pipeline.addAfter(AGGREGATOR, HANDLER, new Http1Handler(listener));
    }

    /** Aggregates every request except gRPC-Web calls, which pass through as a request head and body chunks. */
    private static final class Aggregator extends HttpObjectAggregator {
        private final ListenerContext listener;

        Aggregator(@NonNull final ListenerContext listener) {
            super(listener.listener().maxMessageSizeBytes());
            this.listener = listener;
        }

        @Override
        protected boolean isStartMessage(final HttpObject msg) throws Exception {
            return super.isStartMessage(msg)
                    && !(msg instanceof final HttpRequest request && Http1Handler.isStreamedGrpcWeb(request, listener));
        }
    }

    /**
     * Upgrades to HTTP/2 with a new {@link GrpcHttp2Handler}, then removes the HTTP/1.1 aggregator and request handler.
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
            ctx.pipeline().remove(AGGREGATOR);
            ctx.pipeline().remove(HANDLER);
        }
    }
}
