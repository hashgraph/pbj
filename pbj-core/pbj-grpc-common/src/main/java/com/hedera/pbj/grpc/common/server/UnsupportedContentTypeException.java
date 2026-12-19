// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

/** Thrown when a request content type is not a gRPC content type. Transports map it to HTTP status 415. */
public final class UnsupportedContentTypeException extends RuntimeException {
    /**
     * Create a new exception.
     *
     * @param message the message
     */
    public UnsupportedContentTypeException(final String message) {
        super(message);
    }
}
