// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.handler.codec.http.HttpHeaders;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;

/** A {@link GrpcRequestHeaders} view of HTTP/1.1 request headers. Names are matched without case. */
final class Http1RequestHeaders implements GrpcRequestHeaders {
    private final HttpHeaders headers;

    /**
     * Create a view of request headers.
     *
     * @param headers the request headers, which must not change while the view is used
     */
    Http1RequestHeaders(@NonNull final HttpHeaders headers) {
        this.headers = requireNonNull(headers);
    }

    @Nullable
    @Override
    public String get(@NonNull final String lowerCaseName) {
        return headers.get(lowerCaseName);
    }

    @NonNull
    @Override
    public List<String> getAll(@NonNull final String lowerCaseName) {
        final List<String> values = headers.getAll(lowerCaseName);
        if (values.isEmpty()) {
            return List.of();
        }
        final List<String> result = new ArrayList<>(values.size());
        for (final String value : values) {
            for (final String part : value.split(",")) {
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
        for (final Map.Entry<String, String> entry : headers) {
            action.accept(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue());
        }
    }
}
