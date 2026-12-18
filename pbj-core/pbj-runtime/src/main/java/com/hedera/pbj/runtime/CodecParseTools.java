// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.runtime;

import com.hedera.pbj.runtime.io.ReadableSequentialData;
import java.io.IOException;

/**
 * Static helpers called by generated {@link Codec} parsers.
 */
public final class CodecParseTools {

    /** Instance should never be created */
    private CodecParseTools() {}

    /**
     * Handles a field inside a map entry that the generated key and value cases did not match. A map entry has only a
     * key (field 1) and a value (field 2), so the field is checked against the entry, never against the enclosing
     * message's schema:
     * <ul>
     *     <li>A key or value with the wrong wire type is rejected, whatever the mode.</li>
     *     <li>Any other field is unknown to the entry. Strict mode rejects it; otherwise it is skipped. It is never
     *     kept, not even when unknown fields are parsed, because a map has nowhere to keep it. protoc drops it too.</li>
     * </ul>
     *
     * @param tag the entry field's tag, already read
     * @param strictMode whether to reject unknown fields
     * @param input the input, positioned after the tag
     * @param maxSize the maximum allowed size of a length-delimited field to skip
     * @throws IOException if the tag is malformed, the key or value has the wrong wire type, or, in strict mode, the
     *     field is unknown
     * @throws ParseException if a skipped length-delimited field is larger than maxSize
     */
    public static void unknownMapField(
            final int tag, final boolean strictMode, final ReadableSequentialData input, final int maxSize)
            throws IOException, ParseException {
        final int field = tag >>> ProtoParserTools.TAG_FIELD_OFFSET;
        final int wireType = tag & ProtoConstants.TAG_WIRE_TYPE_MASK;
        if (field == 0) {
            throw new IOException("Bad protobuf encoding. We read a field value of " + field);
        }
        if (wireType > 5) {
            throw new IOException("Cannot understand wire_type of " + wireType);
        }
        if (field == 1 || field == 2) {
            // the generated key and value cases did not match, so the wire type is wrong
            throw new IOException("Bad map entry tag [" + tag + "], field [" + field + "] wireType [" + wireType + "]");
        }
        if (strictMode) {
            throw new UnknownFieldException(field);
        }
        ProtoParserTools.skipField(input, ProtoConstants.get(wireType), maxSize);
    }
}
