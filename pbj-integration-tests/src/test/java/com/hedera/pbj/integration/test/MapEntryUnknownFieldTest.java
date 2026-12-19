// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.integration.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.pbj.test.proto.pbj.MessageWithMaps;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Fields inside a map entry other than its key (1) and value (2). They are checked against the entry, not against the
 * enclosing message's schema: an unknown field is skipped, or rejected in strict mode, and never kept on the enclosing
 * message, even when unknown fields are parsed; a key or value with the wrong wire type is rejected. The generated
 * {@code MapEntryUnknownFields} and {@code MapEntryWrongWireType} tests cover every map field of the test protos.
 */
final class MapEntryUnknownFieldTest {

    private static Bytes bytes(final int... values) {
        final byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) out[i] = (byte) values[i];
        return Bytes.wrap(out);
    }

    /** mapInt32ToString = 1, one entry {key 1, value "a"} followed by an unknown varint field 3 inside the entry. */
    private static final Bytes ENTRY_WITH_UNKNOWN_FIELD = bytes(0x0A, 0x07, 0x08, 0x01, 0x12, 0x01, 'a', 0x18, 0x05);

    /** The same entry, with its key written with wire type 5 (fixed32) instead of 0 (varint). */
    private static final Bytes KEY_WITH_WRONG_WIRE_TYPE = bytes(0x0A, 0x08, 0x0D, 0x01, 0, 0, 0, 0x12, 0x01, 'a');

    @Test
    void unknownFieldInsideAnEntryIsSkippedWhenLenient() throws ParseException {
        final MessageWithMaps parsed = MessageWithMaps.PROTOBUF.parse(ENTRY_WITH_UNKNOWN_FIELD);
        assertEquals(Map.of(1, "a"), parsed.mapInt32ToString());
    }

    @Test
    void unknownFieldInsideAnEntryIsNotKeptWhenAsked() throws ParseException {
        final MessageWithMaps parsed = MessageWithMaps.PROTOBUF.parse(
                ENTRY_WITH_UNKNOWN_FIELD.toReadableSequentialData(), false, true, Codec.DEFAULT_MAX_DEPTH);
        assertEquals(Map.of(1, "a"), parsed.mapInt32ToString());
        // a map has nowhere to keep entry fields, so, like protoc, the parser drops it
        assertTrue(parsed.getUnknownFields().isEmpty());
        assertEquals(bytes(0x0A, 0x05, 0x08, 0x01, 0x12, 0x01, 'a'), MessageWithMaps.PROTOBUF.toBytes(parsed));
    }

    @Test
    void unknownFieldInsideAnEntryIsRejectedWhenStrict() {
        assertThrows(ParseException.class, () -> MessageWithMaps.PROTOBUF.parseStrict(ENTRY_WITH_UNKNOWN_FIELD));
    }

    /** The same entry, with its value written with wire type 0 (varint) instead of 2 (length-delimited). */
    private static final Bytes VALUE_WITH_WRONG_WIRE_TYPE = bytes(0x0A, 0x04, 0x08, 0x01, 0x10, 0x01);

    @Test
    void valueWithTheWrongWireTypeIsRejected() {
        // MessageWithMaps has no field 2, so this is not caught by looking the field up in its schema
        assertThrows(ParseException.class, () -> MessageWithMaps.PROTOBUF.parse(VALUE_WITH_WRONG_WIRE_TYPE));
        assertThrows(ParseException.class, () -> MessageWithMaps.PROTOBUF.parseStrict(VALUE_WITH_WRONG_WIRE_TYPE));
    }

    @Test
    void keyWithTheWrongWireTypeIsRejected() {
        assertThrows(ParseException.class, () -> MessageWithMaps.PROTOBUF.parse(KEY_WITH_WRONG_WIRE_TYPE));
        assertThrows(ParseException.class, () -> MessageWithMaps.PROTOBUF.parseStrict(KEY_WITH_WRONG_WIRE_TYPE));
    }
}
