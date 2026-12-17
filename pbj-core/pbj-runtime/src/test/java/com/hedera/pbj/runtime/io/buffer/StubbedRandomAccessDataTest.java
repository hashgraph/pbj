// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.runtime.io.buffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import com.hedera.pbj.runtime.io.ReadableSequentialData;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

public class StubbedRandomAccessDataTest extends RandomAccessTestBase {

    @NonNull
    @Override
    protected ReadableSequentialData emptySequence() {
        return new RandomAccessSequenceAdapter(new StubbedRandomAccessData(new byte[0]));
    }

    @NonNull
    @Override
    protected ReadableSequentialData fullyUsedSequence() {
        final var buf = new RandomAccessSequenceAdapter(
                new StubbedRandomAccessData(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10}));
        buf.skip(10);
        return buf;
    }

    @NonNull
    @Override
    protected ReadableSequentialData sequence(@NonNull final byte[] arr) {
        return new RandomAccessSequenceAdapter(new StubbedRandomAccessData(arr));
    }

    @NonNull
    @Override
    protected RandomAccessData randomAccessData(@NonNull byte[] bytes) {
        return new StubbedRandomAccessData(bytes);
    }

    @Test
    @DisplayName("putBytes() moves the position of the source ByteBuffer only if the copy works")
    void putBytesMovesTheSourceAfterTheCopy() {
        final var src = ByteBuffer.wrap(new byte[] {6, 7, 8, 9}).position(1).limit(3);

        // Bytes has no putByte()
        final var readOnly = Bytes.wrap(new byte[4]);
        assertThatThrownBy(() -> readOnly.putBytes(0, src)).isInstanceOf(UnsupportedOperationException.class);
        assertThat(src.position()).isEqualTo(1);

        // The room check must not overflow near Long.MAX_VALUE
        final var huge = mock(RandomAccessData.class, CALLS_REAL_METHODS);
        doReturn(Long.MAX_VALUE).when(huge).length();
        assertThatThrownBy(() -> huge.putBytes(Long.MAX_VALUE - 1, src)).isInstanceOf(BufferOverflowException.class);
        assertThat(src.position()).isEqualTo(1);

        final var bytes = new byte[4];
        assertThat(randomAccessData(bytes).putBytes(2, src)).isEqualTo(2);
        assertThat(bytes).containsExactly(0, 0, 7, 8);
        assertThat(src.position()).isEqualTo(3);
    }

    @Nested
    final class RandomAccessWriteTest extends RandomAccessWriteTestBase {
        @NonNull
        @Override
        protected RandomAccessData randomAccessData(@NonNull final byte[] bytes) {
            return new StubbedRandomAccessData(bytes);
        }

        @Override
        void testPutBytesOverflowsWithSlice() {
            // Not a test here, as the stub doesn't support slice()
        }
    }

    private record StubbedRandomAccessData(@NonNull byte[] bytes) implements RandomAccessData {

        @Override
        public long length() {
            return bytes.length;
        }

        @Override
        public byte getByte(long offset) {
            return bytes[Math.toIntExact(offset)];
        }

        @Override
        public int putByte(final long offset, final byte b) {
            bytes[Math.toIntExact(offset)] = b;
            return 1;
        }

        @Override
        public long writeTo(@NonNull OutputStream outStream, final long offset, final long length) {
            try {
                outStream.write(bytes, Math.toIntExact(offset), Math.toIntExact(length));
                return length;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public long writeTo(@NonNull MessageDigest digest, final long offset, final long length) {
            digest.update(bytes, Math.toIntExact(offset), Math.toIntExact(length));
            return length;
        }

        @Override
        public long writeTo(
                @NonNull final RandomAccessData dst, final long dstOffset, final long offset, final long length) {
            return dst.putBytes(dstOffset, bytes, Math.toIntExact(offset), Math.toIntExact(length));
        }
    }
}
