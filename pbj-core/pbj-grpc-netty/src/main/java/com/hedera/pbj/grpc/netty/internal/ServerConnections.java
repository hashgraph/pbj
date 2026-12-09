// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import com.hedera.pbj.grpc.netty.PbjTlsConfig;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.channel.Channel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslHandler;

/** Sets up and closes accepted server connections, keeping the Netty protocol handlers internal. */
public final class ServerConnections {
    private ServerConnections() {}

    /**
     * Build the pipeline of an accepted connection. A plaintext connection detects its protocol from its first bytes;
     * a TLS connection first completes the handshake, then ALPN picks the protocol.
     *
     * @param channel the accepted connection
     * @param listener the listener it was accepted on
     */
    public static void init(@NonNull final Channel channel, @NonNull final ListenerContext listener) {
        final SslContext sslContext = listener.sslContext();
        if (sslContext == null) {
            channel.pipeline().addLast(new ProtocolDetector(listener, true));
            return;
        }
        final SslHandler ssl = sslContext.newHandler(channel.alloc());
        final PbjTlsConfig tls = listener.listener().tls();
        if (tls != null) {
            ssl.setHandshakeTimeoutMillis(tls.handshakeTimeout().toMillis());
        }
        channel.pipeline().addLast(ssl, new TlsProtocolNegotiator(listener));
    }

    /**
     * Close a connection gracefully. An HTTP/2 connection gets {@code GOAWAY}, so the client starts no new calls, and
     * is closed once its open calls finish, or after {@code graceMillis}. Any other connection is closed at once.
     *
     * @param channel the connection
     * @param graceMillis how long open calls may continue
     */
    public static void closeGracefully(@NonNull final Channel channel, final long graceMillis) {
        final GrpcHttp2Handler http2 = channel.pipeline().get(GrpcHttp2Handler.class);
        if (http2 != null) {
            http2.shutdownGracefully(graceMillis);
        } else {
            channel.close();
        }
    }
}
