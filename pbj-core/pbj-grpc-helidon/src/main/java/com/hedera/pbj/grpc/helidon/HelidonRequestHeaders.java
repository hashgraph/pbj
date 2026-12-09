// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.helidon;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.helidon.http.Header;
import io.helidon.http.HeaderNames;
import io.helidon.http.Headers;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;

/** Adapts Helidon {@link Headers} to the transport-neutral {@link GrpcRequestHeaders}. */
final class HelidonRequestHeaders implements GrpcRequestHeaders {
    private final Headers headers;

    HelidonRequestHeaders(@NonNull final Headers headers) {
        this.headers = requireNonNull(headers);
    }

    @Override
    @Nullable
    public String get(@NonNull final String lowerCaseName) {
        return headers.first(HeaderNames.create(lowerCaseName)).orElse(null);
    }

    @Override
    @NonNull
    public List<String> getAll(@NonNull final String lowerCaseName) {
        final var name = HeaderNames.create(lowerCaseName);
        return headers.contains(name) ? headers.get(name).allValues(true) : List.of();
    }

    @Override
    public void forEach(@NonNull final BiConsumer<String, String> action) {
        for (final Header header : headers) {
            action.accept(header.name().toLowerCase(Locale.ROOT), header.values());
        }
    }
}
