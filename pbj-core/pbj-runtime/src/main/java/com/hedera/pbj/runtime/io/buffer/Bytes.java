// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.runtime.io.buffer;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.runtime.hashing.XXH3_64;
import com.hedera.pbj.runtime.io.DataEncodingException;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.UnsafeUtils;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.SignatureException;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;

/**
 * An immutable representation of a byte array. This class is designed to be efficient and usable across threads.
 * <p>
 * Note that the immutability implementation here serves the primary purpose of preventing silly mistakes rather than
 * as a security feature. By using some non-trivial APIs provided by this class, it's actually possible to obtain
 * a reference to the underlying Java byte array that stores the data and modify it. While it's an undesirable side
 * effect, these APIs exist by design to allow for faster performance. It is assumed that the users of these APIs
 * will not try to modify the data on purpose. See `writeTo()`, `updateSignature()`, and `verifySignature()` methods
 * Javadocs below for more details.
 */
@SuppressWarnings("unused")
public final class Bytes implements RandomAccessData, Comparable<Bytes> {

    /** An instance of an empty {@link Bytes} */
    public static final Bytes EMPTY = new Bytes(new byte[0]);

    /** Sorts {@link Bytes} according to their length, shorter first. */
    public static final Comparator<Bytes> SORT_BY_LENGTH =
            (Bytes o1, Bytes o2) -> Comparator.comparingLong(Bytes::length).compare(o1, o2);

    /** Sorts {@link Bytes} according to their byte values, lower valued bytes first.
     * Bytes are compared on a signed basis.
     */
    public static final Comparator<Bytes> SORT_BY_SIGNED_VALUE = valueSorter(Byte::compare);

    /** Sorts {@link Bytes} according to their byte values, lower valued bytes first.
     * Bytes are compared on an unsigned basis
     */
    public static final Comparator<Bytes> SORT_BY_UNSIGNED_VALUE = valueSorter(Byte::compareUnsigned);

    static {
        // Bytes are read through a RandomAccessSequenceAdapter, which installs the access too; installing it here as
        // well keeps every class ArrayInputsAccess reads the same
        ArrayInputsAccess.install();
    }

    /** byte[] used as backing buffer */
    private final byte[] buffer;

    /**
     * The offset within the backing buffer where this {@link Bytes} starts. To prevent array copies, we sometimes
     * want to have a "view" or "slice" of another buffer, where we begin at some offset and have a length.
     */
    private final int start;

    /**
     * The number of bytes in this {@link Bytes}. To prevent array copies, we sometimes want to have a "view" or
     * "slice" of another buffer, where we begin at some offset and have a length.
     */
    private final int length;

    /** The backing array, for {@link ArrayInputsAccess}. */
    byte[] backingArray() {
        return buffer;
    }

    /** The index of this value's first byte in the backing array, for {@link ArrayInputsAccess}. */
    int backingOffset() {
        return start;
    }

    /**
     * The hash code of this {@link Bytes}. This is cached to avoid recomputing it multiple times.
     */
    private int hashCode = 0;

    /// Cached read-only MemorySegment backed by this Bytes instance.
    private MemorySegment memorySegment = null;

    /**
     * Create a new ByteOverByteBuffer over given byte array. This does not copy data it just wraps so
     * any changes to arrays contents will be effected here.
     *
     * @param data The data t
     */
    private Bytes(@NonNull final byte[] data) {
        this(data, 0, data.length);
    }

    /**
     * Create a new ByteOverByteBuffer over given byte array. This does not copy data it just wraps so
     * any changes to arrays contents will be effected here.
     *
     * @param data The data t
     * @param offset The offset within that buffer to start
     * @param length The length of bytes staring at offset to wrap
     */
    private Bytes(@NonNull final byte[] data, final int offset, final int length) {
        this.buffer = requireNonNull(data);
        this.start = offset;
        this.length = length;

        if (offset < 0 || offset > data.length) {
            throw new IndexOutOfBoundsException(
                    "Offset " + offset + " is out of bounds for buffer of length " + data.length);
        }

        if (length < 0) {
            throw new IllegalArgumentException("Length " + length + " is negative");
        }

        if (offset + length > data.length) {
            throw new IllegalArgumentException("Length " + length + " is too large buffer of length " + data.length
                    + " starting at offset " + offset);
        }
    }

    // ================================================================================================================
    // Static Methods

    /**
     * Create a new {@link Bytes} over the contents of the given byte array. This does not copy data it just
     * wraps so any changes to array's contents will be visible in the returned result.
     *
     * @param byteArray The byte array to wrap
     * @return new {@link Bytes} with same contents as byte array
     * @throws NullPointerException if byteArray is null
     */
    @NonNull
    public static Bytes wrap(@NonNull final byte[] byteArray) {
        return new Bytes(byteArray);
    }

    /**
     * Create a new {@link Bytes} over the contents of the given byte array. This does not copy data it just
     * wraps so any changes to arrays contents will be visible in the returned result.
     *
     * @param byteArray The byte array to wrap
     * @param offset The offset within that buffer to start. Must be &gt;= 0 and &lt; byteArray.length
     * @param length The length of bytes staring at offset to wrap. Must be &gt;= 0 and &lt; byteArray.length - offset
     * @return new {@link Bytes} with same contents as byte array
     * @throws NullPointerException if byteArray is null
     * @throws IndexOutOfBoundsException if offset or length are out of bounds
     * @throws IllegalArgumentException if length is negative
     */
    @NonNull
    public static Bytes wrap(@NonNull final byte[] byteArray, final int offset, final int length) {
        return new Bytes(byteArray, offset, length);
    }

    /**
     * Create a new Bytes with the contents of a UTF8 encoded String.
     *
     * @param string The UFT8 encoded string to wrap
     * @return new {@link Bytes} with string contents UTF8 encoded
     * @throws NullPointerException if string is null
     */
    @NonNull
    public static Bytes wrap(@NonNull final String string) {
        return new Bytes(string.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Create a new Bytes with the contents of a UTF8 Base64 encoded String.
     *
     * @param string The base64 UFT8 encoded string to decode
     * @return new {@link Bytes} with string contents decoded from base64
     * @throws NullPointerException if string is null
     */
    @NonNull
    public static Bytes fromBase64(@NonNull final String string) {
        return new Bytes(Base64.getDecoder().decode(string));
    }

    /**
     * Create a new Bytes with the contents of a UTF8 hex encoded String.
     *
     * @param string The hex UFT8 encoded string to decode
     * @return new {@link Bytes} with string contents decoded from hex
     * @throws NullPointerException if string is null
     */
    @NonNull
    public static Bytes fromHex(@NonNull final String string) {
        return new Bytes(HexFormat.of().parseHex(string.toLowerCase()));
    }

    /**
     * Creates a new Bytes object by merging the bytes from the given bytes1 and bytes2.
     * @param bytes1 first Bytes
     * @param bytes2 second Bytes
     * @return a Bytes object with bytes of bytes1 followed by bytes of bytes2
     */
    @NonNull
    public static Bytes merge(@NonNull final Bytes bytes1, @NonNull final Bytes bytes2) {
        final byte[] array = new byte[bytes1.length + bytes2.length];
        System.arraycopy(bytes1.buffer, bytes1.start, array, 0, bytes1.length);
        System.arraycopy(bytes2.buffer, bytes2.start, array, bytes1.length, bytes2.length);
        return new Bytes(array);
    }

    /**
     * Returns the first byte offset of {@code needle} inside {@code haystack},
     * or –1 if it is not present.
     * <p>
     * Offsets are *relative to the start of the Bytes slice*, so 0 means
     * “starts exactly at haystack.start”.
     * </p>
     */
    public static int indexOf(@NonNull final Bytes haystack, @NonNull final Bytes needle) {
        requireNonNull(haystack);
        requireNonNull(needle);
        final int nLen = (int) needle.length();
        final int hLen = (int) haystack.length();
        // Empty needle found at index zero in any haystack
        if (nLen == 0) {
            return 0;
        }
        // Needle doesn't fit into haystack, so it cannot be found
        if (nLen > hLen) {
            return -1;
        }

        final byte[] hBuf = haystack.buffer;
        final byte[] nBuf = needle.buffer;
        final int hBase = haystack.start;
        final int nBase = needle.start;
        final int hLast = hBase + hLen - nLen;

        // Cheap first-byte heuristic so we don’t call mismatch() too often
        final byte first = nBuf[nBase];
        for (int i = hBase; i <= hLast; i++) {
            if (hBuf[i] != first) {
                continue;
            }
            // SIMD–accelerated block comparison.
            if (Arrays.mismatch(hBuf, i, i + nLen, nBuf, nBase, nBase + nLen) < 0) {
                return i - hBase;
            }
        }
        return -1;
    }

    // ================================================================================================================
    // Object Methods

    @Override
    public int getInt(final long offset) {
        return getInt(offset, ByteOrder.BIG_ENDIAN);
    }

    @Override
    public int getInt(final long offset, @NonNull final ByteOrder byteOrder) {
        return UnsafeUtils.getInt(buffer, Math.toIntExact(start + offset), byteOrder);
    }

    @Override
    public long getLong(final long offset) {
        return getLong(offset, ByteOrder.BIG_ENDIAN);
    }

    @Override
    public long getLong(final long offset, @NonNull final ByteOrder byteOrder) {
        return UnsafeUtils.getLong(buffer, Math.toIntExact(start + offset), byteOrder);
    }

    /**
     * Duplicate this {@link Bytes} by making a copy of the underlying byte array and returning a new {@link Bytes}
     * over the copied data. Use this method when you need to wrap a copy of a byte array:
     *
     * <pre>
     *     final var arr = new byte[] { 1, 2, 3 };
     *     final var bytes = Bytes.wrap(arr).replicate();
     *     arr[0] = 4; // this modification will NOT be visible in the "bytes" instance
     * </pre>
     *
     * <p>Implementation note: since we will be making an array copy, if the source array had an offset and length,
     * the newly copied array will only contain the bytes between the offset and length of the original array.
     *
     * @return A new {@link Bytes} instance with a copy of the underlying byte array data.
     */
    @NonNull
    public Bytes replicate() {
        final var bytes = new byte[length];
        System.arraycopy(buffer, start, bytes, 0, length);
        return new Bytes(bytes, 0, length);
    }

    /**
     * Checks if this {@link Bytes} contains the given {@link Bytes} as a sub-sequence.
     * @param needle the {@link Bytes} to search for
     * @return true if this {@link Bytes} contains the given {@link Bytes} as a sub-sequence, false otherwise
     */
    public boolean contains(@NonNull final Bytes needle) {
        requireNonNull(needle);
        return indexOf(this, needle) >= 0;
    }

    /**
     * A helper method for efficient copy of our data into another ByteBuffer.
     * The destination buffers position is updated.
     * The destination object may receive a direct reference to the underlying byte array, and it MUST NOT modify it.
     *
     * @param dst the buffer to copy into
     * @return the number of bytes copied
     */
    public int writeTo(@NonNull final ByteBuffer dst) {
        dst.put(buffer, start, length);
        return length;
    }

    /**
     * A helper method for efficient copy of our data into another ByteBuffer.
     * The destination buffers position is updated.
     * The destination object may receive a direct reference to the underlying byte array, and it MUST NOT modify it.
     *
     * @param dst the buffer to copy into
     * @param dstOffset The offset from the start of this {@link Bytes} object to get the bytes from.
     * @param length The number of bytes to extract.
     * @return the number of bytes copied
     */
    public int writeTo(@NonNull final ByteBuffer dst, final int dstOffset, final int length) {
        dst.put(buffer, Math.toIntExact(start + dstOffset), length);
        return length;
    }

    /**
     * A helper method for efficient copy of our data into a byte array.
     *
     * @param dst the byte array to copy into
     * @param dstOffset the offset into the destination array to start copying into
     * @return the number of bytes copied
     */
    public int writeTo(@NonNull final byte[] dst, final int dstOffset) {
        System.arraycopy(buffer, start, dst, dstOffset, length);
        return length;
    }

    /**
     * {@inheritDoc}
     *
     * <p>The destination object may receive a direct reference to the underlying byte array, and it MUST NOT modify it.
     */
    @Override
    public long writeTo(@NonNull final OutputStream outStream) {
        try {
            outStream.write(buffer, start, length);
            return length;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>The destination object may receive a direct reference to the underlying byte array, and it MUST NOT modify it.
     */
    @Override
    public long writeTo(@NonNull final OutputStream outStream, final long offset, final long length) {
        validateOffsetLength(offset, length);
        try {
            outStream.write(buffer, calculateOffset(offset), Math.toIntExact(length));
            return length;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * A helper method for efficient copy of our data into an WritableSequentialData without creating a defensive copy
     * of the data. The implementation relies on a well-behaved WritableSequentialData that doesn't modify the buffer data.
     * The destination object may receive a direct reference to the underlying byte array, and it MUST NOT modify it.
     *
     * @param dst The writable sequential object to write to
     */
    public long writeTo(@NonNull final WritableSequentialData dst) {
        dst.writeBytes(buffer, start, length);
        return length;
    }

    /**
     * A helper method for efficient copy of our data into an WritableSequentialData without creating a defensive copy
     * of the data. The implementation relies on a well-behaved WritableSequentialData that doesn't modify the buffer data.
     * The destination object may receive a direct reference to the underlying byte array, and it MUST NOT modify it.
     *
     * @param dst The writable sequential object to write to
     * @param offset The offset from the start of this {@link Bytes} object to get the bytes from
     * @param length The number of bytes to write
     */
    public long writeTo(@NonNull final WritableSequentialData dst, final long offset, final long length) {
        validateOffsetLength(offset, length);
        dst.writeBytes(buffer, calculateOffset(offset), Math.toIntExact(length));
        return length;
    }

    @Override
    public long writeTo(@NonNull final RandomAccessData dst, final long dstOffset) {
        return dst.putBytes(dstOffset, buffer, start, length);
    }

    @Override
    public long writeTo(
            @NonNull final RandomAccessData dst, final long dstOffset, final long offset, final long length) {
        validateOffsetLength(offset, length);
        return dst.putBytes(dstOffset, buffer, calculateOffset(offset), Math.toIntExact(length));
    }

    /**
     * A helper method for efficient copy of our data into a MemorySegment starting at a given offset
     * without creating a defensive copy of the data or writing each byte one at a time.
     *
     * @param dst a destination MemorySegment
     * @param dstOffset a position at the destination `segment` to write data at
     * @return the number of bytes copied
     */
    public long writeTo(@NonNull MemorySegment dst, final long dstOffset) {
        MemorySegment.copy(buffer, start, dst, ValueLayout.JAVA_BYTE, dstOffset, length);
        return length;
    }

    /**
     * A helper method for efficient copy of our data into an MessageDigest without creating a defensive copy
     * of the data. The implementation relies on a well-behaved MessageDigest that doesn't modify the buffer data.
     * The destination object may receive a direct reference to the underlying byte array, and it MUST NOT modify it.
     *
     * @param digest the MessageDigest to copy into
     */
    @Override
    public long writeTo(@NonNull final MessageDigest digest) {
        digest.update(buffer, start, length);
        return length;
    }

    @Override
    public long writeTo(@NonNull final MessageDigest digest, final long offset, final long length) {
        validateOffsetLength(offset, length);
        digest.update(buffer, calculateOffset(offset), Math.toIntExact(length));
        return length;
    }

    /**
     * A helper method for efficient copy of our data into an MessageDigest without creating a defensive copy
     * of the data. The implementation relies on a well-behaved MessageDigest that doesn't modify the buffer data.
     * The destination object may receive a direct reference to the underlying byte array, and it MUST NOT modify it.
     *
     * @param digest the MessageDigest to copy into
     * @param offset The offset from the start of this {@link Bytes} object to get the bytes from.
     * @param length The number of bytes to extract.
     */
    public void writeTo(@NonNull final MessageDigest digest, final int offset, final int length) {
        digest.update(buffer, Math.toIntExact(start + offset), length);
    }

    /**
     * Same as {@link #updateSignature(Signature, int, int)} with offset 0 and length equal to the length of this
     * {@link Bytes} object.
     * The destination object may receive a direct reference to the underlying byte array, and it MUST NOT modify it.
     */
    public void updateSignature(@NonNull final Signature signature) throws SignatureException {
        signature.update(buffer, start, length);
    }

    /**
     * A helper method for efficient copy of our data into a Signature without creating a defensive copy of the data.
     * The implementation relies on a well-behaved Signature that doesn't modify the buffer data. Calls the
     * {@link Signature#update(byte[], int, int)} method with all the data in this {@link Bytes} object. This method
     * should be used when the data in the buffer should be validated or signed.
     * The destination object may receive a direct reference to the underlying byte array, and it MUST NOT modify it.
     *
     * @param signature The Signature to update
     * @param offset    The offset from the start of this {@link Bytes} object to get the bytes from
     * @param length    The number of bytes to extract
     * @throws SignatureException If the Signature instance throws this exception
     */
    public void updateSignature(@NonNull final Signature signature, final int offset, final int length)
            throws SignatureException {
        validateOffsetLength(offset, length);
        signature.update(buffer, calculateOffset(offset), length);
    }

    /**
     * Same as {@link #verifySignature(Signature, int, int)} with offset 0 and length equal to the length of this
     * {@link Bytes} object.
     * The destination object may receive a direct reference to the underlying byte array, and it MUST NOT modify it.
     */
    public boolean verifySignature(@NonNull final Signature signature) throws SignatureException {
        return signature.verify(buffer, start, length);
    }

    /**
     * A helper method for efficient copy of our data into a Signature without creating a defensive copy of the data.
     * The implementation relies on a well-behaved Signature that doesn't modify the buffer data. Calls the
     * {@link Signature#verify(byte[], int, int)} method with all the data in this {@link Bytes} object. This method
     * should be used when the data in the buffer is a signature that should be verified.
     * The destination object may receive a direct reference to the underlying byte array, and it MUST NOT modify it.
     *
     * @param signature the Signature to use to verify
     * @param offset    The offset from the start of this {@link Bytes} object to get the bytes from
     * @param length    The number of bytes to extract
     * @return true if the signature is valid, false otherwise
     * @throws SignatureException If the Signature instance throws this exception
     */
    public boolean verifySignature(@NonNull final Signature signature, final int offset, final int length)
            throws SignatureException {
        validateOffsetLength(offset, length);
        return signature.verify(buffer, calculateOffset(offset), length);
    }

    /**
     * Create and return a new {@link ReadableSequentialData} that is backed by this {@link Bytes}.
     *
     * @return A {@link ReadableSequentialData} backed by this {@link Bytes}.
     */
    @NonNull
    public ReadableSequentialData toReadableSequentialData() {
        return new RandomAccessSequenceAdapter(this);
    }

    /**
     * Exposes this {@link Bytes} as an {@link InputStream}. This is a zero-copy operation.
     *
     * @return An {@link InputStream} that streams over the full set of data in this {@link Bytes}.
     */
    @NonNull
    public InputStream toInputStream() {
        return new InputStream() {
            private long pos = 0;

            @Override
            public int read() throws IOException {
                if (length - pos <= 0) {
                    return -1;
                }

                try {
                    return getUnsignedByte(pos++);
                } catch (UncheckedIOException e) {
                    throw e.getCause();
                }
            }
        };
    }

    /**
     * Exposes this {@link Bytes} as a read-only {@link MemorySegment}. This is a zero-copy operation.
     *
     * @return a read-only on-heap MemorySegment mapping this Bytes' content
     */
    public MemorySegment toMemorySegment() {
        // No synchronization for performance reasons. Rely on eventual consistency.
        if (memorySegment != null) {
            return memorySegment;
        }
        return memorySegment =
                MemorySegment.ofArray(buffer).asSlice(start, length).asReadOnly();
    }

    /**
     * Compare this {@link Bytes} object to another {@link Bytes} object. The comparison is done on a byte-by-byte
     * @param otherData the object to be compared.
     * @return a negative integer, zero, or a positive integer as this object is less than, equal to, or greater than
     */
    @Override
    public int compareTo(Bytes otherData) {
        // Compare the lengths first
        final int minLength = Math.min(length, otherData.length);
        for (int i = 0; i < minLength; i++) {
            final int compare = Byte.compareUnsigned(getByte(i), otherData.getByte(i));
            if (compare != 0) {
                return compare;
            }
        }
        // If all compared elements are equal, the shorter array is considered less
        return Integer.compare(length, otherData.length);
    }

    /**
     * toString that outputs data in buffer in bytes.
     *
     * @return nice debug output of buffer contents
     */
    @Override
    @NonNull
    public String toString() {
        return HexFormat.of().formatHex(buffer, start, start + length);
    }

    /**
     * Returns a Base64 encoded string of the bytes in this object.
     *
     * @return Base64 encoded string of the bytes in this object.
     */
    public String toBase64() {
        if (start == 0 && buffer.length == length) {
            return Base64.getEncoder().encodeToString(buffer);
        } else {
            byte[] bytes = new byte[length];
            getBytes(0, bytes);
            return Base64.getEncoder().encodeToString(bytes);
        }
    }

    /**
     * Returns a Hex encoded string of the bytes in this object.
     *
     * @return Hex encoded string of the bytes in this object.
     */
    public String toHex() {
        return HexFormat.of().formatHex(buffer, start, start + length);
    }

    /**
     * Equals, important that it works for all subclasses of Bytes as well. As any 2 Bytes classes with same contents of
     * bytes are equal
     *
     * @param o the other Bytes object to compare to for equality
     * @return true if o instance of Bytes and contents match
     */
    @Override
    public boolean equals(@Nullable final Object o) {
        if (this == o) return true;
        if (!(o instanceof Bytes that)) return false;
        // Don't force the hashCode computation, but if both are present, then we can short-circuit the logic:
        if (hashCode != 0 && that.hashCode != 0 && hashCode != that.hashCode) {
            return false;
        }
        return Arrays.equals(buffer, start, start + length, that.buffer, that.start, that.start + that.length);
    }

    /**
     * Compute hash code for Bytes based on all bytes of content
     *
     * @return unique for any given content
     */
    @Override
    public int hashCode() {
        if (hashCode == 0) {
            // It was tested thoroughly that casting 64 bit hash to int gives good distribution result as XXH3 produces
            // such good random distribution of hashes. This is the standard to get 32bit hash from XXH3.
            hashCode = (int) XXH3_64.DEFAULT_INSTANCE.hashBytesToLong(buffer, start, length);
        }
        return hashCode;
    }

    // ================================================================================================================
    // RandomAccessData Methods

    /** {@inheritDoc} */
    @Override
    public long length() {
        return length;
    }

    /** {@inheritDoc} */
    @Override
    public byte getByte(final long offset) {
        if (length == 0) {
            throw new BufferUnderflowException();
        }

        validateOffset(offset);
        return buffer[Math.toIntExact(start + offset)];
    }

    /** {@inheritDoc} */
    @Override
    public long getBytes(final long offset, @NonNull final byte[] dst, final int dstOffset, final int maxLength) {
        if (maxLength < 0) {
            throw new IllegalArgumentException("Negative maxLength not allowed");
        }
        final var len = Math.min(maxLength, length - offset);
        // Maybe this instance is empty and there is nothing to get
        if (len == 0) {
            return 0;
        }
        validateOffset(offset);
        // This is a faster implementation than the default, since it has access to the entire byte array
        // and can do a system array copy instead of a loop.
        System.arraycopy(buffer, Math.toIntExact(start + offset), dst, dstOffset, Math.toIntExact(len));
        return len;
    }

    /** {@inheritDoc} */
    @Override
    public long getBytes(final long offset, @NonNull final ByteBuffer dst) {
        final var len = Math.min(dst.remaining(), length() - offset);
        // Maybe this instance is empty and there is nothing to get
        if (len == 0) {
            return 0;
        }
        validateOffset(offset);
        // This is a faster implementation than the default, since it has access to the entire byte array
        // and can do a system array copy instead of a loop.
        dst.put(buffer, Math.toIntExact(start + offset), Math.toIntExact(len));
        return len;
    }

    /** {@inheritDoc} */
    @Override
    public long getBytes(final long offset, @NonNull final BufferedData dst) {
        final var len = Math.min(dst.remaining(), length() - offset);
        // Maybe this instance is empty and there is nothing to get
        if (len == 0) {
            return 0;
        }
        validateOffset(offset);
        // This is a faster implementation than the default, since it has access to the entire byte array
        // and can do a system array copy instead of a loop.
        dst.writeBytes(buffer, Math.toIntExact(start + offset), Math.toIntExact(len));
        return len;
    }

    /** {@inheritDoc} */
    @NonNull
    @Override
    public Bytes getBytes(final long offset, final long len) {
        if (len < 0) {
            throw new IllegalArgumentException("Negative len not allowed");
        }
        if (length() - offset < len) {
            throw new BufferUnderflowException();
        }
        // Maybe this instance is empty and there is nothing to get
        if (len == 0) {
            return Bytes.EMPTY;
        }
        validateOffset(offset);
        // Our buffer is assumed to be immutable, so we can just return a new Bytes object that wraps the same buffer
        return new Bytes(buffer, Math.toIntExact(start + offset), Math.toIntExact(len));
    }

    /** {@inheritDoc} */
    @NonNull
    @Override
    public String asUtf8String(final long offset, final long len) {
        if (len < 0) {
            throw new IllegalArgumentException("Negative len not allowed");
        }
        if (length() - offset < len) {
            throw new IndexOutOfBoundsException();
        }
        if (len == 0) {
            return "";
        }
        validateOffset(offset);
        return new String(buffer, Math.toIntExact(start + offset), Math.toIntExact(len), StandardCharsets.UTF_8);
    }

    /** {@inheritDoc} */
    @Override
    public boolean contains(final long offset, @NonNull final byte[] bytes) {
        final int len = bytes.length;
        if (length() - offset < len) {
            return false;
        }
        validateOffset(offset);
        return Arrays.equals(
                buffer, Math.toIntExact(start + offset), Math.toIntExact(start + offset + len), bytes, 0, len);
    }

    /** {@inheritDoc} */
    @NonNull
    @Override
    public Bytes slice(final long offset, final long length) {
        return getBytes(offset, length);
    }

    /** * Gets a byte[] of the bytes of this {@link Bytes} object..
     *
     * @return a clone of the bytes of this {@link Bytes} object or null.
     */
    @NonNull
    public byte[] toByteArray() {
        return toByteArray(0, length);
    }

    /** * Gets a byte[] of the bytes of this {@link Bytes} object.
     *
     * @param offset The start offset to get the bytes from.
     * @param len The number of bytes to get.
     * @return a clone of the bytes of this {@link Bytes} object.
     */
    @NonNull
    public byte[] toByteArray(final int offset, final int len) {
        if (len < 0) {
            throw new IllegalArgumentException("Negative len not allowed");
        }
        byte[] ret = new byte[len];
        getBytes(offset, ret, 0, ret.length);
        return ret;
    }

    private void validateOffset(final long offset) {
        if ((offset < 0) || (offset >= this.length)) {
            throw new IndexOutOfBoundsException("offset=" + offset + ", length=" + this.length);
        }
    }

    /**
     * Validates whether the offset and length supplied to a method are within the bounds of the Bytes object.
     *
     * @param suppliedOffset the offset supplied
     * @param suppliedLength the length supplied
     */
    private void validateOffsetLength(final long suppliedOffset, final long suppliedLength) {
        if (suppliedOffset < 0 || suppliedLength < 0) {
            throw new IllegalArgumentException("Negative length or offset not allowed");
        }
        if (suppliedOffset + suppliedLength > length) {
            throw new IndexOutOfBoundsException(
                    "The offset(%d) and length(%d) provided are out of bounds for this Bytes object, which has a length of %d"
                            .formatted(suppliedOffset, suppliedLength, length));
        }
    }

    /**
     * Calculates the offset from the start for the given supplied offset.
     *
     * @param suppliedOffset the offset supplied
     * @return the calculated offset
     */
    private int calculateOffset(final long suppliedOffset) {
        return Math.toIntExact(start + suppliedOffset);
    }

    /** Sorts {@link Bytes} according to their byte values, lower valued bytes first.
     * Bytes are compared using the passed in Byte Comparator
     */
    private static Comparator<Bytes> valueSorter(@NonNull final Comparator<Byte> byteComparator) {
        return (Bytes o1, Bytes o2) -> {
            final var val = Math.min(o1.length(), o2.length());
            for (long i = 0; i < val; i++) {
                final var byteComparison = byteComparator.compare(o1.getByte(i), o2.getByte(i));
                if (byteComparison != 0) {
                    return byteComparison;
                }
            }

            // In case one of the buffers is longer than the other and the first n bytes (where n in the length of the
            // shorter buffer) are equal, the buffer with the shorter length is first in the sort order.
            long len = o1.length() - o2.length();
            if (len == 0) {
                return 0;
            }
            return ((len > 0) ? 1 : -1);
        };
    }

    /**
     * Appends a {@link Bytes} object to this {@link Bytes} object, producing a new immutable {link Bytes} object.
     * @param bytes The {@link Bytes} object to append.
     * @return A new {link Bytes} object containing the concatenated bytes and b.
     * @throws BufferUnderflowException if the buffer is empty
     * @throws IndexOutOfBoundsException If the given {@code offset} is negative or not less than Bytes.length()
     */
    @NonNull
    public Bytes append(@NonNull final Bytes bytes) {
        // The length field of Bytes is int. The length() returns always an int,
        // so safe to cast.
        long length = this.length();
        byte[] newBytes = new byte[(int) (length + (int) bytes.length())];
        this.getBytes(0, newBytes, 0, (int) length);
        bytes.getBytes(0, newBytes, (int) length, (int) bytes.length());
        return Bytes.wrap(newBytes);
    }

    /**
     * Appends a {@link RandomAccessData} object to this {@link Bytes} object, producing a new immutable {link Bytes} object.
     * @param data The {@link RandomAccessData} object to append.
     * @return A new {link Bytes} object containing the concatenated bytes and b.
     * @throws BufferUnderflowException if the buffer is empty
     * @throws IndexOutOfBoundsException If the given {@code offset} is negative or not less than Bytes.length()
     */
    @NonNull
    public Bytes append(@NonNull final RandomAccessData data) {
        // The length field of Bytes is int. The length(0 returns always an int,
        // so safe to cast.
        byte[] newBytes = new byte[(int) (this.length() + (int) data.length())];
        int length1 = (int) this.length();
        this.getBytes(0, newBytes, 0, length1);
        data.getBytes(0, newBytes, length1, (int) data.length());
        return Bytes.wrap(newBytes);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int getVarInt(final long offset, final boolean zigZag) {
        return (int) getVar(Math.toIntExact(offset), zigZag);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public long getVarLong(final long offset, final boolean zigZag) {
        return getVar(Math.toIntExact(offset), zigZag);
    }

    private long getVar(int offset, final boolean zigZag) {
        if ((offset < 0) || (offset >= length)) {
            throw new IndexOutOfBoundsException();
        }
        offset += start;

        int vi;
        long vl;
        final int limit = Math.min(start + length, offset + 10);

        fastpath:
        {
            if (offset == limit) break fastpath;

            if ((vi = buffer[offset++]) >= 0) {
                return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
            } else if (offset + 9 == limit) {
                // Fast path w/o any limit checks if we have 9 more buffer
                if ((vi ^= buffer[offset++] << 7) < 0) {
                    vi ^= (~0 << 7);
                    return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
                }

                if ((vi ^= buffer[offset++] << 14) >= 0) {
                    vi ^= ((~0 << 7) ^ (~0 << 14));
                    return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
                }

                if ((vi ^= buffer[offset++] << 21) < 0) {
                    vi ^= ((~0 << 7) ^ (~0 << 14) ^ (~0 << 21));
                    return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
                }

                vl = vi;
                if ((vl ^= (long) buffer[offset++] << 28) >= 0L) {
                    vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28));
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if ((vl ^= (long) buffer[offset++] << 35) < 0L) {
                    vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35));
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if ((vl ^= (long) buffer[offset++] << 42) >= 0L) {
                    vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35) ^ (~0L << 42));
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if ((vl ^= (long) buffer[offset++] << 49) < 0L) {
                    vl ^= ((~0L << 7)
                            ^ (~0L << 14)
                            ^ (~0L << 21)
                            ^ (~0L << 28)
                            ^ (~0L << 35)
                            ^ (~0L << 42)
                            ^ (~0L << 49));
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if ((vl ^= (long) buffer[offset++] << 56) >= 0L) {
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

                if (buffer[offset++] < 0) break fastpath;
                if ((vl ^= (long) buffer[offset - 1] << 63) >= 0L) {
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
            }
        }

        slowpath:
        {
            // Slower path because this is an array/buffer, and we have less than 9 (or even 10) buffer ahead
            if (offset >= limit) break slowpath;

            // Since the above check is false, the offset was incremented in the fastpath above, and vi is actually
            // assigned there. However, javac is unable to see this and throw an error. So we re-initialize it.
            // This byte is in CPU L1 cache, so this should be fast. Also, this is a slowpath anyway.
            vi = buffer[offset - 1];
            if ((vi ^= buffer[offset++] << 7) < 0) {
                vi ^= (~0 << 7);
                return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
            }
            if (offset >= limit) break slowpath;

            if ((vi ^= buffer[offset++] << 14) >= 0) {
                vi ^= ((~0 << 7) ^ (~0 << 14));
                return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
            }
            if (offset >= limit) break slowpath;

            if ((vi ^= buffer[offset++] << 21) < 0) {
                vi ^= ((~0 << 7) ^ (~0 << 14) ^ (~0 << 21));
                return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
            }
            if (offset >= limit) break slowpath;

            vl = vi;
            if ((vl ^= (long) buffer[offset++] << 28) >= 0L) {
                vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28));
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            if ((vl ^= (long) buffer[offset++] << 35) < 0L) {
                vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35));
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            if ((vl ^= (long) buffer[offset++] << 42) >= 0L) {
                vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35) ^ (~0L << 42));
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            if ((vl ^= (long) buffer[offset++] << 49) < 0L) {
                vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35) ^ (~0L << 42) ^ (~0L << 49));
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            if ((vl ^= (long) buffer[offset++] << 56) >= 0L) {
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
            if (offset >= limit || buffer[offset++] < 0) break slowpath;

            if ((vl ^= (long) buffer[offset - 1] << 63) >= 0L) {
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
        }

        throw new DataEncodingException("Malformed var int");
    }
}
