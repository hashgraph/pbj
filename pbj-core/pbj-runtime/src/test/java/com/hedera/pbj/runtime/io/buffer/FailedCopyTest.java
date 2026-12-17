// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.runtime.io.buffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import com.hedera.pbj.runtime.hashing.WritableMessageDigest;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.SequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.stream.ReadableStreamingData;
import com.hedera.pbj.runtime.io.stream.WritableStreamingData;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.BufferOverflowException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.InvalidMarkException;
import java.nio.ReadOnlyBufferException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * A copy that fails a check must leave everything as it was. Each generated test makes one copy method fail, and compares
 * everything that the copy could have changed before and after the call: bytes, positions, limits and marks, on both
 * sides. The tests don't look at the type of the exception.
 */
final class FailedCopyTest {

    /** Every buffer in this test is a window of this many bytes in the middle of a larger piece of memory. */
    private static final int WINDOW = 10;
    /** The position of every object that has one. */
    private static final int POSITION = 2;
    /** The limit of every object that has one. */
    private static final int LIMIT = 8;
    /** The number of bytes that can be read or written from the position to the limit. */
    private static final int ROOM = LIMIT - POSITION;

    /** The next byte for {@link #data(int)}. */
    private static byte nextByte = 1;

    /**
     * An object that takes part in a copy.
     *
     * @param name the name to show in the test report
     * @param object the object itself
     * @param state describes everything about the object that a copy could change
     */
    private record Party<T>(String name, T object, Supplier<String> state) {}

    /** A call of a copy method on an object, with one more object as the argument. */
    private static <S, A> DynamicTest fails(
            final Supplier<? extends Party<? extends S>> target,
            final String call,
            final Supplier<? extends Party<? extends A>> argument,
            final BiConsumer<S, A> copy) {
        final Party<? extends S> on = target.get();
        final Party<? extends A> arg = argument.get();
        return dynamicTest(on.name + "." + call + " where x is " + arg.name, () -> {
            final String before = on.state.get() + " | " + arg.state.get();
            assertThatThrownBy(() -> copy.accept(on.object, arg.object)).isInstanceOf(RuntimeException.class);
            assertThat(on.state.get() + " | " + arg.state.get()).isEqualTo(before);
        });
    }

    // ================================================================================================================
    // Copy methods called on the source

    @TestFactory
    @DisplayName("readBytes")
    Stream<DynamicTest> readBytes() {
        final List<DynamicTest> tests = new ArrayList<>();
        for (final var src : readables()) {
            tests.add(fails(src, "readBytes(x)", nothing("null byte[]"), (s, x) -> s.readBytes((byte[]) null)));
            tests.add(fails(src, "readBytes(x, 0, 4)", nothing("null byte[]"), (s, x) -> s.readBytes(null, 0, 4)));
            tests.add(fails(src, "readBytes(x, 6, 4)", array(8), (s, x) -> s.readBytes(x, 6, 4)));
            tests.add(fails(src, "readBytes(x, -1, 4)", array(8), (s, x) -> s.readBytes(x, -1, 4)));
            tests.add(fails(src, "readBytes(x, 0, -1)", array(8), (s, x) -> s.readBytes(x, 0, -1)));
            tests.add(fails(src, "readBytes(x)", nothing("null ByteBuffer"), (s, x) -> s.readBytes((ByteBuffer) null)));
            tests.add(fails(
                    src, "readBytes(x)", nothing("null BufferedData"), (s, x) -> s.readBytes((BufferedData) null)));
            tests.add(fails(src, "readBytes(-1)", nothing("not used"), (s, x) -> s.readBytes(-1)));
            tests.add(
                    fails(src, "readBytes(" + (ROOM + 1) + ")", nothing("not used"), (s, x) -> s.readBytes(ROOM + 1)));
            // One destination that the source fills, and one that has more room than the source has bytes
            for (final int room : new int[] {ROOM - 2, ROOM + 2}) {
                for (final var dst : readOnlyByteBuffers(room)) {
                    tests.add(fails(src, "readBytes(x)", dst, (s, x) -> s.readBytes(x)));
                }
                for (final var dst : readOnlyBufferedData(room)) {
                    tests.add(fails(src, "readBytes(x)", dst, (s, x) -> s.readBytes(x)));
                }
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("getBytes")
    Stream<DynamicTest> getBytes() {
        final List<DynamicTest> tests = new ArrayList<>();
        for (final var src : randomSources()) {
            tests.add(fails(src, "getBytes(0, x)", nothing("null byte[]"), (s, x) -> s.getBytes(0, (byte[]) null)));
            tests.add(fails(src, "getBytes(0, x, 6, 4)", array(8), (s, x) -> s.getBytes(0, x, 6, 4)));
            tests.add(fails(src, "getBytes(0, x, -1, 4)", array(8), (s, x) -> s.getBytes(0, x, -1, 4)));
            tests.add(fails(src, "getBytes(0, x, 0, -1)", array(8), (s, x) -> s.getBytes(0, x, 0, -1)));
            // A writable heap MemoryData doesn't check this offset yet, see hashgraph/pbj#1069
            if (!src.get().name.equals("heap MemoryData")) {
                tests.add(fails(src, "getBytes(-1, x)", array(4), (s, x) -> s.getBytes(-1, x)));
            }
            tests.add(fails(
                    src, "getBytes(0, x)", nothing("null ByteBuffer"), (s, x) -> s.getBytes(0, (ByteBuffer) null)));
            tests.add(fails(
                    src, "getBytes(0, x)", nothing("null BufferedData"), (s, x) -> s.getBytes(0, (BufferedData) null)));
            tests.add(fails(src, "getBytes(0, -1)", nothing("not used"), (s, x) -> s.getBytes(0, -1)));
            tests.add(fails(src, "getBytes(0, 99)", nothing("not used"), (s, x) -> s.getBytes(0, 99)));
            tests.add(fails(src, "getBytes(-1, 2)", nothing("not used"), (s, x) -> s.getBytes(-1, 2)));
            for (final long offset : new long[] {-1, 99}) {
                final String call = "getBytes(" + offset + ", x)";
                tests.add(fails(src, call, byteBuffer(4, false), (s, x) -> s.getBytes(offset, x)));
                tests.add(fails(src, call, byteBuffer(4, true), (s, x) -> s.getBytes(offset, x)));
                tests.add(fails(src, call, bufferedData(false, false), (s, x) -> s.getBytes(offset, x)));
                tests.add(fails(src, call, bufferedData(true, false), (s, x) -> s.getBytes(offset, x)));
            }
            for (final var dst : readOnlyByteBuffers(4)) {
                tests.add(fails(src, "getBytes(0, x)", dst, (s, x) -> s.getBytes(0, x)));
            }
            for (final var dst : readOnlyBufferedData(4)) {
                tests.add(fails(src, "getBytes(0, x)", dst, (s, x) -> s.getBytes(0, x)));
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("writeTo")
    Stream<DynamicTest> writeTo() {
        final List<DynamicTest> tests = new ArrayList<>();
        for (final var src : randomSources()) {
            final long size = src.get().object.length();
            // BufferedData doesn't check a negative length at other offsets than 0 yet, see hashgraph/pbj#1069
            for (final long[] range : new long[][] {{-1, 2}, {0, -1}, {0, 99}, {99, 1}}) {
                final String call = "writeTo(x, " + range[0] + ", " + range[1] + ")";
                tests.add(fails(src, call, outputStream(), (s, x) -> s.writeTo(x, range[0], range[1])));
                tests.add(fails(src, call, digest(), (s, x) -> s.writeTo(x, range[0], range[1])));
            }
            tests.add(fails(src, "writeTo(x)", nothing("null OutputStream"), (s, x) -> {
                s.writeTo((OutputStream) null);
            }));
            tests.add(fails(src, "writeTo(x)", nothing("null MessageDigest"), (s, x) -> {
                s.writeTo((MessageDigest) null);
            }));
            tests.add(fails(src, "writeTo(x, 0, 2)", nothing("null OutputStream"), (s, x) -> {
                s.writeTo((OutputStream) null, 0, 2);
            }));
            tests.add(fails(src, "writeTo(x, 0, 2)", nothing("null MessageDigest"), (s, x) -> {
                s.writeTo((MessageDigest) null, 0, 2);
            }));
            tests.add(fails(src, "writeTo(x, 0)", nothing("null RandomAccessData"), (s, x) -> {
                s.writeTo((RandomAccessData) null, 0);
            }));
            for (final var dst : randomDestinations()) {
                final long room = dst.get().object.length();
                // The first offset that leaves too little room for the whole source
                final long tooFar = Math.max(room - size + 1, 0);
                tests.add(fails(src, "writeTo(x, -1)", dst, (s, x) -> s.writeTo(x, -1)));
                tests.add(fails(src, "writeTo(x, " + room + ")", dst, (s, x) -> s.writeTo(x, room)));
                tests.add(fails(src, "writeTo(x, " + tooFar + ")", dst, (s, x) -> s.writeTo(x, tooFar)));
                tests.add(fails(src, "writeTo(x, 0, 0, -1)", dst, (s, x) -> s.writeTo(x, 0, 0, -1)));
                tests.add(fails(src, "writeTo(x, -1, 0, 2)", dst, (s, x) -> s.writeTo(x, -1, 0, 2)));
                tests.add(fails(src, "writeTo(x, 0, -1, 2)", dst, (s, x) -> s.writeTo(x, 0, -1, 2)));
                tests.add(fails(src, "writeTo(x, 0, 0, 99)", dst, (s, x) -> s.writeTo(x, 0, 0, 99)));
                tests.add(fails(src, "writeTo(x, " + (room - 1) + ", 0, 2)", dst, (s, x) -> {
                    s.writeTo(x, room - 1, 0, 2);
                }));
            }
            for (final var dst : readOnlyRandomDestinations()) {
                tests.add(fails(src, "writeTo(x, 0, 0, 2)", dst, (s, x) -> s.writeTo(x, 0, 0, 2)));
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("writeTo of Bytes")
    Stream<DynamicTest> writeToOfBytes() {
        final List<DynamicTest> tests = new ArrayList<>();
        final Supplier<Party<Bytes>> src = FailedCopyTest::bytes;
        tests.add(fails(src, "writeTo(x, 4)", array(8), (s, x) -> s.writeTo(x, 4)));
        tests.add(fails(src, "writeTo(x, -1)", array(20), (s, x) -> s.writeTo(x, -1)));
        tests.add(fails(src, "writeTo(x, 4)", segment(false), (s, x) -> s.writeTo(x, 4)));
        tests.add(fails(src, "writeTo(x, 0)", segment(true), (s, x) -> s.writeTo(x, 0)));
        tests.add(fails(src, "writeTo(x, 0, 99)", digest(), (s, x) -> s.writeTo(x, 0, 99)));
        for (final boolean direct : new boolean[] {false, true}) {
            tests.add(fails(src, "writeTo(x)", byteBuffer(4, direct), (s, x) -> s.writeTo(x)));
            tests.add(fails(src, "writeTo(x, 0, 5)", byteBuffer(4, direct), (s, x) -> s.writeTo(x, 0, 5)));
        }
        for (final var dst : readOnlyByteBuffers(WINDOW)) {
            tests.add(fails(src, "writeTo(x)", dst, (s, x) -> s.writeTo(x)));
            tests.add(fails(src, "writeTo(x, 0, 5)", dst, (s, x) -> s.writeTo(x, 0, 5)));
        }
        for (final var dst : writables()) {
            tests.add(fails(src, "writeTo(x)", dst, (s, x) -> s.writeTo(x)));
            tests.add(fails(src, "writeTo(x, 0, " + (ROOM + 1) + ")", dst, (s, x) -> s.writeTo(x, 0, ROOM + 1)));
            tests.add(fails(src, "writeTo(x, -1, 2)", dst, (s, x) -> s.writeTo(x, -1L, 2L)));
            tests.add(fails(src, "writeTo(x, 0, 99)", dst, (s, x) -> s.writeTo(x, 0L, 99L)));
        }
        for (final var dst : readOnlyWritables()) {
            tests.add(fails(src, "writeTo(x, 0, 2)", dst, (s, x) -> s.writeTo(x, 0L, 2L)));
        }
        return tests.stream();
    }

    // ================================================================================================================
    // Copy methods called on the destination

    @TestFactory
    @DisplayName("writeBytes")
    Stream<DynamicTest> writeBytes() {
        final List<DynamicTest> tests = new ArrayList<>();
        for (final var dst : writables()) {
            final int tooMany = ROOM + 1;
            tests.add(fails(dst, "writeBytes(x)", array(tooMany), (d, x) -> d.writeBytes(x)));
            tests.add(fails(dst, "writeBytes(x, 0, 7)", array(tooMany), (d, x) -> d.writeBytes(x, 0, tooMany)));
            for (final boolean direct : new boolean[] {false, true}) {
                tests.add(fails(dst, "writeBytes(x)", byteBuffer(tooMany, direct), (d, x) -> d.writeBytes(x)));
            }
            for (final var src : readOnlyByteBuffers(tooMany)) {
                tests.add(fails(dst, "writeBytes(x)", src, (d, x) -> d.writeBytes(x)));
            }
            for (final var src : randomSources()) {
                tests.add(fails(dst, "writeBytes(x)", src, (d, x) -> d.writeBytes(x)));
                tests.add(fails(dst, "writeBytes(x, 0, 7)", src, (d, x) -> d.writeBytes(x, 0, tooMany)));
            }
        }
        // A digest takes any number of bytes, so it can fail only the checks below
        for (final var dst : with(writables(), FailedCopyTest::writableDigest)) {
            tests.add(fails(dst, "writeBytes(x)", nothing("null byte[]"), (d, x) -> d.writeBytes((byte[]) null)));
            tests.add(fails(dst, "writeBytes(x, 6, 4)", array(8), (d, x) -> d.writeBytes(x, 6, 4)));
            tests.add(fails(dst, "writeBytes(x, -1, 4)", array(8), (d, x) -> d.writeBytes(x, -1, 4)));
            tests.add(fails(dst, "writeBytes(x, 0, -1)", array(8), (d, x) -> d.writeBytes(x, 0, -1)));
            tests.add(
                    fails(dst, "writeBytes(x)", nothing("null ByteBuffer"), (d, x) -> d.writeBytes((ByteBuffer) null)));
            tests.add(fails(
                    dst,
                    "writeBytes(x)",
                    nothing("null RandomAccessData"),
                    (d, x) -> d.writeBytes((RandomAccessData) null)));
            tests.add(fails(
                    dst,
                    "writeBytes(x, 4)",
                    nothing("null InputStream"),
                    (d, x) -> d.writeBytes((InputStream) null, 4)));
            tests.add(fails(dst, "writeBytes(x, -1)", inputStream(4), (d, x) -> d.writeBytes(x, -1)));
            for (final var src : randomSources()) {
                final long size = src.get().object.length();
                tests.add(fails(dst, "writeBytes(x, -1, 2)", src, (d, x) -> d.writeBytes(x, -1, 2)));
                tests.add(fails(dst, "writeBytes(x, 0, -1)", src, (d, x) -> d.writeBytes(x, 0, -1)));
                tests.add(fails(dst, "writeBytes(x, " + (size - 1) + ", 2)", src, (d, x) -> {
                    d.writeBytes(x, size - 1, 2);
                }));
            }
        }
        for (final var dst : readOnlyWritables()) {
            tests.add(fails(dst, "writeBytes(x)", array(4), (d, x) -> d.writeBytes(x)));
            tests.add(fails(dst, "writeBytes(x, 1, 2)", array(4), (d, x) -> d.writeBytes(x, 1, 2)));
            tests.add(fails(dst, "writeBytes(x, 4)", inputStream(4), (d, x) -> d.writeBytes(x, 4)));
            tests.add(fails(dst, "writeBytes(x)", smallBytes(), (d, x) -> d.writeBytes(x)));
            for (final boolean direct : new boolean[] {false, true}) {
                tests.add(fails(dst, "writeBytes(x)", byteBuffer(4, direct), (d, x) -> d.writeBytes(x)));
            }
            for (final var src : randomSources()) {
                tests.add(fails(dst, "writeBytes(x, 1, 2)", src, (d, x) -> d.writeBytes(x, 1, 2)));
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("putBytes")
    Stream<DynamicTest> putBytes() {
        final List<DynamicTest> tests = new ArrayList<>();
        for (final var dst : randomDestinations()) {
            final long last = dst.get().object.length() - 1;
            tests.add(fails(dst, "putBytes(0, x)", nothing("null byte[]"), (d, x) -> d.putBytes(0, (byte[]) null)));
            tests.add(fails(
                    dst, "putBytes(0, x)", nothing("null ByteBuffer"), (d, x) -> d.putBytes(0, (ByteBuffer) null)));
            tests.add(fails(
                    dst,
                    "putBytes(0, x)",
                    nothing("null RandomAccessData"),
                    (d, x) -> d.putBytes(0, (RandomAccessData) null)));
            tests.add(fails(dst, "putBytes(0, x, 6, 4)", array(8), (d, x) -> d.putBytes(0, x, 6, 4)));
            tests.add(fails(dst, "putBytes(0, x, -1, 4)", array(8), (d, x) -> d.putBytes(0, x, -1, 4)));
            tests.add(fails(dst, "putBytes(0, x, 0, -1)", array(8), (d, x) -> d.putBytes(0, x, 0, -1)));
            for (final long offset : new long[] {-1, last}) {
                final String call = "putBytes(" + offset + ", x)";
                tests.add(fails(dst, call, array(2), (d, x) -> d.putBytes(offset, x)));
                tests.add(fails(dst, call, byteBuffer(2, false), (d, x) -> d.putBytes(offset, x)));
                tests.add(fails(dst, call, byteBuffer(2, true), (d, x) -> d.putBytes(offset, x)));
                for (final var src : randomSources()) {
                    tests.add(fails(dst, call, src, (d, x) -> d.putBytes(offset, x)));
                    tests.add(fails(dst, "putBytes(" + offset + ", x, 0, 2)", src, (d, x) -> {
                        d.putBytes(offset, x, 0, 2);
                    }));
                }
            }
            for (final var src : randomSources()) {
                tests.add(fails(dst, "putBytes(0, x, 0, -1)", src, (d, x) -> d.putBytes(0, x, 0, -1)));
            }
        }
        for (final var dst : readOnlyRandomDestinations()) {
            tests.add(fails(dst, "putBytes(0, x)", array(4), (d, x) -> d.putBytes(0, x)));
            tests.add(fails(dst, "putBytes(0, x)", byteBuffer(4, false), (d, x) -> d.putBytes(0, x)));
            tests.add(fails(dst, "putBytes(0, x)", byteBuffer(4, true), (d, x) -> d.putBytes(0, x)));
            for (final var src : randomSources()) {
                tests.add(fails(dst, "putBytes(0, x, 0, 2)", src, (d, x) -> d.putBytes(0, x, 0, 2)));
            }
        }
        return tests.stream();
    }

    // ================================================================================================================
    // Read-only destinations

    @Test
    @DisplayName("A read-only destination fails even if the stream turns out to be at its end")
    void readOnlyDestinationAtTheEndOfAStream() {
        final var readOnly = BufferedData.wrap(ByteBuffer.allocate(4).asReadOnlyBuffer());
        final var empty = new byte[0];

        final var in = new ReadableStreamingData(new ByteArrayInputStream(empty));
        assertThatThrownBy(() -> in.readBytes(ByteBuffer.allocate(4).asReadOnlyBuffer()))
                .isInstanceOf(ReadOnlyBufferException.class);
        assertThatThrownBy(() -> in.readBytes(readOnly)).isInstanceOf(ReadOnlyBufferException.class);
        assertThatThrownBy(() -> readOnly.writeBytes(new ByteArrayInputStream(empty), 4))
                .isInstanceOf(ReadOnlyBufferException.class);
    }

    @Test
    @DisplayName("A copy of nothing into a read-only destination works")
    void nothingToCopyIntoReadOnlyDestination() {
        final var readOnly = BufferedData.wrap(ByteBuffer.allocate(4).asReadOnlyBuffer());

        // No bytes left in the source
        final var empty = new ReadableStreamingData(new byte[0]);
        assertThat(empty.readBytes(ByteBuffer.allocate(4).asReadOnlyBuffer())).isZero();
        assertThat(empty.readBytes(readOnly)).isZero();

        // No room in the destination
        final var full = BufferedData.wrap(ByteBuffer.allocate(0).asReadOnlyBuffer());
        final var in = new ReadableStreamingData(new byte[4]);
        assertThat(in.readBytes(ByteBuffer.allocate(0).asReadOnlyBuffer())).isZero();
        assertThat(in.readBytes(full)).isZero();
        assertThat(minimalReadable().object.readBytes(full)).isZero();
        assertThat(readOnly.writeBytes(new ByteArrayInputStream(new byte[4]), 0))
                .isZero();
    }

    @Test
    @DisplayName("isReadOnly")
    void isReadOnly() {
        for (final var dst : with(writables(), FailedCopyTest::writableDigest)) {
            assertThat(dst.get().object.isReadOnly()).as(dst.get().name).isFalse();
        }
        for (final var dst : readOnlyWritables()) {
            assertThat(dst.get().object.isReadOnly()).as(dst.get().name).isTrue();
        }
    }

    // ================================================================================================================
    // The interfaces' own copy methods

    @Test
    @DisplayName("A source may have fewer bytes than the call asks for")
    void askingForMoreThanTheSourceHas() {
        assertThat(minimalReadable().object.readBytes(new byte[ROOM], 0, ROOM + 2))
                .isEqualTo(ROOM);
        assertThat(minimalRandomAccess(false).object.getBytes(0, new byte[LIMIT], 0, LIMIT + 2))
                .isEqualTo(LIMIT);
    }

    @Test
    @DisplayName("A stream that doesn't know its end checks the whole range")
    void unknownEndChecksTheWholeRange() {
        final var in = new MinimalSequence(data(WINDOW)) {
            @Override
            public long limit() {
                return Long.MAX_VALUE;
            }
        };
        assertThatThrownBy(() -> in.readBytes(new byte[4], 0, 5)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThat(in.position()).isEqualTo(POSITION);
    }

    @Test
    @DisplayName("A copy that works moves the position of the source ByteBuffer")
    void successfulCopyMovesTheSourceByteBuffer() {
        final ByteBuffer src =
                ByteBuffer.wrap(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}).position(1);
        final var dst = new byte[WINDOW];

        assertThat(new MinimalWritableRandomAccessData(dst).putBytes(2, src)).isEqualTo(LIMIT - 1);
        assertThat(src.position()).isEqualTo(LIMIT);
        assertThat(dst).containsExactly(0, 0, 2, 3, 4, 5, 6, 7, 8, 0);

        src.position(LIMIT - ROOM);
        final MinimalSequence out = new MinimalSequence(new byte[WINDOW]);
        out.writeBytes(src);
        assertThat(src.position()).isEqualTo(LIMIT);
        assertThat(out.position()).isEqualTo(POSITION + ROOM);
        assertThat(out.bytes).containsExactly(0, 0, 3, 4, 5, 6, 7, 8, 0, 0);
    }

    @Test
    @DisplayName("The source ByteBuffer keeps its position when a write fails in the middle of the copy")
    void failedWriteKeepsTheSourceByteBuffer() {
        final var out = new WritableStreamingData(new OutputStream() {
            private int written;

            @Override
            public void write(final int b) throws IOException {
                if (written == 2) {
                    throw new IOException("No more bytes");
                }
                written++;
            }
        });
        final Party<ByteBuffer> src = byteBuffer(4, true).get();
        final String before = src.state.get();

        assertThatThrownBy(() -> out.writeBytes(src.object)).isInstanceOf(UncheckedIOException.class);
        assertThat(out.position()).isEqualTo(2);
        assertThat(src.state.get()).isEqualTo(before);
    }

    @Test
    @DisplayName("The room is checked at an offset near Long.MAX_VALUE")
    void roomAtAHugeOffset() {
        final List<Long> written = new ArrayList<>();
        final var dst = new MinimalRandomAccessData(new byte[0]) {
            @Override
            public long length() {
                return Long.MAX_VALUE;
            }

            @Override
            public int putByte(final long offset, final byte b) {
                written.add(offset);
                return 1;
            }
        };
        final Party<ByteBuffer> src = byteBuffer(2, false).get();
        final String before = src.state.get();

        assertThatThrownBy(() -> dst.putBytes(Long.MAX_VALUE - 1, src.object))
                .isInstanceOf(BufferOverflowException.class);
        assertThat(written).isEmpty();
        assertThat(src.state.get()).isEqualTo(before);
    }

    // ================================================================================================================
    // The objects that take part in the copies. Every call of a supplier creates a new one.

    /** Objects to read from: {@link #ROOM} bytes left. */
    private static List<Supplier<Party<? extends ReadableSequentialData>>> readables() {
        return List.of(
                bufferedData(false, false)::get,
                bufferedData(true, false)::get,
                bufferedData(false, true)::get,
                bufferedData(true, true)::get,
                memoryData(false, false)::get,
                memoryData(true, false)::get,
                memoryData(false, true)::get,
                memoryData(true, true)::get,
                FailedCopyTest::viewOfBytes,
                FailedCopyTest::readableStream,
                FailedCopyTest::minimalReadable);
    }

    /** Objects to write into: {@link #ROOM} bytes left. */
    private static List<Supplier<Party<? extends WritableSequentialData>>> writables() {
        return List.of(
                bufferedData(false, false)::get,
                bufferedData(true, false)::get,
                memoryData(false, false)::get,
                memoryData(true, false)::get,
                FailedCopyTest::writableStream,
                FailedCopyTest::minimalWritable);
    }

    private static List<Supplier<Party<? extends WritableSequentialData>>> readOnlyWritables() {
        return List.of(
                bufferedData(false, true)::get,
                bufferedData(true, true)::get,
                memoryData(false, true)::get,
                memoryData(true, true)::get,
                FailedCopyTest::minimalReadOnly);
    }

    /** Objects to get bytes from: at least {@link #LIMIT} bytes. */
    private static List<Supplier<Party<? extends RandomAccessData>>> randomSources() {
        return List.of(
                FailedCopyTest::bytes,
                bufferedData(false, false)::get,
                bufferedData(true, false)::get,
                bufferedData(false, true)::get,
                bufferedData(true, true)::get,
                memoryData(false, false)::get,
                memoryData(true, false)::get,
                memoryData(false, true)::get,
                memoryData(true, true)::get,
                () -> minimalRandomAccess(false));
    }

    /** Objects to put bytes into: at least {@link #LIMIT} bytes. */
    private static List<Supplier<Party<? extends RandomAccessData>>> randomDestinations() {
        return List.of(
                bufferedData(false, false)::get,
                bufferedData(true, false)::get,
                memoryData(false, false)::get,
                memoryData(true, false)::get,
                () -> minimalRandomAccess(true));
    }

    private static List<Supplier<Party<? extends RandomAccessData>>> readOnlyRandomDestinations() {
        return List.of(
                FailedCopyTest::bytes,
                bufferedData(false, true)::get,
                bufferedData(true, true)::get,
                memoryData(false, true)::get,
                memoryData(true, true)::get,
                () -> minimalRandomAccess(false));
    }

    private static List<Supplier<Party<ByteBuffer>>> readOnlyByteBuffers(final int remaining) {
        return List.of(readOnlyByteBuffer(remaining, false), readOnlyByteBuffer(remaining, true));
    }

    private static List<Supplier<Party<BufferedData>>> readOnlyBufferedData(final int remaining) {
        return List.of(readOnlyBufferedData(remaining, false), readOnlyBufferedData(remaining, true));
    }

    private static <T> List<T> with(final List<T> list, final T last) {
        final List<T> all = new ArrayList<>(list);
        all.add(last);
        return all;
    }

    private static Supplier<Party<BufferedData>> bufferedData(final boolean direct, final boolean readOnly) {
        return () -> {
            final ByteBuffer memory = memory(WINDOW, direct);
            final ByteBuffer window = memory.slice(1, WINDOW);
            final BufferedData data = BufferedData.wrap(readOnly ? window.asReadOnlyBuffer() : window);
            data.limit(LIMIT);
            data.position(POSITION);
            return new Party<>(name("BufferedData", direct, readOnly), data, () -> bytesOf(memory) + cursorOf(data));
        };
    }

    private static Supplier<Party<BufferedData>> readOnlyBufferedData(final int remaining, final boolean direct) {
        return () -> {
            final ByteBuffer memory = memory(remaining + 3, direct);
            final BufferedData data =
                    BufferedData.wrap(memory.slice(1, remaining + 3).asReadOnlyBuffer());
            data.limit(POSITION + remaining);
            data.position(POSITION);
            return new Party<>(
                    name("BufferedData", direct, true) + " with " + remaining + " bytes left",
                    data,
                    () -> bytesOf(memory) + cursorOf(data));
        };
    }

    private static Supplier<Party<MemoryData>> memoryData(final boolean direct, final boolean readOnly) {
        return () -> {
            final ByteBuffer memory = memory(WINDOW, direct);
            final MemorySegment window = MemorySegment.ofBuffer(memory).asSlice(1, WINDOW);
            final MemoryData data = MemoryData.wrap(readOnly ? window.asReadOnly() : window);
            data.limit(LIMIT);
            data.position(POSITION);
            return new Party<>(name("MemoryData", direct, readOnly), data, () -> bytesOf(memory) + cursorOf(data));
        };
    }

    private static Party<Bytes> bytes() {
        final byte[] array = data(WINDOW + 2);
        return new Party<>("Bytes", Bytes.wrap(array, 1, WINDOW), () -> Arrays.toString(array));
    }

    /** The other sources have more bytes than a destination has room for. This one fits. */
    private static Supplier<Party<Bytes>> smallBytes() {
        return () -> {
            final byte[] array = data(4);
            return new Party<>("small Bytes", Bytes.wrap(array), () -> Arrays.toString(array));
        };
    }

    private static Party<ReadableSequentialData> viewOfBytes() {
        final byte[] array = data(WINDOW + 2);
        final ReadableSequentialData view = Bytes.wrap(array, 1, WINDOW).toReadableSequentialData();
        view.skip(POSITION);
        view.limit(LIMIT);
        return new Party<>("view of Bytes", view, () -> Arrays.toString(array) + cursorOf(view));
    }

    private static Party<ReadableStreamingData> readableStream() {
        final InputStream stream = new ByteArrayInputStream(data(WINDOW));
        final ReadableStreamingData in = new ReadableStreamingData(stream);
        in.skip(POSITION);
        in.limit(LIMIT);
        return new Party<>("ReadableStreamingData", in, () -> leftIn(stream) + cursorOf(in));
    }

    private static Party<WritableStreamingData> writableStream() {
        final ByteArrayOutputStream stream = new UncheckedOutputStream();
        final WritableStreamingData out = new WritableStreamingData(stream);
        out.skip(POSITION);
        out.limit(LIMIT);
        return new Party<>("WritableStreamingData", out, () -> Arrays.toString(stream.toByteArray()) + cursorOf(out));
    }

    private static Party<WritableMessageDigest> writableDigest() {
        final Party<MessageDigest> digest = digest().get();
        final WritableMessageDigest out = new WritableMessageDigest(digest.object);
        return new Party<>("WritableMessageDigest", out, () -> digest.state.get() + " position " + out.position());
    }

    private static Party<MinimalSequence> minimalReadable() {
        return minimalSequence("minimal ReadableSequentialData", new MinimalSequence(data(WINDOW)));
    }

    private static Party<MinimalSequence> minimalWritable() {
        return minimalSequence("minimal WritableSequentialData", new MinimalSequence(data(WINDOW)));
    }

    private static Party<MinimalSequence> minimalReadOnly() {
        return minimalSequence("read-only minimal WritableSequentialData", new MinimalReadOnlySequence(data(WINDOW)));
    }

    private static Party<MinimalSequence> minimalSequence(final String name, final MinimalSequence sequence) {
        return new Party<>(name, sequence, () -> Arrays.toString(sequence.bytes) + cursorOf(sequence));
    }

    private static Party<RandomAccessData> minimalRandomAccess(final boolean writable) {
        final byte[] array = data(LIMIT);
        return new Party<>(
                "minimal RandomAccessData",
                writable ? new MinimalWritableRandomAccessData(array) : new MinimalRandomAccessData(array),
                () -> Arrays.toString(array));
    }

    /** Stands for an argument that is null, or that the call doesn't have. */
    private static Supplier<Party<Object>> nothing(final String name) {
        return () -> new Party<>(name, null, () -> "");
    }

    private static Supplier<Party<byte[]>> array(final int length) {
        return () -> {
            final byte[] array = data(length);
            return new Party<>("byte[" + length + "]", array, () -> Arrays.toString(array));
        };
    }

    private static Supplier<Party<ByteBuffer>> byteBuffer(final int remaining, final boolean direct) {
        return () -> byteBuffer(remaining, direct, false);
    }

    private static Supplier<Party<ByteBuffer>> readOnlyByteBuffer(final int remaining, final boolean direct) {
        return () -> byteBuffer(remaining, direct, true);
    }

    private static Party<ByteBuffer> byteBuffer(final int remaining, final boolean direct, final boolean readOnly) {
        final ByteBuffer memory = memory(remaining + 3, direct);
        final ByteBuffer window = memory.slice(1, remaining + 3);
        final ByteBuffer buffer = readOnly ? window.asReadOnlyBuffer() : window;
        buffer.position(1).mark().position(POSITION).limit(POSITION + remaining);
        return new Party<>(
                name("ByteBuffer", direct, readOnly) + " with " + remaining + " bytes left",
                buffer,
                () -> bytesOf(memory) + " position " + buffer.position() + " limit " + buffer.limit() + " mark "
                        + markOf(buffer));
    }

    private static Supplier<Party<MemorySegment>> segment(final boolean readOnly) {
        return () -> {
            final MemorySegment segment = Arena.ofAuto().allocate(WINDOW);
            return new Party<>(
                    name("MemorySegment", true, readOnly),
                    readOnly ? segment.asReadOnly() : segment,
                    () -> Arrays.toString(segment.toArray(ValueLayout.JAVA_BYTE)));
        };
    }

    private static Supplier<Party<InputStream>> inputStream(final int length) {
        return () -> {
            final InputStream stream = new ByteArrayInputStream(data(length));
            return new Party<>("InputStream", stream, () -> leftIn(stream));
        };
    }

    private static Supplier<Party<OutputStream>> outputStream() {
        return () -> {
            final ByteArrayOutputStream stream = new UncheckedOutputStream();
            return new Party<>("OutputStream", stream, () -> Arrays.toString(stream.toByteArray()));
        };
    }

    private static Supplier<Party<MessageDigest>> digest() {
        return () -> {
            try {
                final MessageDigest digest = MessageDigest.getInstance("SHA-256");
                digest.update(data(3));
                return new Party<>("MessageDigest", digest, () -> hashOf(digest));
            } catch (final NoSuchAlgorithmException e) {
                throw new AssertionError(e);
            }
        };
    }

    // ================================================================================================================
    // Helpers

    private static String name(final String type, final boolean direct, final boolean readOnly) {
        return (readOnly ? "read-only " : "") + (direct ? "off-heap " : "heap ") + type;
    }

    /** Memory for a window of the given size, with one more byte on each side. */
    private static ByteBuffer memory(final int window, final boolean direct) {
        final byte[] data = data(window + 2);
        return direct ? ByteBuffer.allocateDirect(data.length).put(data).clear() : ByteBuffer.wrap(data);
    }

    /** Continues where the last call stopped, so that two objects of one copy never hold the same bytes. */
    private static byte[] data(final int length) {
        final byte[] data = new byte[length];
        for (int i = 0; i < length; i++) {
            data[i] = nextByte++;
        }
        return data;
    }

    private static String bytesOf(final ByteBuffer memory) {
        final byte[] bytes = new byte[memory.capacity()];
        memory.get(0, bytes);
        return Arrays.toString(bytes);
    }

    private static String cursorOf(final SequentialData data) {
        return " position " + data.position() + " limit " + data.limit() + " remaining " + data.remaining();
    }

    private static int markOf(final ByteBuffer buffer) {
        try {
            return buffer.duplicate().reset().position();
        } catch (final InvalidMarkException e) {
            return -1;
        }
    }

    private static String leftIn(final InputStream stream) {
        // Good enough for a ByteArrayInputStream, which knows how many bytes it has left
        return ((ByteArrayInputStream) stream).available() + " bytes left";
    }

    private static String hashOf(final MessageDigest digest) {
        try {
            return HexFormat.of().formatHex(((MessageDigest) digest.clone()).digest());
        } catch (final CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }

    /** Writes byte by byte, so it finds a bad range only after it has written the bytes before it. */
    private static final class UncheckedOutputStream extends ByteArrayOutputStream {
        @Override
        public void write(@NonNull final byte[] bytes, final int offset, final int length) {
            for (int i = offset; i < offset + length; i++) {
                write(bytes[i]);
            }
        }
    }

    /** Implements only what the two sequential interfaces require, so it uses their default copy methods. */
    private static class MinimalSequence implements ReadableSequentialData, WritableSequentialData {
        private final byte[] bytes;
        private int position = POSITION;
        private long limit = LIMIT;

        private MinimalSequence(@NonNull final byte[] bytes) {
            this.bytes = bytes;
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
        public void limit(final long limit) {
            this.limit = limit;
        }

        @Override
        public void skip(final long count) {
            position += Math.toIntExact(count);
        }

        @Override
        public byte readByte() {
            if (position >= limit) {
                throw new BufferUnderflowException();
            }
            return bytes[position++];
        }

        @Override
        public void writeByte(final byte b) {
            if (position >= limit) {
                throw new BufferOverflowException();
            }
            bytes[position++] = b;
        }
    }

    /** The same, but every write fails. */
    private static final class MinimalReadOnlySequence extends MinimalSequence {
        private MinimalReadOnlySequence(@NonNull final byte[] bytes) {
            super(bytes);
        }

        @Override
        public boolean isReadOnly() {
            return true;
        }

        @Override
        public void writeByte(final byte b) {
            // Like MemoryData, it moves the position before it fails
            skip(1);
            throw new ReadOnlyBufferException();
        }
    }

    /** Implements only what {@link RandomAccessData} requires, so it uses the default copy methods. */
    private static class MinimalRandomAccessData implements RandomAccessData {
        protected final byte[] bytes;

        private MinimalRandomAccessData(@NonNull final byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public long length() {
            return bytes.length;
        }

        @Override
        public byte getByte(final long offset) {
            return bytes[Math.toIntExact(offset)];
        }

        @Override
        public long writeTo(@NonNull final OutputStream outStream, final long offset, final long length) {
            if (length < 0) {
                throw new IllegalArgumentException("Negative length: " + length);
            }
            checkOffsetToRead(offset, length(), length);
            ((ByteArrayOutputStream) outStream).write(bytes, Math.toIntExact(offset), Math.toIntExact(length));
            return length;
        }
    }

    /** The same, with the one method that the default "put" methods need. */
    private static final class MinimalWritableRandomAccessData extends MinimalRandomAccessData {
        private MinimalWritableRandomAccessData(@NonNull final byte[] bytes) {
            super(bytes);
        }

        @Override
        public int putByte(final long offset, final byte b) {
            bytes[Math.toIntExact(offset)] = b;
            return 1;
        }
    }
}
