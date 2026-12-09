// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * A transport-neutral, read-only view of the headers of an incoming gRPC request. All header names are lower-case.
 */
public interface GrpcRequestHeaders {
    /**
     * Get the first value of a header.
     *
     * @param lowerCaseName the lower-case header name
     * @return the first value, or {@code null} if the header is absent
     */
    @Nullable
    String get(String lowerCaseName);

    /**
     * Get all values of a header, with comma-separated values split into separate entries.
     *
     * @param lowerCaseName the lower-case header name
     * @return the values, empty if the header is absent
     */
    List<String> getAll(String lowerCaseName);

    /**
     * Visit every header of the request except HTTP/2 pseudo-headers. Names are lower-case.
     *
     * @param action the action to invoke with each name and value
     */
    void forEach(BiConsumer<String, String> action);
}
