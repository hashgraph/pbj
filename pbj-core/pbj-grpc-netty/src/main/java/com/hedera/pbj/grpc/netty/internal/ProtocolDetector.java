// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Detects the protocol of a connection from its first bytes. If the client starts with the HTTP/2 connection preface
 * (prior knowledge), it replaces itself with a {@link GrpcHttp2Handler}; otherwise with the HTTP/1.1 pipeline
 * ({@link Http1Pipeline}). Either way the bytes read so far, including the preface, pass to the new handlers.
 */
final class ProtocolDetector extends ByteToMessageDecoder {
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private static final System.Logger LOGGER = System.getLogger(ProtocolDetector.class.getName());

    private final ListenerContext listener;
    private final boolean h2cUpgrade;

    /**
     * Create a detector for a new connection.
     *
     * @param listener the listener the connection was accepted on
     * @param h2cUpgrade whether HTTP/1.1 clients may upgrade to HTTP/2 ({@code Upgrade: h2c}), which is only for
     *     plaintext connections
     */
    ProtocolDetector(@NonNull final ListenerContext listener, final boolean h2cUpgrade) {
        this.listener = requireNonNull(listener);
        this.h2cUpgrade = h2cUpgrade;
    }

    @Override
    protected void decode(final ChannelHandlerContext ctx, final ByteBuf in, final List<Object> out) {
        final int length = Math.min(in.readableBytes(), PREFACE.length);
        for (int i = 0; i < length; i++) {
            if (in.getByte(in.readerIndex() + i) != PREFACE[i]) {
                Http1Pipeline.addAfter(ctx, listener, h2cUpgrade);
                ctx.pipeline().remove(this);
                return;
            }
        }
        if (length == PREFACE.length) {
            // Removing this decoder passes the bytes read so far on to the HTTP/2 handler.
            ctx.pipeline().addAfter(ctx.name(), null, GrpcHttp2Handler.create(listener));
            ctx.pipeline().remove(this);
        }
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext ctx, final Throwable cause) {
        LOGGER.log(DEBUG, "Closing connection after error before the protocol was known", cause);
        ctx.close();
    }
}
