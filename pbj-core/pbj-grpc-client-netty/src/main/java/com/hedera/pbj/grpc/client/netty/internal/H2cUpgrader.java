// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpClientUpgradeHandler;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2ClientUpgradeCodec;
import io.netty.util.ReferenceCountUtil;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;

/**
 * Upgrades a plaintext connection from HTTP/1.1 to HTTP/2 ({@code Upgrade: h2c}) before any call uses it. Once the
 * channel is active it sends {@code OPTIONS *} with the upgrade headers; on {@code 101 Switching Protocols} Netty
 * replaces the HTTP/1.1 codec with the HTTP/2 handler and the connection is ready. The server's answer to the
 * {@code OPTIONS} request arrives as HTTP/2 stream 1, which no call uses, and is ignored. The connection is ready once
 * the server's HTTP/2 {@code SETTINGS} arrive, as with prior knowledge. If the server refuses, the connection fails.
 */
final class H2cUpgrader extends ChannelInboundHandlerAdapter {
    private static final System.Logger LOGGER = System.getLogger(H2cUpgrader.class.getName());

    /** The largest upgrade response accepted. */
    private static final int MAX_RESPONSE_BYTES = 16 * 1024;

    private final String authority;
    private final CompletableFuture<ClientHttp2Handler> ready;

    private H2cUpgrader(@NonNull final String authority, @NonNull final CompletableFuture<ClientHttp2Handler> ready) {
        this.authority = requireNonNull(authority);
        this.ready = requireNonNull(ready);
    }

    /**
     * Add the upgrade handlers to a new channel's pipeline.
     *
     * @param pipeline the pipeline
     * @param http2 the HTTP/2 handler to upgrade to
     * @param authority the {@code Host} of the upgrade request
     * @param ready failed if the upgrade fails
     */
    static void install(
            @NonNull final ChannelPipeline pipeline,
            @NonNull final ClientHttp2Handler http2,
            @NonNull final String authority,
            @NonNull final CompletableFuture<ClientHttp2Handler> ready) {
        final HttpClientCodec codec = new HttpClientCodec();
        pipeline.addLast(
                codec,
                new HttpClientUpgradeHandler(codec, new Http2ClientUpgradeCodec(http2), MAX_RESPONSE_BYTES),
                new H2cUpgrader(authority, ready));
    }

    @Override
    public void channelActive(final ChannelHandlerContext ctx) {
        final FullHttpRequest request =
                new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.OPTIONS, "*", Unpooled.EMPTY_BUFFER);
        request.headers().set(HttpHeaderNames.HOST, authority);
        // The upgrade handler adds Upgrade, HTTP2-Settings and Connection.
        ctx.writeAndFlush(request).addListener(future -> {
            if (!future.isSuccess()) {
                fail(ctx, future.cause());
            }
        });
        ctx.fireChannelActive();
    }

    @Override
    public void userEventTriggered(final ChannelHandlerContext ctx, final Object event) {
        if (event == HttpClientUpgradeHandler.UpgradeEvent.UPGRADE_SUCCESSFUL) {
            ctx.pipeline().remove(this);
        } else if (event == HttpClientUpgradeHandler.UpgradeEvent.UPGRADE_REJECTED) {
            fail(ctx, new IOException("The server refused to upgrade to HTTP/2 (h2c)"));
        } else {
            ctx.fireUserEventTriggered(event);
        }
    }

    @Override
    public void channelRead(final ChannelHandlerContext ctx, final Object msg) {
        // Only the HTTP/1.1 response of a refused upgrade gets here.
        if (msg instanceof final HttpResponse response) {
            LOGGER.log(DEBUG, "gRPC client h2c upgrade refused with " + response.status());
        }
        ReferenceCountUtil.release(msg);
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
        fail(ctx, cause);
    }

    private void fail(@NonNull final ChannelHandlerContext ctx, @NonNull final Throwable cause) {
        LOGGER.log(DEBUG, "gRPC client h2c upgrade failed", cause);
        ready.completeExceptionally(cause);
        ctx.close();
    }
}
