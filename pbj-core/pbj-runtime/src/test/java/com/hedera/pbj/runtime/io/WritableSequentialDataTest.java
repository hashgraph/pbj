// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.runtime.io;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.pbj.runtime.io.buffer.MemoryData;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.ByteArrayInputStream;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.BufferOverflowException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

final class WritableSequentialDataTest extends WritableTestBase {

    @NonNull
    @Override
    protected WritableSequentialData sequence() {
        return new StubbedWritableSequentialData(new byte[1024 * 1024 * 2]);
    }

    @NonNull
    @Override
    protected WritableSequentialData eofSequence() {
        return new StubbedWritableSequentialData(new byte[0]);
    }

    @NonNull
    @Override
    protected byte[] extractWrittenBytes(@NonNull WritableSequentialData seq) {
        final var stub = (StubbedWritableSequentialData) seq;
        return Arrays.copyOf(stub.bytes, (int) stub.position);
    }

    static List<WritableSequentialData> readOnlySequences() {
        final var heap = ByteBuffer.allocate(10).asReadOnlyBuffer();
        final var direct = ByteBuffer.allocateDirect(10).asReadOnlyBuffer();
        return List.of(
                BufferedData.wrap(heap),
                BufferedData.wrap(direct),
                MemoryData.wrap(MemorySegment.ofBuffer(heap)),
                MemoryData.wrap(MemorySegment.ofBuffer(direct)),
                new ReadOnlySequentialData());
    }

    @ParameterizedTest
    @MethodSource("readOnlySequences")
    @DisplayName("Writing to a read-only sequence throws and changes nothing")
    void readOnlySequenceThrows(final WritableSequentialData seq) {
        assertThat(seq.isReadOnly()).isTrue();

        final var stream = new ByteArrayInputStream(new byte[4]);
        assertThatThrownBy(() -> seq.writeBytes(stream, 4)).isInstanceOf(ReadOnlyBufferException.class);
        assertThat(stream.available()).isEqualTo(4);
        assertThatThrownBy(() -> seq.writeBytes(new byte[4])).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> seq.writeBytes(new byte[4], 1, 2)).isInstanceOf(RuntimeException.class);
        for (final var src : List.of(ByteBuffer.allocate(4), ByteBuffer.allocateDirect(4))) {
            src.position(1).mark().position(2).limit(3);
            assertThatThrownBy(() -> seq.writeBytes(src)).isInstanceOf(RuntimeException.class);
            assertThat(src.position()).isEqualTo(2);
            assertThat(src.limit()).isEqualTo(3);
            assertThat(src.reset().position()).isEqualTo(1);
        }
        for (final var src : List.of(BufferedData.allocate(4), MemoryData.allocate(4), Bytes.wrap("0123"))) {
            assertThatThrownBy(() -> seq.writeBytes(src)).isInstanceOf(RuntimeException.class);
            assertThatThrownBy(() -> seq.writeBytes(src, 1, 2)).isInstanceOf(RuntimeException.class);
        }
        assertThat(seq.position()).isZero();
        assertThat(seq.limit()).isEqualTo(10);
    }

    @ParameterizedTest
    @MethodSource("readOnlySequences")
    @DisplayName("Writing nothing to a read-only sequence throws too")
    void writeNothingToReadOnlySequenceThrows(final WritableSequentialData seq) {
        assertThatThrownBy(() -> seq.writeBytes(new byte[4], 1, 0)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> seq.writeBytes(ByteBuffer.allocate(0))).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> seq.writeBytes(Bytes.EMPTY)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> seq.writeBytes(Bytes.wrap("0123"), 1, 0)).isInstanceOf(RuntimeException.class);

        // A stream that is at its end, a length of 0, and no room
        final var empty = new ByteArrayInputStream(new byte[0]);
        assertThatThrownBy(() -> seq.writeBytes(empty, 4)).isInstanceOf(ReadOnlyBufferException.class);
        final var stream = new ByteArrayInputStream(new byte[4]);
        assertThatThrownBy(() -> seq.writeBytes(stream, 0)).isInstanceOf(ReadOnlyBufferException.class);
        seq.limit(0);
        assertThatThrownBy(() -> seq.writeBytes(stream, 4)).isInstanceOf(ReadOnlyBufferException.class);
        assertThat(stream.available()).isEqualTo(4);
        assertThat(seq.position()).isZero();
    }

    /** Like MemoryData, it moves the position before a write fails. */
    private static final class ReadOnlySequentialData extends StubbedWritableSequentialData {
        private ReadOnlySequentialData() {
            super(new byte[10]);
        }

        @Override
        public boolean isReadOnly() {
            return true;
        }

        @Override
        public void writeByte(final byte b) {
            skip(1);
            throw new ReadOnlyBufferException();
        }
    }

    private static class StubbedWritableSequentialData implements WritableSequentialData {
        private final byte[] bytes;
        private long position = 0;
        private long limit;

        private StubbedWritableSequentialData(@NonNull final byte[] bytes) {
            this.bytes = bytes;
            this.limit = this.bytes.length;
        }

        @Override
        public long capacity() {
            return bytes.length;
        }

        @Override
        public long position() {
            return position;
        }

        @Override
        public long limit() {
            return limit;
        }

        @Override
        public void limit(long limit) {
            this.limit = Math.min(Math.max(position, limit), capacity());
        }

        @Override
        public void skip(long count) {
            if (count > limit - position) {
                throw new BufferUnderflowException();
            }
            if (count <= 0) {
                return;
            }
            position += count;
        }

        @Override
        public void writeByte(byte b) throws UncheckedIOException {
            if (position >= limit) {
                throw new BufferOverflowException();
            }

            bytes[(int) position++] = b;
        }
    }
}
