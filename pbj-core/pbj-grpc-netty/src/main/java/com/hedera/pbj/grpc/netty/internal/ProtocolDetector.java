// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * The first handler of a plaintext connection. If the client starts with the HTTP/2 connection preface (prior
 * knowledge), it replaces itself with a {@link GrpcHttp2Handler}; the bytes read so far, including the preface, pass to
 * that handler. Anything else is treated as HTTP/1.1, which is not served yet: the client gets
 * {@code 505 HTTP Version Not Supported} and the connection is closed.
 */
final class ProtocolDetector extends ByteToMessageDecoder {
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private static final byte[] HTTP_1_RESPONSE = ("HTTP/1.1 505 HTTP Version Not Supported\r\n"
                    + "Content-Length: 0\r\n"
                    + "Connection: close\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII);

    private static final System.Logger LOGGER = System.getLogger(ProtocolDetector.class.getName());

    private final ListenerContext listener;
    private boolean rejected;

    /**
     * Create a detector for a new connection.
     *
     * @param listener the listener the connection was accepted on
     */
    ProtocolDetector(@NonNull final ListenerContext listener) {
        this.listener = requireNonNull(listener);
    }

    @Override
    protected void decode(final ChannelHandlerContext ctx, final ByteBuf in, final List<Object> out) {
        if (rejected) {
            in.skipBytes(in.readableBytes());
            return;
        }
        final int length = Math.min(in.readableBytes(), PREFACE.length);
        for (int i = 0; i < length; i++) {
            if (in.getByte(in.readerIndex() + i) != PREFACE[i]) {
                rejectHttp1(ctx, in);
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

    private void rejectHttp1(@NonNull final ChannelHandlerContext ctx, @NonNull final ByteBuf in) {
        rejected = true;
        in.skipBytes(in.readableBytes());
        ctx.writeAndFlush(Unpooled.wrappedBuffer(HTTP_1_RESPONSE)).addListener(ChannelFutureListener.CLOSE);
    }
}
