// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.pbj.grpc.common.GrpcFramer;
import com.hedera.pbj.grpc.common.server.UnsupportedContentTypeException;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class GrpcWebCodecTest {
    private static final Bytes HELLO = Bytes.wrap("hello".getBytes(StandardCharsets.UTF_8));

    @ParameterizedTest
    @ValueSource(
            strings = {
                "application/grpc-web",
                "application/grpc-web+proto",
                "application/grpc-web+json",
                "application/grpc-web-text",
                "application/grpc-web-text+proto",
                "application/grpc-web-text+json",
                "application/grpc-web+proto; charset=utf-8"
            })
    void recognizesGrpcWebContentTypes(final String type) {
        assertThat(GrpcWebCodec.isGrpcWeb(type)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"", "application/grpc", "application/grpc+proto", "application/json", "application/grpc-web+x"})
    void rejectsOtherContentTypes(final String type) {
        assertThat(GrpcWebCodec.isGrpcWeb(type)).isFalse();
    }

    @Test
    void nullIsNotGrpcWeb() {
        assertThat(GrpcWebCodec.isGrpcWeb(null)).isFalse();
        assertThat(GrpcWebCodec.isText(null)).isFalse();
    }

    @Test
    void textModeIsDetected() {
        assertThat(GrpcWebCodec.isText("application/grpc-web-text")).isTrue();
        assertThat(GrpcWebCodec.isText("application/grpc-web-text+proto")).isTrue();
        assertThat(GrpcWebCodec.isText("application/grpc-web+proto")).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
        "application/grpc-web, application/grpc-web+proto",
        "application/grpc-web+proto, application/grpc-web+proto",
        "application/grpc-web+json, application/grpc-web+json",
        "application/grpc-web-text, application/grpc-web-text+proto",
        "application/grpc-web-text+proto, application/grpc-web-text+proto",
        "application/grpc-web-text+json, application/grpc-web-text+json",
    })
    void responseContentTypeIsCanonical(final String request, final String expected) {
        assertThat(GrpcWebCodec.responseContentType(request)).isEqualTo(expected);
    }

    @Test
    void responseContentTypeRejectsUnsupportedTypes() {
        assertThatThrownBy(() -> GrpcWebCodec.responseContentType("application/grpc"))
                .isInstanceOf(UnsupportedContentTypeException.class);
        assertThatThrownBy(() -> GrpcWebCodec.responseContentType(null))
                .isInstanceOf(UnsupportedContentTypeException.class);
    }

    @Test
    void trailerFrameForOkStatus() {
        final byte[] payload = "grpc-status: 0\r\n".getBytes(StandardCharsets.US_ASCII);
        final byte[] frame = GrpcWebCodec.trailerFrame(GrpcStatus.OK, null);
        assertThat(frame[0] & 0xFF).isEqualTo(0x80);
        assertThat(frame[0] & 0xFF).isEqualTo(GrpcFramer.TRAILERS_FLAG);
        assertThat(((frame[1] & 0xFF) << 24) | ((frame[2] & 0xFF) << 16) | ((frame[3] & 0xFF) << 8) | (frame[4] & 0xFF))
                .isEqualTo(payload.length);
        assertThat(new String(frame, 5, frame.length - 5, StandardCharsets.US_ASCII))
                .isEqualTo("grpc-status: 0\r\n");
    }

    @Test
    void trailerFramePercentEncodesTheMessage() {
        final byte[] frame = GrpcWebCodec.trailerFrame(GrpcStatus.INTERNAL, "stream broke");
        assertThat(new String(frame, 5, frame.length - 5, StandardCharsets.US_ASCII))
                .isEqualTo("grpc-status: 13\r\ngrpc-message: stream%20broke\r\n");
    }

    @Test
    void percentEncodingCoversNonAsciiAndPercent() {
        assertThat(GrpcWebCodec.percentEncode("100%")).isEqualTo("100%25");
        assertThat(GrpcWebCodec.percentEncode("é")).isEqualTo("%C3%A9");
        assertThat(GrpcWebCodec.percentEncode("plain-text_1.~")).isEqualTo("plain-text_1.~");
    }

    @Test
    void encodeChunkIsIdentityInBinaryMode() {
        final byte[] framed = {1, 2, 3};
        assertThat(GrpcWebCodec.encodeChunk(false, framed)).isSameAs(framed);
    }

    @Test
    void encodeChunkBase64EncodesInTextMode() {
        final byte[] framed = GrpcFramer.frameMessage(HELLO, GrpcCompression.IDENTITY);
        assertThat(GrpcWebCodec.encodeChunk(true, framed))
                .isEqualTo(Base64.getEncoder().encode(framed));
    }

    @Test
    void binaryDecoderDeliversMessagesAcrossArbitrarySplits() {
        final List<Bytes> messages = new ArrayList<>();
        final GrpcWebCodec.Decoder decoder = new GrpcWebCodec.Decoder(
                false, 1024, GrpcCompression.getDecompressor(GrpcCompression.IDENTITY), messages::add);
        final byte[] two = concat(
                GrpcFramer.frameMessage(HELLO, GrpcCompression.IDENTITY),
                GrpcFramer.frameMessage(HELLO, GrpcCompression.IDENTITY));
        for (final byte b : two) {
            decoder.add(new byte[] {b}, 0, 1);
        }
        decoder.finish();
        assertThat(messages).containsExactly(HELLO, HELLO);
    }

    @Test
    void textDecoderDecodesBase64SplitAnywhere() {
        final List<Bytes> messages = new ArrayList<>();
        final GrpcWebCodec.Decoder decoder = new GrpcWebCodec.Decoder(
                true, 1024, GrpcCompression.getDecompressor(GrpcCompression.IDENTITY), messages::add);
        final byte[] encoded = Base64.getEncoder().encode(GrpcFramer.frameMessage(HELLO, GrpcCompression.IDENTITY));
        decoder.add(encoded, 0, 3);
        decoder.add(encoded, 3, encoded.length - 3);
        decoder.finish();
        assertThat(messages).containsExactly(HELLO);
    }

    @Test
    void binaryFinishFailsOnTruncatedMessage() {
        final GrpcWebCodec.Decoder decoder = new GrpcWebCodec.Decoder(
                false, 1024, GrpcCompression.getDecompressor(GrpcCompression.IDENTITY), m -> {});
        final byte[] frame = GrpcFramer.frameMessage(HELLO, GrpcCompression.IDENTITY);
        decoder.add(frame, 0, frame.length - 1);
        assertThatThrownBy(decoder::finish).isInstanceOfSatisfying(GrpcException.class, e -> assertThat(e.status())
                .isEqualTo(GrpcStatus.INVALID_ARGUMENT));
    }

    @Test
    void textFinishFailsOnTruncatedBase64() {
        final GrpcWebCodec.Decoder decoder = new GrpcWebCodec.Decoder(
                true, 1024, GrpcCompression.getDecompressor(GrpcCompression.IDENTITY), m -> {});
        decoder.add("AAAA".getBytes(StandardCharsets.US_ASCII), 0, 3);
        assertThatThrownBy(decoder::finish).isInstanceOfSatisfying(GrpcException.class, e -> assertThat(e.status())
                .isEqualTo(GrpcStatus.INVALID_ARGUMENT));
    }

    @Test
    void abortedDecoderDoesNotValidate() {
        final GrpcWebCodec.Decoder decoder = new GrpcWebCodec.Decoder(
                true, 1024, GrpcCompression.getDecompressor(GrpcCompression.IDENTITY), m -> {});
        decoder.add("AAAA".getBytes(StandardCharsets.US_ASCII), 0, 3);
        decoder.abort();
        decoder.abort();
    }

    @Test
    void oversizeMessageIsRejected() {
        final GrpcWebCodec.Decoder decoder =
                new GrpcWebCodec.Decoder(false, 2, GrpcCompression.getDecompressor(GrpcCompression.IDENTITY), m -> {});
        final byte[] frame = GrpcFramer.frameMessage(HELLO, GrpcCompression.IDENTITY);
        assertThatThrownBy(() -> decoder.add(frame, 0, frame.length)).isInstanceOf(GrpcException.class);
    }

    private static byte[] concat(final byte[] a, final byte[] b) {
        final byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
