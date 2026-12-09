// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.SslContext;
import java.time.Duration;

/**
 * The connection and stream settings of one client.
 *
 * @param host the server host name or address
 * @param port the server port
 * @param authority the {@code :authority} of requests
 * @param tlsServerName the name sent with SNI, and checked against the server certificate if asked
 * @param sslContext the TLS context, or null for plaintext
 * @param hostnameVerification whether the server certificate must match {@code tlsServerName}; the TLS context must
 *     not check it when false
 * @param connectTimeout the longest time to connect, including the TLS handshake
 * @param initialWindowSize the HTTP/2 flow-control window of each stream and of the connection
 * @param maxFrameSize the largest HTTP/2 frame the client accepts
 * @param maxHeaderListSize the largest header list the client accepts
 * @param writeTimeout how long an application thread may wait to send before the call fails
 * @param maxPendingOutboundBytesPerStream the request bytes not yet written above which senders wait
 * @param allocator the buffer allocator
 */
public record ClientSettings(
        @NonNull String host,
        int port,
        @NonNull String authority,
        @NonNull String tlsServerName,
        @Nullable SslContext sslContext,
        boolean hostnameVerification,
        @NonNull Duration connectTimeout,
        int initialWindowSize,
        int maxFrameSize,
        int maxHeaderListSize,
        @NonNull Duration writeTimeout,
        int maxPendingOutboundBytesPerStream,
        @NonNull ByteBufAllocator allocator) {

    /** Checks the settings are present. */
    public ClientSettings {
        requireNonNull(host, "host");
        requireNonNull(authority, "authority");
        requireNonNull(tlsServerName, "tlsServerName");
        requireNonNull(connectTimeout, "connectTimeout");
        requireNonNull(writeTimeout, "writeTimeout");
        requireNonNull(allocator, "allocator");
    }
}
