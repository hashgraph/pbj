// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.runtime.io;

import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.pbj.runtime.io.buffer.RandomAccessData;
import com.hedera.pbj.runtime.io.stream.EOFException;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * A {@link SequentialData} which may be read. This interface is suitable for reading data from a stream or buffer.
 * Once read, data cannot be re-read. The {@link #position()}, once incremented, cannot be reset or decremented.
 *
 * <p>As data is read from the stream or buffer, the {@link #position()} is incremented. The limit is the maximum
 * {@link #position()} within the sequence from which data can be read. Implementations of this class must provide an
 * implementation of {@link #readByte()} that reads a byte from the current {@link #position()} and increments the
 * {@link #position()} by 1. All other read methods have a default implementation based on {@link #readByte()}.
 * Implementations of this interface may choose to reimplement those methods to be more efficient as needed.
 */
public interface ReadableSequentialData extends SequentialData {

    /**
     * Reads the signed byte at current {@link #position()}, and then increments the {@link #position()} by 1.
     *
     * @return The signed byte at the current {@link #position()}
     * @throws BufferUnderflowException If there are no bytes remaining in this sequence
     * @throws UncheckedIOException If an I/O error occurs
     */
    byte readByte() throws BufferUnderflowException, UncheckedIOException;

    /**
     * Reads the unsigned byte at the current {@link #position()}, and then increments the {@link #position()} by 1.
     * That is, it reads a single byte, but returns an integer in the range 0 to 255.
     *
     * @return The unsigned byte at current {@link #position()}
     * @throws BufferUnderflowException If there are no bytes remaining in this sequence
     * @throws UncheckedIOException If an I/O error occurs
     */
    default int readUnsignedByte() throws BufferUnderflowException, UncheckedIOException {
        return Byte.toUnsignedInt(readByte());
    }

    /**
     * Read bytes starting at current {@link #position()} into the {@code dst} array, up to the size of the {@code dst}
     * array. If {@code dst} is larger than the remaining bytes in the sequence, only the remaining bytes are read.
     * The total number of bytes actually read are returned. The bytes will be placed starting at index 0 of the array.
     * The {@link #position()} will be incremented by the number of bytes read. If no bytes are available in the
     * sequence, then 0 is returned.
     *
     * <p>The {@code dst} array may be partially written to at the time that any of the declared exceptions are thrown.
     *
     * <p>Bytes are read from the sequence one at a time. If there are not {@code length} bytes remaining in this
     * sequence, then a {@link BufferUnderflowException} will be thrown. The {@link #position()} will be
     * incremented by the number of bytes read prior to the exception.
     *
     * @param dst The destination array. Cannot be null.
     * @throws NullPointerException if {@code dst} is null
     * @throws UncheckedIOException If an I/O error occurs
     * @return The number of bytes read actually read and placed into {@code dst}
     */
    default long readBytes(@NonNull final byte[] dst) throws UncheckedIOException {
        return readBytes(dst, 0, dst.length);
    }

    /**
     * Read bytes starting at the current {@link #position()} into the {@code dst} array, up to {@code maxLength}
     * number of bytes. If {@code maxLength} is larger than the remaining bytes in the sequence, only the remaining
     * bytes are read. The total number of bytes actually read are returned. The bytes will be placed starting at index
     * {@code offset} of the array. The {@link #position()} will be incremented by the number of bytes read. If no
     * bytes are available in the sequence, then 0 is returned.
     *
     * <p>The {@code dst} array may be partially written to at the time that any of the declared exceptions are thrown.
     *
     * <p>Bytes are read from the sequence one at a time. If there are not {@code length} bytes remaining in this
     * sequence, then a {@link BufferUnderflowException} will be thrown. The {@link #position()} will be
     * incremented by the number of bytes read prior to the exception.
     *
     * @param dst The array into which bytes are to be written
     * @param offset The offset within the {@code dst} array of the first byte to be written; must be non-negative and
     *                no larger than {@code dst.length - maxLength}.
     * @param maxLength The maximum number of bytes to be written to the given {@code dst} array; must be non-negative
     *                and no larger than {@code dst.length - offset}
     * @throws NullPointerException If {@code dst} is null
     * @throws IndexOutOfBoundsException If {@code offset} is out of bounds of {@code dst} or if
     *                                  {@code offset + maxLength} is not less than {@code dst.length}
     * @throws IllegalArgumentException If {@code maxLength} is negative
     * @throws UncheckedIOException If an I/O error occurs
     * @return The number of bytes read actually read and placed into {@code dst}
     */
    default long readBytes(@NonNull final byte[] dst, final int offset, final int maxLength)
            throws UncheckedIOException {
        if (maxLength < 0) {
            throw new IllegalArgumentException("Negative maxLength not allowed");
        }

        // Read up to maxLength bytes into the dst array. Note the check for `hasRemaining()` is done in the loop
        // because, for streams, we cannot determine ahead of time the total number of available bytes, so we must
        // continue to check as we process each byte. This is not efficient for buffers.
        final var length = Math.min(maxLength, remaining());
        final var maxIndex = offset + length;
        long bytesRead = 0;
        for (int i = offset; i < maxIndex; i++) {
            if (!hasRemaining()) return (long) i - offset;
            try {
                dst[i] = readByte();
                bytesRead++;
            } catch (EOFException e) {
                return bytesRead;
            }
        }
        return length;
    }

    /**
     * Read bytes starting at current {@link #position()} into the destination {@link ByteBuffer}, up to
     * {@link ByteBuffer#remaining()} number of bytes. If {@link ByteBuffer#remaining()} is larger than the remaining
     * bytes in the sequence, only the remaining bytes are read. The total number of bytes actually read are returned.
     * The bytes will be placed starting at index {@link ByteBuffer#position()} of the buffer. The buffer's position
     * and the {@link #position()} of this sequence will both be incremented by the number of bytes read. If no bytes
     * are available in the sequence, then 0 is returned.
     *
     * <p>The {@code dst} buffer may be partially written to at the time that any of the declared exceptions are thrown.
     *
     * <p>Bytes are read from the sequence one at a time. If there are not {@code length} bytes remaining in this
     * sequence, then a {@link BufferUnderflowException} will be thrown. The {@link #position()} will be
     * incremented by the number of bytes read prior to the exception.
     *
     * @param dst The destination {@link ByteBuffer}
     * @throws NullPointerException If {@code dst} is null
     * @throws UncheckedIOException If an I/O error occurs
     * @return The number of bytes read actually read and placed into {@code dst}
     */
    default long readBytes(@NonNull final ByteBuffer dst) throws UncheckedIOException {
        // Read up to maxLength bytes into the dst array. Note the check for `hasRemaining()` is done in the loop
        // because, for streams, we cannot determine ahead of time the total number of available bytes, so we must
        // continue to check as we process each byte. This is not efficient for buffers.
        final var len = dst.remaining();
        long bytesRead = 0;
        for (int i = 0; i < len; i++) {
            if (!hasRemaining()) return i;
            try {
                dst.put(readByte());
                bytesRead++;
            } catch (EOFException e) {
                return bytesRead;
            }
        }
        return len;
    }

    /**
     * Read bytes starting at current {@link #position()} into the destination {@link WritableSequentialData}, such as a
     * {@link BufferedData}, up to {@link WritableSequentialData#remaining()} number of bytes. If
     * {@link WritableSequentialData#remaining()} is larger than the remaining bytes in the sequence, only the remaining
     * bytes are read. The total number of bytes actually read are returned. The bytes will be placed starting at the
     * destination's {@link WritableSequentialData#position()}. That position and the {@link #position()} of this
     * sequence will both be incremented by the number of bytes read. The destination's limit does not change. If no
     * bytes are available in the sequence, then 0 is returned.
     *
     * <p>The {@code dst} buffer may be partially written to at the time that any of the declared exceptions are thrown.
     *
     * <p>Bytes are read from the sequence one at a time. If there are not {@code length} bytes remaining in this
     * sequence, then a {@link BufferUnderflowException} will be thrown. The {@link #position()} will be
     * incremented by the number of bytes read prior to the exception.
     *
     * @param dst The destination to write to
     * @throws IllegalArgumentException If {@code dst} is this object. To move bytes inside one object, use a method that
     *             takes an offset and a length.
     * @throws UncheckedIOException If an I/O error occurs
     * @return The number of bytes read actually read and placed into {@code dst}
     */
    default long readBytes(@NonNull final WritableSequentialData dst) throws UncheckedIOException {
        if (dst == this) {
            throw new IllegalArgumentException("Cannot copy an object into itself without a range");
        }

        // Read up to maxLength bytes into the dst array. Note the check for `hasRemaining()` is done in the loop
        // because, for streams, we cannot determine ahead of time the total number of available bytes, so we must
        // continue to check as we process each byte. This is not efficient for buffers.
        final var len = dst.remaining();
        long bytesRead = 0;
        for (long i = 0; i < len; i++) {
            if (!hasRemaining()) return i;
            final byte b;
            try {
                b = readByte();
            } catch (EOFException e) {
                return bytesRead;
            }
            // Outside of the try block: an EOFException from the destination doesn't mean that this sequence has ended
            dst.writeByte(b);
            bytesRead++;
        }
        return len;
    }

    /**
     * The same as {@link #readBytes(WritableSequentialData)}. Java calls this version if the destination is declared as a
     * {@link BufferedData}, so that a class can implement a faster copy for it.
     *
     * <p>The default implementation in this interface copies byte by byte. It does not call the other version, because a
     * class may implement that one by calling this one.
     *
     * @param dst The destination {@link BufferedData}
     * @throws IllegalArgumentException If {@code dst} is this object. To move bytes inside one object, use a method that
     *             takes an offset and a length.
     * @throws UncheckedIOException If an I/O error occurs
     * @return The number of bytes read actually read and placed into {@code dst}
     */
    default long readBytes(@NonNull final BufferedData dst) throws UncheckedIOException {
        // Almost the same loop as in the other version. A shared one would make this copy slower in a program that also
        // copies into other kinds of destinations.
        final var len = dst.remaining();
        long bytesRead = 0;
        for (int i = 0; i < len; i++) {
            if (!hasRemaining()) return i;
            try {
                dst.writeByte(readByte());
                bytesRead++;
            } catch (EOFException e) {
                return bytesRead;
            }
        }
        return len;
    }

    /**
     * Read {@code length} bytes from this sequence, returning them as a {@link Bytes} buffer of
     * the read data. The returned bytes will be immutable. The {@link #position()} of this sequence will be
     * incremented by {@code length} bytes.
     *
     * <p>Bytes are read from the sequence one at a time. If there are not {@code length} bytes remaining in this
     * sequence, then a {@link BufferUnderflowException} will be thrown. The {@link #position()} will be
     * incremented by the number of bytes read prior to the exception.
     *
     * @param length The non-negative length in bytes to read
     * @return new {@link Bytes} containing the read data
     * @throws IllegalArgumentException If {@code length} is negative
     * @throws BufferUnderflowException If there are not {@code length} bytes remaining in this sequence
     * @throws UncheckedIOException If an I/O error occurs
     */
    default @NonNull Bytes readBytes(final int length) throws BufferUnderflowException, UncheckedIOException {
        if (length < 0) {
            throw new IllegalArgumentException("Negative length not allowed");
        }

        if (remaining() < length) {
            throw new BufferUnderflowException();
        }

        final var bytes = new byte[length];
        final long bytesRead = readBytes(bytes, 0, length);
        if (bytesRead != length) {
            throw new BufferUnderflowException();
        }
        return Bytes.wrap(bytes);
    }

    /**
     * Return a "view" on the underlying sequence of bytes, starting at the current {@link #position()} and extending
     * {@code length} bytes. The returned bytes may change over time if the underlying data is updated! The
     * {@link #position()} of this sequence will be incremented by {@code length} bytes. The {@link #position()}
     * of the returned sequence will be 0 and its {@link #limit()} and {@link #capacity()} will be {@code length}.
     *
     * <p>If the sequence is a stream, then the returned sequence will be a buffer of the bytes captured by
     * the stream, and will be effectively immutable. If the sequence is a buffer, then the returned sequence
     * will be a dynamic view of the underlying buffer.
     *
     * <p>Bytes are read from the sequence one at a time. If there are not {@code length} bytes remaining in this
     * sequence, then a {@link BufferUnderflowException} will be thrown. The {@link #position()} will be
     * incremented by the number of bytes read prior to the exception.
     *
     * @param length The non-negative length in bytes to read
     * @return new {@link RandomAccessData} containing a view on the read data
     * @throws IllegalArgumentException If length is less than 0
     * @throws BufferUnderflowException If there are no bytes remaining in this sequence and a byte is read
     * @throws UncheckedIOException If an I/O error occurs
     */
    default @NonNull ReadableSequentialData view(final int length)
            throws BufferUnderflowException, UncheckedIOException {
        if (length < 0) {
            throw new IllegalArgumentException("Length cannot be negative");
        }

        final var bytes = new byte[length];
        final var numReadBytes = readBytes(bytes);
        if (numReadBytes != length) {
            throw new BufferUnderflowException();
        }

        return Bytes.wrap(bytes).toReadableSequentialData();
    }

    /**
     * Reads the next four bytes at the current {@link #position()}, composing them into an int value according to the
     * Java standard big-endian byte order, and then increments the {@link #position()} by four.
     *
     * @return The int value at the current {@link #position()}
     * @throws BufferUnderflowException If there are fewer than four bytes remaining
     * @throws UncheckedIOException if an I/O error occurs
     */
    default int readInt() throws BufferUnderflowException, UncheckedIOException {
        // False positive: bytes in "duplicated" fragments are read in opposite order for big vs. little endian
        //noinspection DuplicatedCode
        if (remaining() < Integer.BYTES) {
            throw new BufferUnderflowException();
        }
        final byte b1 = readByte();
        final byte b2 = readByte();
        final byte b3 = readByte();
        final byte b4 = readByte();
        return ((b1 & 0xFF) << 24) | ((b2 & 0xFF) << 16) | ((b3 & 0xFF) << 8) | (b4 & 0xFF);
    }

    /**
     * Reads the next four bytes at the current {@link #position()}, composing them into an int value according to
     * specified byte order, and then increments the {@link #position()} by four.
     *
     * @param byteOrder the byte order, aka endian to use. Should never be null. If it is null, BIG_ENDIAN is used.
     * @return The int value at the current {@link #position()}
     * @throws BufferUnderflowException If there are fewer than four bytes remaining
     * @throws UncheckedIOException if an I/O error occurs
     */
    default int readInt(@NonNull final ByteOrder byteOrder) throws BufferUnderflowException, UncheckedIOException {
        if (byteOrder == ByteOrder.LITTLE_ENDIAN) {
            // False positive: bytes in "duplicated" fragments are read in opposite order for big vs. little endian
            //noinspection DuplicatedCode
            if (remaining() < Integer.BYTES) {
                throw new BufferUnderflowException();
            }
            final byte b4 = readByte();
            final byte b3 = readByte();
            final byte b2 = readByte();
            final byte b1 = readByte();
            return ((b1 & 0xFF) << 24) | ((b2 & 0xFF) << 16) | ((b3 & 0xFF) << 8) | (b4 & 0xFF);
        } else {
            return readInt();
        }
    }

    /**
     * Reads the next four bytes at the current {@link #position()}, composing them into an unsigned int value according
     * to the Java standard big-endian byte order, and then increments the {@link #position()} by four.
     *
     * @return The int value at the current {@link #position()}
     * @throws BufferUnderflowException If there are fewer than four bytes remaining
     * @throws UncheckedIOException if an I/O error occurs
     */
    default long readUnsignedInt() throws BufferUnderflowException, UncheckedIOException {
        return (readInt()) & 0xFFFFFFFFL;
    }

    /**
     * Reads the next four bytes at the current {@link #position()}, composing them into an unsigned int value according
     * to specified byte order, and then increments the {@link #position()} by four.
     *
     * @param byteOrder the byte order, aka endian to use. Should never be null. If it is null, BIG_ENDIAN is used.
     * @return The int value at the current {@link #position()}
     * @throws BufferUnderflowException If there are fewer than four bytes remaining
     * @throws UncheckedIOException if an I/O error occurs
     */
    default long readUnsignedInt(@NonNull final ByteOrder byteOrder)
            throws BufferUnderflowException, UncheckedIOException {
        return (readInt(byteOrder)) & 0xFFFFFFFFL;
    }

    /**
     * Reads the next eight bytes at the current {@link #position()}, composing them into a long value according to the
     * Java standard big-endian byte order, and then increments the {@link #position()} by eight.
     *
     * @return The long value at the current {@link #position()}
     * @throws BufferUnderflowException If there are fewer than eight bytes remaining
     * @throws UncheckedIOException if an I/O error occurs
     */
    default long readLong() throws BufferUnderflowException, UncheckedIOException {
        // False positive: bytes in "duplicated" fragments are read in opposite order for big vs. little endian
        //noinspection DuplicatedCode
        if (remaining() < Long.BYTES) {
            throw new BufferUnderflowException();
        }
        final byte b1 = readByte();
        final byte b2 = readByte();
        final byte b3 = readByte();
        final byte b4 = readByte();
        final byte b5 = readByte();
        final byte b6 = readByte();
        final byte b7 = readByte();
        final byte b8 = readByte();
        return (((long) b1 << 56)
                + ((long) (b2 & 255) << 48)
                + ((long) (b3 & 255) << 40)
                + ((long) (b4 & 255) << 32)
                + ((long) (b5 & 255) << 24)
                + ((b6 & 255) << 16)
                + ((b7 & 255) << 8)
                + (b8 & 255));
    }

    /**
     * Reads the next eight bytes at the current {@link #position()}, composing them into a long value according to
     * specified byte order, and then increments the {@link #position()} by eight.
     *
     * @param byteOrder the byte order, aka endian to use. Should never be null. If it is null, BIG_ENDIAN is used.
     * @return The long value at the current {@link #position()}
     * @throws BufferUnderflowException If there are fewer than eight bytes remaining
     * @throws UncheckedIOException if an I/O error occurs
     */
    default long readLong(@NonNull final ByteOrder byteOrder) throws BufferUnderflowException, UncheckedIOException {
        if (byteOrder == ByteOrder.LITTLE_ENDIAN) {
            // False positive: bytes in "duplicated" fragments are read in opposite order for big vs. little endian
            //noinspection DuplicatedCode
            if (remaining() < Long.BYTES) {
                throw new BufferUnderflowException();
            }
            final byte b8 = readByte();
            final byte b7 = readByte();
            final byte b6 = readByte();
            final byte b5 = readByte();
            final byte b4 = readByte();
            final byte b3 = readByte();
            final byte b2 = readByte();
            final byte b1 = readByte();
            return (((long) b1 << 56)
                    + ((long) (b2 & 255) << 48)
                    + ((long) (b3 & 255) << 40)
                    + ((long) (b4 & 255) << 32)
                    + ((long) (b5 & 255) << 24)
                    + ((b6 & 255) << 16)
                    + ((b7 & 255) << 8)
                    + (b8 & 255));
        } else {
            return readLong();
        }
    }

    /**
     * Reads the next four bytes at the current {@link #position()}, composing them into a float value according to the
     * Java standard big-endian byte order, and then increments the {@link #position()} by four.
     *
     * @return The float value at the current {@link #position()}
     * @throws BufferUnderflowException If there are fewer than four bytes remaining
     * @throws UncheckedIOException if an I/O error occurs
     */
    default float readFloat() throws BufferUnderflowException, UncheckedIOException {
        return Float.intBitsToFloat(readInt());
    }

    /**
     * Reads the next four bytes at the current {@link #position()}, composing them into a float value according to
     * specified byte order, and then increments the {@link #position()} by four.
     *
     * @param byteOrder the byte order, aka endian to use. Should never be null. If it is null, BIG_ENDIAN is used.
     * @return The float value at the current {@link #position()}
     * @throws BufferUnderflowException If there are fewer than four bytes remaining
     * @throws UncheckedIOException if an I/O error occurs
     */
    default float readFloat(@NonNull final ByteOrder byteOrder) throws BufferUnderflowException, UncheckedIOException {
        return Float.intBitsToFloat(readInt(byteOrder));
    }

    /**
     * Reads the next eight bytes at the current {@link #position()}, composing them into a double value according to
     * the Java standard big-endian byte order, and then increments the {@link #position()} by eight.
     *
     * @return The double value at the current {@link #position()}
     * @throws BufferUnderflowException If there are fewer than eight bytes remaining
     * @throws UncheckedIOException if an I/O error occurs
     */
    default double readDouble() throws BufferUnderflowException, UncheckedIOException {
        return Double.longBitsToDouble(readLong());
    }

    /**
     * Reads the next eight bytes at the current {@link #position()}, composing them into a double value according to
     * specified byte order, and then increments the {@link #position()} by eight.
     *
     * @param byteOrder the byte order, aka endian to use. Should never be null. If it is null, BIG_ENDIAN is used.
     * @return The double value at the current {@link #position()}
     * @throws BufferUnderflowException If there are fewer than eight bytes remaining
     * @throws UncheckedIOException if an I/O error occurs
     */
    default double readDouble(@NonNull final ByteOrder byteOrder)
            throws BufferUnderflowException, UncheckedIOException {
        return Double.longBitsToDouble(readLong(byteOrder));
    }

    /**
     * Read a 32bit protobuf varint at current {@link #position()}.
     *
     * @return integer read in var int format
     * @param zigZag use protobuf zigZag varint encoding, optimized for negative numbers
     * @throws BufferUnderflowException If the end of the sequence is reached before the final variable byte fragment
     *                                  is read
     * @throws UncheckedIOException if an I/O error occurs
     */
    default int readVarInt(final boolean zigZag) throws BufferUnderflowException, UncheckedIOException {
        return (int) readVarLong(zigZag);
    }

    /**
     * Read a 64bit protobuf varint at current {@link #position()}.
     *
     * @return long read in var int format
     * @param zigZag use protobuf zigZag varint encoding, optimized for negative numbers
     * @throws BufferUnderflowException If the end of the sequence is reached before the final variable byte fragment
     *                                  is read
     * @throws UncheckedIOException if an I/O error occurs
     * @throws DataEncodingException if the variable long cannot be decoded
     */
    default long readVarLong(final boolean zigZag) throws BufferUnderflowException, UncheckedIOException {
        final byte b;
        int vi;
        long vl;

        if ((vi = readByte()) >= 0) {
            return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
        }

        if ((vi ^= readByte() << 7) < 0) {
            vi ^= (~0 << 7);
            return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
        }

        if ((vi ^= readByte() << 14) >= 0) {
            vi ^= ((~0 << 7) ^ (~0 << 14));
            return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
        }

        if ((vi ^= readByte() << 21) < 0) {
            vi ^= ((~0 << 7) ^ (~0 << 14) ^ (~0 << 21));
            return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
        }

        vl = vi;
        if ((vl ^= (long) readByte() << 28) >= 0L) {
            vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28));
            return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
        }

        if ((vl ^= (long) readByte() << 35) < 0L) {
            vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35));
            return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
        }

        if ((vl ^= (long) readByte() << 42) >= 0L) {
            vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35) ^ (~0L << 42));
            return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
        }

        if ((vl ^= (long) readByte() << 49) < 0L) {
            vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35) ^ (~0L << 42) ^ (~0L << 49));
            return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
        }

        if ((vl ^= (long) readByte() << 56) >= 0L) {
            vl ^= ((~0L << 7)
                    ^ (~0L << 14)
                    ^ (~0L << 21)
                    ^ (~0L << 28)
                    ^ (~0L << 35)
                    ^ (~0L << 42)
                    ^ (~0L << 49)
                    ^ (~0L << 56));
            return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
        }

        if ((b = readByte()) < 0) {
            throw new DataEncodingException("Malformed var int");
        }
        if ((vl ^= (long) b << 63) >= 0L) {
            vl ^= ((~0L << 7)
                    ^ (~0L << 14)
                    ^ (~0L << 21)
                    ^ (~0L << 28)
                    ^ (~0L << 35)
                    ^ (~0L << 42)
                    ^ (~0L << 49)
                    ^ (~0L << 56)
                    ^ (~0L << 63));
            return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
        }

        throw new DataEncodingException("Malformed var int");
    }

    /**
     * Read the bytes of a 64bit protobuf varint at current {@link #position()}.
     *
     * @return bytes of the long read in var int format
     * @throws BufferUnderflowException If the end of the sequence is reached before the final variable byte fragment
     *                                  is read
     * @throws UncheckedIOException if an I/O error occurs
     * @throws DataEncodingException if the variable long cannot be decoded
     */
    default Bytes readVarLongBytes() throws BufferUnderflowException, UncheckedIOException {
        final byte[] bytes = new byte[10];
        for (int i = 0; i < 10; i++) {
            bytes[i] = readByte();
            if (bytes[i] >= 0) {
                return Bytes.wrap(bytes, 0, i + 1);
            }
        }
        throw new DataEncodingException("Malformed var int");
    }

    /**
     * Convenience method to get a InputStream on this ReadableSequentialData
     *
     * @return A new InputStream that reads data from this ReadableSequentialData
     */
    default InputStream asInputStream() {
        return new ReadableSequentialDataInputStream(this);
    }

    /**
     * InputStream that reads from a ReadableSequentialData
     */
    class ReadableSequentialDataInputStream extends InputStream {
        final ReadableSequentialData sequentialData;

        public ReadableSequentialDataInputStream(@NonNull final ReadableSequentialData sequentialData) {
            this.sequentialData = sequentialData;
        }

        @Override
        public int read() {
            try {
                return sequentialData.readUnsignedByte();
            } catch (BufferUnderflowException e) {
                return -1;
            }
        }
        /*
         These should work but readBytes() & readBytes(byte[], int, int) do not handle EOF correctly

        @Override
        public int read(byte[] b) {
            return (int) sequentialData.readBytes(b);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return (int) sequentialData.readBytes(b, off, len);
        }
        */
    }
}
