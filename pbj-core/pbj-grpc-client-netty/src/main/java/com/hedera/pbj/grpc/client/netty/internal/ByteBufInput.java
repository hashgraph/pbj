// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * A reusable {@link GrpcDeframer.Input} over the readable bytes of a {@link ByteBuf}. Reading advances the buffer's
 * reader index. Does not retain or release the buffer. Used by one event loop thread at a time.
 */
final class ByteBufInput implements GrpcDeframer.Input {
    private ByteBuf buf = Unpooled.EMPTY_BUFFER;

    /**
     * Point this input at a buffer.
     *
     * @param buffer the buffer to read; the caller keeps ownership
     * @return this input
     */
    @NonNull
    ByteBufInput reset(@NonNull final ByteBuf buffer) {
        this.buf = buffer;
        return this;
    }

    /** Drop the reference to the last buffer so it can be collected once released. */
    void clear() {
        this.buf = Unpooled.EMPTY_BUFFER;
    }

    @Override
    public int available() {
        return buf.readableBytes();
    }

    @Override
    public int read() {
        return buf.readUnsignedByte();
    }

    @Override
    public void read(@NonNull final byte[] dst, final int offset, final int length) {
        buf.readBytes(dst, offset, length);
    }
}
