// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.runtime.io.buffer;

import com.hedera.pbj.runtime.io.DataEncodingException;
import com.hedera.pbj.runtime.io.UnsafeUtils;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/**
 * BufferedData subclass for instances backed by direct byte buffers. Provides slightly more optimized
 * versions of several methods to get / read / write bytes using {@link UnsafeUtils} methods.
 */
final class DirectBufferedData extends BufferedData {

    DirectBufferedData(final ByteBuffer buffer) {
        super(buffer);
        if (!buffer.isDirect()) {
            throw new IllegalArgumentException("Cannot create a DirectBufferedData over a heap byte buffer");
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public long getBytes(final long offset, @NonNull final byte[] dst, final int dstOffset, final int maxLength) {
        validateLen(maxLength);
        final long len = Math.min(maxLength, length() - offset);
        checkOffsetToRead(offset, length(), len);
        if (len == 0) {
            return 0;
        }
        checkOffsetToWrite(dstOffset, dst.length, len);
        UnsafeUtils.getDirectBufferToArray(buffer, offset, dst, dstOffset, Math.toIntExact(len));
        return len;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public long getBytes(final long offset, @NonNull final ByteBuffer dst) {
        if (!dst.hasArray()) {
            return super.getBytes(offset, dst);
        }
        checkOffset(offset, length());
        final long len = Math.min(length() - offset, dst.remaining());
        final byte[] dstArr = dst.array();
        final int dstPos = dst.position();
        final int dstArrOffset = dst.arrayOffset();
        UnsafeUtils.getDirectBufferToArray(buffer, offset, dstArr, dstArrOffset + dstPos, Math.toIntExact(len));
        dst.position(dstPos + Math.toIntExact(len));
        return len;
    }

    /**
     * {@inheritDoc}
     */
    @NonNull
    @Override
    public Bytes getBytes(final long offset, final long len) {
        validateLen(len);
        if (len == 0) {
            return Bytes.EMPTY;
        }
        checkOffsetToRead(offset, length(), len);
        final byte[] res = new byte[Math.toIntExact(len)];
        UnsafeUtils.getDirectBufferToArray(buffer, offset, res, 0, Math.toIntExact(len));
        return Bytes.wrap(res);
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
        checkOffset(offset, length());

        int vi;
        long vl;
        final int limit = Math.min(buffer.limit(), offset + 10);

        fastpath:
        {
            if (offset == limit) break fastpath;

            if ((vi = UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++)) >= 0) {
                return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
            } else if (offset + 9 == limit) {
                // Fast path w/o any limit checks if we have 9 more array
                if ((vi ^= UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 7) < 0) {
                    vi ^= (~0 << 7);
                    return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
                }

                if ((vi ^= UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 14) >= 0) {
                    vi ^= ((~0 << 7) ^ (~0 << 14));
                    return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
                }

                if ((vi ^= UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 21) < 0) {
                    vi ^= ((~0 << 7) ^ (~0 << 14) ^ (~0 << 21));
                    return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
                }

                vl = vi;
                if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 28) >= 0L) {
                    vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28));
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 35) < 0L) {
                    vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35));
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 42) >= 0L) {
                    vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35) ^ (~0L << 42));
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 49) < 0L) {
                    vl ^= ((~0L << 7)
                            ^ (~0L << 14)
                            ^ (~0L << 21)
                            ^ (~0L << 28)
                            ^ (~0L << 35)
                            ^ (~0L << 42)
                            ^ (~0L << 49));
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 56) >= 0L) {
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

                if (UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) < 0)
                    throw new DataEncodingException("Malformed var int");
                if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset - 1) << 63) >= 0L) {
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
            // Slower path because this is an array/array, and we have less than 9 (or even 10) array ahead
            if (offset >= limit) break slowpath;

            // Since the above check is false, the offset was incremented in the fastpath above, and vi is actually
            // assigned there. However, javac is unable to see this and throw an error. So we re-initialize it.
            // This byte is in CPU L1 cache, so this should be fast. Also, this is a slowpath anyway.
            vi = UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset - 1);
            if ((vi ^= UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 7) < 0) {
                vi ^= (~0 << 7);
                return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
            }
            if (offset >= limit) break slowpath;

            if ((vi ^= UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 14) >= 0) {
                vi ^= ((~0 << 7) ^ (~0 << 14));
                return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
            }
            if (offset >= limit) break slowpath;

            if ((vi ^= UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 21) < 0) {
                vi ^= ((~0 << 7) ^ (~0 << 14) ^ (~0 << 21));
                return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
            }
            if (offset >= limit) break slowpath;

            vl = vi;
            if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 28) >= 0L) {
                vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28));
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 35) < 0L) {
                vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35));
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 42) >= 0L) {
                vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35) ^ (~0L << 42));
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 49) < 0L) {
                vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35) ^ (~0L << 42) ^ (~0L << 49));
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 56) >= 0L) {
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
            if (offset >= limit) break slowpath;

            if (UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) < 0)
                throw new DataEncodingException("Malformed var int");
            if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset - 1) << 63) >= 0L) {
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

        throw new BufferUnderflowException();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public long readBytes(@NonNull final byte[] dst, final int dstOffset, final int maxLength) {
        validateLen(maxLength);
        final long len = Math.min(maxLength, remaining());
        final int pos = buffer.position();
        validateCanRead(pos, len);
        if (len == 0) {
            return 0;
        }
        if ((dstOffset < 0) || (dst.length - dstOffset < len)) {
            throw new IndexOutOfBoundsException();
        }
        UnsafeUtils.getDirectBufferToArray(buffer, pos, dst, dstOffset, Math.toIntExact(len));
        buffer.position(Math.toIntExact(pos + len));
        return len;
    }

    @Override
    public long readBytes(@NonNull final ByteBuffer dst) {
        final long len = Math.min(remaining(), dst.remaining());
        final int pos = buffer.position();
        final int dstPos = dst.position();
        if (dst.hasArray()) {
            final byte[] dstArr = dst.array();
            final int dstArrOffset = dst.arrayOffset();
            UnsafeUtils.getDirectBufferToArray(buffer, pos, dstArr, dstArrOffset + dstPos, Math.toIntExact(len));
            buffer.position(Math.toIntExact(pos + len));
            dst.position(Math.toIntExact(dstPos + len));
            return len;
        } else if (dst.isDirect()) {
            UnsafeUtils.getDirectBufferToDirectBuffer(buffer, pos, dst, dstPos, Math.toIntExact(len));
            buffer.position(Math.toIntExact(pos + len));
            dst.position(Math.toIntExact(dstPos + len));
            return len;
        } else {
            return super.readBytes(dst);
        }
    }

    /**
     * {@inheritDoc}
     */
    @NonNull
    @Override
    public Bytes readBytes(final int len) {
        validateLen(len);
        if (len == 0) return Bytes.EMPTY;
        final int pos = buffer.position();
        validateCanRead(pos, len);
        final byte[] res = new byte[len];
        UnsafeUtils.getDirectBufferToArray(buffer, pos, res, 0, len);
        buffer.position(pos + len);
        return Bytes.wrap(res);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int readVarInt(final boolean zigZag) {
        return (int) readVar(zigZag);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public long readVarLong(final boolean zigZag) {
        return readVar(zigZag);
    }

    private long readVar(final boolean zigZag) {
        int offset = buffer.position();

        int vi;
        long vl;
        final int limit = Math.min(offset + buffer.remaining(), offset + 10);

        fastpath:
        {
            if (offset == limit) break fastpath;

            if ((vi = UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++)) >= 0) {
                buffer.position(offset);
                return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
            } else if (offset + 9 == limit) {
                // Fast path w/o any limit checks if we have 9 more array
                if ((vi ^= UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 7) < 0) {
                    vi ^= (~0 << 7);
                    buffer.position(offset);
                    return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
                }

                if ((vi ^= UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 14) >= 0) {
                    vi ^= ((~0 << 7) ^ (~0 << 14));
                    buffer.position(offset);
                    return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
                }

                if ((vi ^= UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 21) < 0) {
                    vi ^= ((~0 << 7) ^ (~0 << 14) ^ (~0 << 21));
                    buffer.position(offset);
                    return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
                }

                vl = vi;
                if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 28) >= 0L) {
                    vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28));
                    buffer.position(offset);
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 35) < 0L) {
                    vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35));
                    buffer.position(offset);
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 42) >= 0L) {
                    vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35) ^ (~0L << 42));
                    buffer.position(offset);
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 49) < 0L) {
                    vl ^= ((~0L << 7)
                            ^ (~0L << 14)
                            ^ (~0L << 21)
                            ^ (~0L << 28)
                            ^ (~0L << 35)
                            ^ (~0L << 42)
                            ^ (~0L << 49));
                    buffer.position(offset);
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 56) >= 0L) {
                    vl ^= ((~0L << 7)
                            ^ (~0L << 14)
                            ^ (~0L << 21)
                            ^ (~0L << 28)
                            ^ (~0L << 35)
                            ^ (~0L << 42)
                            ^ (~0L << 49)
                            ^ (~0L << 56));
                    buffer.position(offset);
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }

                if (UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) < 0)
                    throw new DataEncodingException("Malformed var int");
                if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset - 1) << 63) >= 0L) {
                    vl ^= ((~0L << 7)
                            ^ (~0L << 14)
                            ^ (~0L << 21)
                            ^ (~0L << 28)
                            ^ (~0L << 35)
                            ^ (~0L << 42)
                            ^ (~0L << 49)
                            ^ (~0L << 56)
                            ^ (~0L << 63));
                    buffer.position(offset);
                    return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
                }
            }
        }

        slowpath:
        {
            // Slower path because this is an array/array, and we have less than 9 (or even 10) array ahead
            if (offset >= limit) break slowpath;

            // Since the above check is false, the offset was incremented in the fastpath above, and vi is actually
            // assigned there. However, javac is unable to see this and throw an error. So we re-initialize it.
            // This byte is in CPU L1 cache, so this should be fast. Also, this is a slowpath anyway.
            vi = UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset - 1);
            if ((vi ^= UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 7) < 0) {
                vi ^= (~0 << 7);
                buffer.position(offset);
                return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
            }
            if (offset >= limit) break slowpath;

            if ((vi ^= UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 14) >= 0) {
                vi ^= ((~0 << 7) ^ (~0 << 14));
                buffer.position(offset);
                return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
            }
            if (offset >= limit) break slowpath;

            if ((vi ^= UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 21) < 0) {
                vi ^= ((~0 << 7) ^ (~0 << 14) ^ (~0 << 21));
                buffer.position(offset);
                return zigZag ? (vi >>> 1) ^ -(vi & 1) : vi;
            }
            if (offset >= limit) break slowpath;

            vl = vi;
            if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 28) >= 0L) {
                vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28));
                buffer.position(offset);
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 35) < 0L) {
                vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35));
                buffer.position(offset);
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 42) >= 0L) {
                vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35) ^ (~0L << 42));
                buffer.position(offset);
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 49) < 0L) {
                vl ^= ((~0L << 7) ^ (~0L << 14) ^ (~0L << 21) ^ (~0L << 28) ^ (~0L << 35) ^ (~0L << 42) ^ (~0L << 49));
                buffer.position(offset);
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) << 56) >= 0L) {
                vl ^= ((~0L << 7)
                        ^ (~0L << 14)
                        ^ (~0L << 21)
                        ^ (~0L << 28)
                        ^ (~0L << 35)
                        ^ (~0L << 42)
                        ^ (~0L << 49)
                        ^ (~0L << 56));
                buffer.position(offset);
                return zigZag ? (vl >>> 1) ^ -(vl & 1) : vl;
            }
            if (offset >= limit) break slowpath;

            buffer.position(offset + 1);
            if (UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset++) < 0)
                throw new DataEncodingException("Malformed var int");
            if ((vl ^= (long) UnsafeUtils.getDirectBufferByteNoChecks(buffer, offset - 1) << 63) >= 0L) {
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

        throw new BufferUnderflowException();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int writeBytes(@NonNull final byte[] src, final int offset, final int len) {
        Objects.requireNonNull(src);
        validateLen(len);
        checkOffsetToRead(offset, src.length, len);
        validateCanWrite(len);
        final int pos = buffer.position();
        UnsafeUtils.putByteArrayToDirectBuffer(buffer, pos, src, offset, len);
        buffer.position(pos + len);
        return len;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public int writeBytes(@NonNull final ByteBuffer src) {
        if (!src.hasArray()) {
            return super.writeBytes(src);
        }
        final int len = src.remaining();
        validateCanWrite(len);
        final int pos = buffer.position();
        final byte[] srcArr = src.array();
        final int srcPos = src.position();
        final int srcArrOffset = src.arrayOffset();
        UnsafeUtils.putByteArrayToDirectBuffer(buffer, pos, srcArr, srcArrOffset + srcPos, len);
        buffer.position(pos + len);
        src.position(srcPos + len);
        return len;
    }

    /**
     * Threshold for switching from byte-by-byte comparison to bulk operations.
     * Arrays smaller than or equal to this size use direct comparison to avoid allocation overhead.
     * Based on performance testing, 32 bytes provides the optimal balance between avoiding allocation
     * overhead for small arrays while enabling bulk optimization for larger arrays.
     */
    private static final int BULK_COMPARISON_THRESHOLD = 32;

    /**
     * Performs bulk comparison of data at the given offset with the provided byte array.
     * Uses UnsafeUtils for efficient memory operations. Callers use it only for data longer than
     * {@code BULK_COMPARISON_THRESHOLD} bytes.
     *
     * @param offset the offset in this buffer to start comparison
     * @param compareData the byte array to compare against
     * @param compareLength the length of data to compare
     * @return true if the data matches, false otherwise
     */
    private boolean bulkContains(final long offset, final byte[] compareData, final int compareLength) {
        final byte[] tempArray = new byte[compareLength];
        UnsafeUtils.getDirectBufferToArray(buffer, offset, tempArray, 0, compareLength);
        return Arrays.equals(tempArray, compareData);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Optimized implementation for DirectBufferedData that avoids byte-by-byte comparison
     * by using bulk memory operations when possible.
     */
    @Override
    public boolean contains(final long offset, @NonNull final byte[] bytes) {
        checkOffset(offset, length());

        /* Check if the number of bytes between offset and length is shorter
         * than the bytes we're matching */
        if (length() - offset < bytes.length) {
            // No way we could have a match -> return false.
            return false;
        }

        // For small data, use the default implementation to avoid overhead
        if (bytes.length <= BULK_COMPARISON_THRESHOLD) {
            return super.contains(offset, bytes);
        }

        return bulkContains(offset, bytes, bytes.length);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Optimized implementation for DirectBufferedData that avoids byte-by-byte comparison
     * when both data sources are DirectBufferedData instances.
     */
    @Override
    public boolean contains(final long offset, @NonNull final RandomAccessData data) {
        // If this data is empty, return true if only the incoming data is empty too.
        if (length() == 0) {
            return data.length() == 0;
        }

        checkOffset(offset, length());

        if (length() - offset < data.length()) {
            return false;
        }

        // Fast path: if the other data is also DirectBufferedData, we can use bulk comparison
        if (data instanceof DirectBufferedData otherDirectData) {
            final int dataLength = Math.toIntExact(data.length());

            // For small data, use the default implementation to avoid overhead
            if (dataLength <= BULK_COMPARISON_THRESHOLD) {
                return super.contains(offset, data);
            }

            // Extract other data into array and use bulk comparison
            final byte[] otherArray = new byte[dataLength];
            UnsafeUtils.getDirectBufferToArray(otherDirectData.buffer, 0, otherArray, 0, dataLength);

            return bulkContains(offset, otherArray, dataLength);
        }

        // Fall back to the default implementation for other RandomAccessData types
        return super.contains(offset, data);
    }
}
