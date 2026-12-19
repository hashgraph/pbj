// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.google.protobuf.Parser;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.RandomAccessData;
import edu.umd.cs.findbugs.annotations.NonNull;
import greeter.HelloReply;
import greeter.HelloRequest;

/** A PBJ codec for Google protobuf messages, so the client can send the greeter's protobuf types. */
final class ProtoCodec<T extends Message> extends Codec<T> {
    static final ProtoCodec<HelloRequest> REQUEST =
            new ProtoCodec<>(HelloRequest.parser(), HelloRequest.getDefaultInstance());
    static final ProtoCodec<HelloReply> REPLY = new ProtoCodec<>(HelloReply.parser(), HelloReply.getDefaultInstance());

    private final Parser<T> parser;
    private final T defaultInstance;

    private ProtoCodec(final Parser<T> parser, final T defaultInstance) {
        this.parser = parser;
        this.defaultInstance = defaultInstance;
    }

    @NonNull
    @Override
    protected T parseImpl(
            @NonNull final ReadableSequentialData input,
            final boolean strictMode,
            final boolean parseUnknownFields,
            final int maxDepth,
            final int maxSize)
            throws ParseException {
        try {
            return parser.parseFrom(input.readBytes((int) input.remaining()).toByteArray());
        } catch (final InvalidProtocolBufferException e) {
            throw new ParseException(e);
        }
    }

    @Override
    protected void writeImpl(@NonNull final T item, @NonNull final WritableSequentialData output) {
        output.writeBytes(item.toByteArray());
    }

    @Override
    protected long writeImpl(@NonNull final T item, @NonNull final RandomAccessData output, final long offset) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int measureRecord(final T item) {
        return item.getSerializedSize();
    }

    @Override
    public T getDefaultInstance() {
        return defaultInstance;
    }
}
