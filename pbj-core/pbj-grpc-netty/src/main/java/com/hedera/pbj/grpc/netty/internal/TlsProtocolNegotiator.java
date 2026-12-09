// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.ApplicationProtocolNegotiationHandler;
import java.io.IOException;

/**
 * Follows the {@code SslHandler} of a TLS connection. Once the handshake completes, replaces itself with the handlers
 * for the protocol ALPN chose: {@code h2} gets a {@link GrpcHttp2Handler}, {@code http/1.1} the HTTP/1.1 pipeline. A
 * client that chose no protocol is served by detecting it from its first bytes. Handshake failures close the
 * connection quietly; they are normal for a public port.
 */
final class TlsProtocolNegotiator extends ApplicationProtocolNegotiationHandler {
    private static final System.Logger LOGGER = System.getLogger(TlsProtocolNegotiator.class.getName());

    /** The protocol Netty reports when ALPN chose none. */
    private static final String NO_PROTOCOL = "";

    private final ListenerContext listener;

    /**
     * Create the negotiator for a new TLS connection.
     *
     * @param listener the listener the connection was accepted on
     */
    TlsProtocolNegotiator(@NonNull final ListenerContext listener) {
        super(NO_PROTOCOL);
        this.listener = requireNonNull(listener);
    }

    @Override
    protected void configurePipeline(final ChannelHandlerContext ctx, final String protocol) {
        switch (protocol) {
            case ApplicationProtocolNames.HTTP_2 ->
                ctx.pipeline().addAfter(ctx.name(), null, GrpcHttp2Handler.create(listener));
            case ApplicationProtocolNames.HTTP_1_1 -> Http1Pipeline.addAfter(ctx, listener, false);
            case NO_PROTOCOL -> ctx.pipeline().addAfter(ctx.name(), null, new ProtocolDetector(listener, false));
            default -> {
                LOGGER.log(DEBUG, "Closing TLS connection: unexpected ALPN protocol {0}", protocol);
                ctx.close();
            }
        }
    }

    @Override
    protected void handshakeFailure(final ChannelHandlerContext ctx, final Throwable cause) {
        LOGGER.log(DEBUG, "Closing connection after TLS handshake failure", cause);
        ctx.close();
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) throws Exception {
        if (cause instanceof IOException) {
            LOGGER.log(DEBUG, "Closing TLS connection after I/O error", cause);
            ctx.close();
        } else {
            super.exceptionCaught(ctx, cause);
        }
    }
}
