// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.handler.codec.http2.Http2Headers;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/** A {@link GrpcRequestHeaders} view of the response headers or trailers of a call. */
final class ResponseHeaders implements GrpcRequestHeaders {
    private final Http2Headers headers;

    /**
     * Create a view.
     *
     * @param headers the headers, which must not change while the view is used
     */
    ResponseHeaders(@NonNull final Http2Headers headers) {
        this.headers = requireNonNull(headers);
    }

    @Nullable
    @Override
    public String get(@NonNull final String lowerCaseName) {
        final CharSequence value = headers.get(lowerCaseName);
        return value == null ? null : value.toString();
    }

    @NonNull
    @Override
    public List<String> getAll(@NonNull final String lowerCaseName) {
        final List<CharSequence> values = headers.getAll(lowerCaseName);
        if (values.isEmpty()) {
            return List.of();
        }
        final List<String> result = new ArrayList<>(values.size());
        for (final CharSequence value : values) {
            for (final String part : value.toString().split(",")) {
                final String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
        }
        return result;
    }

    @Override
    public void forEach(@NonNull final BiConsumer<String, String> action) {
        for (final Map.Entry<CharSequence, CharSequence> entry : headers) {
            final CharSequence name = entry.getKey();
            if (name.isEmpty() || name.charAt(0) != ':') {
                action.accept(name.toString(), entry.getValue().toString());
            }
        }
    }
}
