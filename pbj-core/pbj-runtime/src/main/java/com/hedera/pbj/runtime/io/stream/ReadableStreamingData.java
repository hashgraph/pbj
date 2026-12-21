// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.runtime.io.stream;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.runtime.io.DataEncodingException;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * <p>A {@code ReadableSequentialData} backed by an input stream. If the instance is closed,
 * the underlying {@link InputStream} is closed too.
 */
public class ReadableStreamingData implements ReadableSequentialData, Closeable {

    /** The underlying input stream */
    private final InputStream in;

    /** The capacity of this stream if known, or Long.MAX_VALUE otherwise. */
    private final long capacity;

    /** The current position, aka the number of bytes read */
    private long position = 0;

    /** The current limit for reading, defaults to Long.MAX_VALUE basically unlimited */
    private long limit = Long.MAX_VALUE;

    /** Set to true when we encounter -1 from the underlying stream, or this instance is closed */
    private boolean eof = false;

    /**
     * Holds the bytes of one int or long, so they come from the stream in one read instead of one read per byte.
     * Created on first use, so a wrapper that never reads an int or long doesn't allocate it.
     */
    private ByteBuffer numberBuffer;

    /**
     * Creates a new streaming data object on top of a given input stream.
     *
     * @param in the underlying input stream, can not be null
     */
    public ReadableStreamingData(@NonNull final InputStream in) {
        this.in = requireNonNull(in);
        this.capacity = Long.MAX_VALUE;
    }

    /**
     * Opens a new input stream to read a given file and creates a new streaming data object on top
     * of this stream.
     *
     * @param file the file, can not be null
     * @throws IOException if an I/O error occurs
     */
    public ReadableStreamingData(@NonNull final Path file) throws IOException {
        if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
            throw new IOException("Cannot read file: " + file);
        }
        this.in = Files.newInputStream(file, StandardOpenOption.READ);
        this.capacity = this.limit = Files.size(file);
    }

    /**
     * Creates a new streaming data object on top of a given byte array.
     *
     * @param bytes the byte array, can not be null
     */
    public ReadableStreamingData(@NonNull final byte[] bytes) {
        this.in = new ByteArrayInputStream(bytes);
        this.capacity = this.limit = bytes.length;
    }

    // ================================================================================================================
    // Closeable Methods

    /** {@inheritDoc} */
    @Override
    public void close() {
        try {
            eof = true;
            in.close();
        } catch (IOException ignored) {
            // We can ignore this.
        }
    }

    // ================================================================================================================
    // SequentialData Methods

    /** {@inheritDoc} */
    @Override
    public long capacity() {
        return capacity;
    }

    /** {@inheritDoc} */
    @Override
    public long position() {
        return position;
    }

    /** {@inheritDoc} */
    @Override
    public long limit() {
        return limit;
    }

    /** {@inheritDoc} */
    @Override
    public void limit(long limit) {
        // Any attempt to set the limit must be clamped between position on the low end and capacity on the high end.
        this.limit = Math.min(capacity(), Math.max(position, limit));
    }

    /** {@inheritDoc} */
    @Override
    public long remaining() {
        return eof ? 0 : limit - position;
    }

    /** {@inheritDoc} */
    @Override
    public boolean hasRemaining() {
        return !eof && position < limit;
    }

    // ================================================================================================================
    // ReadableSequentialData Methods

    /** {@inheritDoc} */
    @Override
    public byte readByte() {
        if (!hasRemaining()) {
            throw new BufferUnderflowException();
        }
        // We know result is a byte, because we've already checked for EOF, and we know that
        // it will only ever be a byte, unless it is EOF, in which case it is a -1 int.
        try {
            final var result = in.read();
            if (result == -1) {
                eof = true;
                throw new EOFException();
            }
            position++;
            return (byte) result;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * @throws BufferUnderflowException if {@code count} would move the position past the {@link #limit()}.
     */
    @Override
    public void skip(final long n) {
        if (position + n > limit) {
            throw new BufferUnderflowException();
        }

        if (n <= 0) {
            return;
        }

        try {
            long toSkip = n;
            while (toSkip > 0) {
                toSkip -= in.skip(toSkip);
            }
            position += n;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {@inheritDoc} */
    @Override
    public long readBytes(@NonNull final byte[] dst, final int offset, final int maxLength) {
        if (maxLength < 0) {
            throw new IllegalArgumentException("Negative maxLength not allowed");
        }
        if ((offset < 0) || (maxLength > dst.length - offset)) {
            throw new IndexOutOfBoundsException("Illegal read offset / maxLength");
        }
        final int len = Math.min(dst.length - offset, maxLength);
        if ((len == 0) || !hasRemaining()) {
            // Nothing to do
            return 0;
        }
        try {
            int bytesRead = in.readNBytes(dst, offset, len);
            position += bytesRead;
            if (bytesRead < len) {
                eof = true;
            }
            return bytesRead;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public long readBytes(@NonNull final ByteBuffer dst) {
        if (!dst.hasArray()) {
            return ReadableSequentialData.super.readBytes(dst);
        }
        if (!hasRemaining()) {
            return 0;
        }
        final byte[] dstArr = dst.array();
        final int dstArrOffset = dst.arrayOffset();
        final int dstPos = dst.position();
        final long len = Math.min(remaining(), dst.remaining());
        try {
            int bytesRead = in.readNBytes(dstArr, dstPos + dstArrOffset, Math.toIntExact(len));
            position += bytesRead;
            if (bytesRead < len) {
                eof = true;
            }
            dst.position(dstPos + bytesRead);
            return bytesRead;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public long readBytes(@NonNull final WritableSequentialData dst) {
        final long len = Math.min(remaining(), dst.remaining());
        long totalBytesRead = 0;
        // Both sides can have more than Integer.MAX_VALUE bytes left, or not know how many they have.
        // The destination is called even if there is nothing to copy, because it may have to throw.
        do {
            final int maxLength = (int) Math.min(len - totalBytesRead, Integer.MAX_VALUE);
            final int bytesRead = dst.writeBytes(in, maxLength);
            position += bytesRead;
            totalBytesRead += bytesRead;
            if (bytesRead < maxLength) {
                // The destination has room, so the stream has ended. Don't read from it again
                eof = true;
            }
        } while (totalBytesRead < len && !eof);
        return totalBytesRead;
    }

    @Override
    public long readBytes(@NonNull final BufferedData dst) {
        // One call is enough, because a BufferedData can't have more than Integer.MAX_VALUE bytes left
        final long len = Math.min(remaining(), dst.remaining());
        int bytesRead = dst.writeBytes(in, Math.toIntExact(len));
        position += bytesRead;
        if (bytesRead < len) {
            eof = true;
        }
        return bytesRead;
    }

    @Override
    public long readVarLong(final boolean zigZag) {
        if (!hasRemaining()) {
            throw new BufferUnderflowException();
        }

        long value = 0;

        try {
            int i = 0;
            for (; i < 10; i++) {
                final int b = in.read();
                if (b < 0) {
                    eof = true;
                    throw new EOFException();
                }
                value |= (long) (b & 0x7F) << (i * 7);
                if ((b & 0x80) == 0) {
                    position += i + 1;
                    return zigZag ? (value >>> 1) ^ -(value & 1) : value;
                }
            }
            assert i == 10;
            throw new DataEncodingException("Malformed var int");
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {@inheritDoc} */
    @Override
    public int readInt() {
        return readIntBytes(ByteOrder.BIG_ENDIAN);
    }

    /** {@inheritDoc} */
    @Override
    public int readInt(@NonNull final ByteOrder byteOrder) {
        return readIntBytes(byteOrder);
    }

    /**
     * Reads the four bytes of an int with one call to the stream. Both {@code readInt} methods call it, so neither
     * calls the other, and a subclass that overrides one of them can't make them call each other forever.
     */
    private int readIntBytes(final ByteOrder byteOrder) {
        if (remaining() < Integer.BYTES) {
            throw new BufferUnderflowException();
        }
        final ByteBuffer localBuffer = numberBuffer();
        final int bytesRead;
        try {
            bytesRead = in.readNBytes(localBuffer.array(), 0, Integer.BYTES);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        position += bytesRead;
        if (bytesRead < Integer.BYTES) {
            eof = true;
            throw new EOFException();
        }
        return localBuffer.order(byteOrder).getInt(0);
    }

    /** {@inheritDoc} */
    @Override
    public long readLong() {
        return readLongBytes(ByteOrder.BIG_ENDIAN);
    }

    /** {@inheritDoc} */
    @Override
    public long readLong(@NonNull final ByteOrder byteOrder) {
        return readLongBytes(byteOrder);
    }

    /**
     * Reads the eight bytes of a long with one call to the stream. Both {@code readLong} methods call it, so neither
     * calls the other, and a subclass that overrides one of them can't make them call each other forever.
     */
    private long readLongBytes(final ByteOrder byteOrder) {
        if (remaining() < Long.BYTES) {
            throw new BufferUnderflowException();
        }
        final ByteBuffer localBuffer = numberBuffer();
        final int bytesRead;
        try {
            bytesRead = in.readNBytes(localBuffer.array(), 0, Long.BYTES);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        position += bytesRead;
        if (bytesRead < Long.BYTES) {
            eof = true;
            throw new EOFException();
        }
        return localBuffer.order(byteOrder).getLong(0);
    }

    /** Returns the buffer for one int or long, and creates it on first use */
    private ByteBuffer numberBuffer() {
        if (numberBuffer == null) {
            numberBuffer = ByteBuffer.allocate(Long.BYTES);
        }
        return numberBuffer;
    }
}
