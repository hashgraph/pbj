// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.runtime.hashing;

import static java.nio.ByteOrder.BIG_ENDIAN;
import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.hedera.pbj.runtime.io.WritableTestBase;
import com.hedera.pbj.runtime.io.buffer.BufferedData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.pbj.runtime.io.buffer.MemoryData;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

public class WritableMessageDigestTest {

    private static MessageDigest buildDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void basicTest() {
        final MessageDigest testDigest = buildDigest();
        final WritableMessageDigest wmd = new WritableMessageDigest(testDigest);

        assertEquals(Long.MAX_VALUE, wmd.capacity());
        assertEquals(0, wmd.position());
        assertEquals(Long.MAX_VALUE, wmd.limit());
    }

    @ParameterizedTest
    @ValueSource(bytes = {(byte) -128, (byte) -63, (byte) 0, (byte) 1, (byte) 65, (byte) 127})
    void testWriteByte(byte b) {
        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(b);

        final WritableMessageDigest wmd = new WritableMessageDigest(buildDigest());
        wmd.writeByte(b);

        assertArrayEquals(ctrlDigest.digest(), wmd.digest());
    }

    @ParameterizedTest
    @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 1, 0x01020304, Integer.MAX_VALUE})
    void testWriteInt(int value) {
        assertDigestOf(intBytes(value, BIG_ENDIAN), wmd -> wmd.writeInt(value));
        assertDigestOf(intBytes(value, BIG_ENDIAN), wmd -> wmd.writeInt(value, BIG_ENDIAN));
        assertDigestOf(intBytes(value, LITTLE_ENDIAN), wmd -> wmd.writeInt(value, LITTLE_ENDIAN));
    }

    @ParameterizedTest
    @ValueSource(longs = {Long.MIN_VALUE, -1L, 0L, 1L, 0x0102030405060708L, Long.MAX_VALUE})
    void testWriteLong(long value) {
        assertDigestOf(longBytes(value, BIG_ENDIAN), wmd -> wmd.writeLong(value));
        assertDigestOf(longBytes(value, BIG_ENDIAN), wmd -> wmd.writeLong(value, BIG_ENDIAN));
        assertDigestOf(longBytes(value, LITTLE_ENDIAN), wmd -> wmd.writeLong(value, LITTLE_ENDIAN));
    }

    private static byte[] intBytes(final int value, final ByteOrder byteOrder) {
        return ByteBuffer.allocate(Integer.BYTES).order(byteOrder).putInt(value).array();
    }

    private static byte[] longBytes(final long value, final ByteOrder byteOrder) {
        return ByteBuffer.allocate(Long.BYTES).order(byteOrder).putLong(value).array();
    }

    private static void assertDigestOf(final byte[] expected, final Consumer<WritableMessageDigest> write) {
        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(expected);

        final WritableMessageDigest wmd = new WritableMessageDigest(buildDigest());
        write.accept(wmd);

        assertEquals(expected.length, wmd.position());
        assertArrayEquals(ctrlDigest.digest(), wmd.digest());
    }

    private static final byte[] FULL_RANGE_ARRAY = new byte[256];

    static {
        for (int i = -128; i < 128; i++) {
            FULL_RANGE_ARRAY[i + 128] = (byte) i;
        }
    }

    private static Stream<byte[]> provideByteArrays() {
        return Stream.of(
                new byte[] {},
                new byte[] {0},
                new byte[] {66, 77},
                new byte[] {(byte) -128, (byte) -63, (byte) 0, (byte) 1, (byte) 65, (byte) 127},
                FULL_RANGE_ARRAY);
    }

    @ParameterizedTest
    @MethodSource("provideByteArrays")
    void testWriteByteArray(byte[] array) {
        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array);

        final MessageDigest testDigest = buildDigest();
        final WritableMessageDigest wmd = new WritableMessageDigest(testDigest);
        wmd.writeBytes(array);

        assertArrayEquals(ctrlDigest.digest(), testDigest.digest());
    }

    @Test
    void writeBytesReturnsNumberOfBytesWritten() {
        WritableTestBase.forEveryWriteBytes(
                (expected, write) -> assertDigestOf(WritableTestBase.withLeadingByte((byte) 7, expected), wmd -> {
                    // The position has to differ from the number of bytes written
                    wmd.writeByte((byte) 7);
                    assertEquals(expected.length, write.applyAsLong(wmd));
                }));
    }

    private static Stream<Arguments> provideByteArrayWithOffsetAndLengthArguments() {
        return provideByteArrays()
                .map(ba -> Arguments.of(
                        ba, ba.length > 1 ? 1 : 0, ba.length > 2 ? ba.length / 2 : (ba.length > 0 ? 1 : 0)));
    }

    @ParameterizedTest
    @MethodSource("provideByteArrayWithOffsetAndLengthArguments")
    void testWriteByteArrayWithOffsetAndLength(byte[] array, int offset, int length) {
        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array, offset, length);

        final MessageDigest testDigest = buildDigest();
        final WritableMessageDigest wmd = new WritableMessageDigest(testDigest);
        wmd.writeBytes(array, offset, length);

        assertArrayEquals(ctrlDigest.digest(), testDigest.digest());
    }

    @ParameterizedTest
    @MethodSource("provideByteArrays")
    void testWriteByteBuffer(byte[] array) {
        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array);

        final ByteBuffer testBB = ByteBuffer.wrap(array);
        final MessageDigest testDigest = buildDigest();
        final WritableMessageDigest wmd = new WritableMessageDigest(testDigest);
        wmd.writeBytes(testBB);

        assertArrayEquals(ctrlDigest.digest(), testDigest.digest());
    }

    @ParameterizedTest
    @MethodSource("provideByteArrays")
    void testWriteDirectByteBuffer(byte[] array) {
        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array);

        final ByteBuffer testBB = ByteBuffer.allocateDirect(array.length);
        testBB.put(array);
        testBB.flip();
        final MessageDigest testDigest = buildDigest();
        final WritableMessageDigest wmd = new WritableMessageDigest(testDigest);
        wmd.writeBytes(testBB);

        assertArrayEquals(ctrlDigest.digest(), testDigest.digest());
    }

    @Test
    void testWriteByteBufferCountsNothingWhenHashingFails() {
        final ByteBuffer closed;
        try (Arena arena = Arena.ofConfined()) {
            closed = arena.allocate(4).asByteBuffer();
        }

        assertDigestOf(new byte[] {7}, wmd -> {
            wmd.writeByte((byte) 7);
            assertThrows(IllegalStateException.class, () -> wmd.writeBytes(closed));
        });
    }

    @ParameterizedTest
    @MethodSource("provideByteArrays")
    void testWriteBufferedData(byte[] array) {
        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array);

        final BufferedData bd = BufferedData.wrap(array);
        final MessageDigest testDigest = buildDigest();
        final WritableMessageDigest wmd = new WritableMessageDigest(testDigest);
        wmd.writeBytes(bd);

        assertArrayEquals(ctrlDigest.digest(), testDigest.digest());
    }

    @ParameterizedTest
    @MethodSource("provideByteArrays")
    void testWriteRandomAccessData(byte[] array) {
        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array);

        final Bytes bytes = Bytes.wrap(array);
        final MessageDigest testDigest = buildDigest();
        final WritableMessageDigest wmd = new WritableMessageDigest(testDigest);
        wmd.writeBytes(bytes);

        assertArrayEquals(ctrlDigest.digest(), testDigest.digest());
    }

    @ParameterizedTest
    @MethodSource("provideByteArrays")
    void testDigestInto(byte[] array) {
        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array);
        final byte[] expectedDigest = ctrlDigest.digest();

        final WritableMessageDigest wmd = new WritableMessageDigest(buildDigest());
        wmd.writeBytes(array);
        assertEquals(array.length, wmd.position());

        final byte[] output = new byte[expectedDigest.length + 4];
        Arrays.fill(output, (byte) 0x55);
        wmd.digestInto(output, 2);

        assertEquals(0, wmd.position());
        assertArrayEquals(expectedDigest, Arrays.copyOfRange(output, 2, 2 + expectedDigest.length));
        assertArrayEquals(new byte[] {(byte) 0x55, (byte) 0x55}, Arrays.copyOfRange(output, 0, 2));
        assertArrayEquals(
                new byte[] {(byte) 0x55, (byte) 0x55},
                Arrays.copyOfRange(output, 2 + expectedDigest.length, output.length));
    }

    @Test
    void testWriteBufferedData() {
        final byte[] array = new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};

        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array);
        final byte[] expectedDigest = ctrlDigest.digest();

        final WritableMessageDigest wmd = new WritableMessageDigest(buildDigest());
        final BufferedData data = BufferedData.wrap(array);
        wmd.writeBytes(data);
        // digest() resets the position, so check it first
        assertEquals(array.length, wmd.position());
        final byte[] digest = wmd.digest();

        assertArrayEquals(expectedDigest, digest);
    }

    @Test
    void testWriteBufferedDataWithPos() {
        final byte[] array = new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
        final int offset = 2;

        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array);
        final byte[] expectedDigest = ctrlDigest.digest();

        final WritableMessageDigest wmd = new WritableMessageDigest(buildDigest());
        final BufferedData data = BufferedData.wrap(array);
        data.position(offset); // ignored
        wmd.writeBytes(data);
        // digest() resets the position, so check it first
        assertEquals(array.length, wmd.position());
        final byte[] digest = wmd.digest();

        assertArrayEquals(expectedDigest, digest);
    }

    @Test
    void testWriteBufferedDataWithPosAndLimit() {
        final byte[] array = new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
        final int offset = 2;
        final int length = 5;

        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array, offset, length);
        final byte[] expectedDigest = ctrlDigest.digest();

        final WritableMessageDigest wmd = new WritableMessageDigest(buildDigest());
        final BufferedData data = BufferedData.wrap(array);
        wmd.writeBytes(data, offset, length);
        // digest() resets the position, so check it first
        assertEquals(length, wmd.position());
        final byte[] digest = wmd.digest();

        assertArrayEquals(expectedDigest, digest);
    }

    @Test
    void testWriteMemoryData() {
        final byte[] array = new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};

        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array);
        final byte[] expectedDigest = ctrlDigest.digest();

        final WritableMessageDigest wmd = new WritableMessageDigest(buildDigest());
        final MemoryData data = MemoryData.wrap(array);
        wmd.writeBytes(data);
        // digest() resets the position, so check it first
        assertEquals(array.length, wmd.position());
        final byte[] digest = wmd.digest();

        assertArrayEquals(expectedDigest, digest);
    }

    @Test
    void testWriteMemoryDataWithPos() {
        final byte[] array = new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
        final int offset = 2;

        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array);
        final byte[] expectedDigest = ctrlDigest.digest();

        final WritableMessageDigest wmd = new WritableMessageDigest(buildDigest());
        final MemoryData data = MemoryData.wrap(array);
        data.position(offset); // ignored
        wmd.writeBytes(data);
        // digest() resets the position, so check it first
        assertEquals(array.length, wmd.position());
        final byte[] digest = wmd.digest();

        assertArrayEquals(expectedDigest, digest);
    }

    @Test
    void testWriteMemoryDataWithPosAndLimit() {
        final byte[] array = new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
        final int offset = 2;
        final int length = 5;

        final MessageDigest ctrlDigest = buildDigest();
        ctrlDigest.update(array, offset, length);
        final byte[] expectedDigest = ctrlDigest.digest();

        final WritableMessageDigest wmd = new WritableMessageDigest(buildDigest());
        final MemoryData data = MemoryData.wrap(array);
        wmd.writeBytes(data, offset, length);
        // digest() resets the position, so check it first
        assertEquals(length, wmd.position());
        final byte[] digest = wmd.digest();

        assertArrayEquals(expectedDigest, digest);
    }
}
