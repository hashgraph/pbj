// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.runtime.hashing;

import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.RandomAccessData;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.UncheckedIOException;
import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.Objects;

/**
 * A WritableSequentialData implementation that writes all the data into a given MessageDigest instance.
 */
public class WritableMessageDigest implements WritableSequentialData {
    private final MessageDigest digest;

    /**
     * A fake position that we keep increasing as we add data. We have to maintain it because there's code
     * in ProtoWriterTools that checks the position before and after writing data, and errors out if the position
     * hasn't changed as expected. Both `reset()` and `digest()` reset the position to zero.
     */
    private long position = 0;

    /**
     * Holds the bytes of one int or long, so they go to the digest in one update instead of one per byte.
     * Created on first use, so a wrapper that never writes an int or long doesn't allocate it.
     */
    private ByteBuffer numberBuffer;

    /**
     * Constructor.
     * @param digest a MessageDigest object to write data to
     */
    public WritableMessageDigest(@NonNull final MessageDigest digest) {
        this.digest = Objects.requireNonNull(digest);
    }

    /**
     * A delegate for the wrapped MessageDigest.reset() method.
     */
    public void reset() {
        position = 0;
        digest.reset();
    }

    /**
     * A delegate for the wrapped MessageDigest.digest() method.
     */
    public byte[] digest() {
        position = 0;
        return digest.digest();
    }

    /**
     * A delegate for the wrapped {@link MessageDigest#digest(byte[], int, int)} method.
     *
     * <p>The digest is written into {@code buf} starting at {@code offset}. The length used is
     * {@link MessageDigest#getDigestLength()}, and {@link #position()} is reset to {@code 0},
     * matching the behavior of {@link #digest()}.
     *
     * Note: it's a responsibility of the caller to ensure that {@code buf} is large enough to hold the digest and
     * that offset is within bounds.
     *
     * @param buf the destination buffer for the digest bytes
     * @param offset the offset in {@code buf} where digest bytes are written
     * @throws RuntimeException if writing the digest into the destination buffer fails
     * @throws IllegalArgumentException if {@code offset} is out of bounds of {@code buf}
     * @throws RuntimeException if the digest operation fails, for example if the output buffer is too small to hold the digest
     * @see MessageDigest#digest(byte[], int, int)
     *
     */
    public void digestInto(final byte[] buf, final int offset) {
        position = 0;
        try {
            digest.digest(buf, offset, digest.getDigestLength());
        } catch (final java.security.DigestException e) {
            throw new RuntimeException("Failed to write digest into buffer", e);
        }
    }

    @Override
    public void writeByte(byte b) throws BufferOverflowException, UncheckedIOException {
        digest.update(b);
        position += 1;
    }

    @Override
    public int writeBytes(@NonNull byte[] src) throws BufferOverflowException, UncheckedIOException {
        digest.update(src);
        position += src.length;
        return src.length;
    }

    @Override
    public int writeBytes(@NonNull byte[] src, int offset, int length)
            throws BufferOverflowException, UncheckedIOException {
        digest.update(src, offset, length);
        position += length;
        return length;
    }

    @Override
    public int writeBytes(@NonNull ByteBuffer src) throws BufferOverflowException {
        final int length = src.remaining();
        digest.update(src);
        position += length;
        return length;
    }

    @Override
    public long writeBytes(@NonNull RandomAccessData src) throws BufferOverflowException {
        final long bytesWritten = src.writeTo(digest);
        position += bytesWritten;
        return bytesWritten;
    }

    @Override
    public long writeBytes(@NonNull RandomAccessData src, final long offset, final long length)
            throws BufferOverflowException {
        final long bytesWritten = src.writeTo(digest, offset, length);
        position += bytesWritten;
        return bytesWritten;
    }

    @Override
    public void writeInt(final int value) throws BufferOverflowException, UncheckedIOException {
        writeIntBytes(value, ByteOrder.BIG_ENDIAN);
    }

    @Override
    public void writeInt(final int value, @NonNull final ByteOrder byteOrder)
            throws BufferOverflowException, UncheckedIOException {
        writeIntBytes(value, byteOrder);
    }

    /**
     * Feeds the four bytes of an int to the digest with one update. Both {@code writeInt} methods call it, so neither
     * calls the other, and a subclass that overrides one of them can't make them call each other forever.
     */
    private void writeIntBytes(final int value, final ByteOrder byteOrder) {
        if (remaining() < Integer.BYTES) {
            throw new BufferOverflowException();
        }
        final ByteBuffer localBuffer = numberBuffer();
        localBuffer.order(byteOrder).putInt(0, value);
        digest.update(localBuffer.array(), 0, Integer.BYTES);
        position += Integer.BYTES;
    }

    @Override
    public void writeLong(final long value) throws BufferOverflowException, UncheckedIOException {
        writeLongBytes(value, ByteOrder.BIG_ENDIAN);
    }

    @Override
    public void writeLong(final long value, @NonNull final ByteOrder byteOrder)
            throws BufferOverflowException, UncheckedIOException {
        writeLongBytes(value, byteOrder);
    }

    /**
     * Feeds the eight bytes of a long to the digest with one update. Both {@code writeLong} methods call it, so
     * neither calls the other, and a subclass that overrides one of them can't make them call each other forever.
     */
    private void writeLongBytes(final long value, final ByteOrder byteOrder) {
        if (remaining() < Long.BYTES) {
            throw new BufferOverflowException();
        }
        final ByteBuffer localBuffer = numberBuffer();
        localBuffer.order(byteOrder).putLong(0, value);
        digest.update(localBuffer.array(), 0, Long.BYTES);
        position += Long.BYTES;
    }

    /**
     * This WritableSequentialData implementation feeds an underlying MessageDigest object, so there's not a concept
     * of a capacity here, and this method always returns Long.MAX_VALUE.
     * @return Long.MAX_VALUE
     */
    @Override
    public long capacity() {
        return Long.MAX_VALUE;
    }

    @Override
    public long position() {
        return position;
    }

    /**
     * This WritableSequentialData implementation feeds an underlying MessageDigest object, so there's not a concept
     * of a limit here, and this method always returns Long.MAX_VALUE.
     * @return Long.MAX_VALUE
     */
    @Override
    public long limit() {
        return Long.MAX_VALUE;
    }

    /**
     * This WritableSequentialData implementation feeds an underlying MessageDigest object, so there's not a concept
     * of a limit here, and this method is a no-op.
     */
    @Override
    public void limit(long limit) {}

    @Override
    public void skip(long count) throws UncheckedIOException {
        position += count;
    }

    /** Returns the buffer for one int or long, and creates it on first use */
    private ByteBuffer numberBuffer() {
        if (numberBuffer == null) {
            numberBuffer = ByteBuffer.allocate(Long.BYTES);
        }
        return numberBuffer;
    }
}
