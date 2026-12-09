// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.integration.grpc;

import com.hedera.pbj.grpc.client.helidon.PbjGrpcClient;
import com.hedera.pbj.grpc.client.helidon.PbjGrpcClientConfig;
import com.hedera.pbj.grpc.client.netty.PbjNettyGrpcClient;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.grpc.GrpcClient;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import io.helidon.common.tls.Tls;
import io.helidon.webclient.api.WebClient;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;

/** Misc utils for GRPC tests. */
public class GrpcTestUtils {
    public static final PortsAllocator PORTS = new PortsAllocator(14100, 15200);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
    /** The length of a gRPC message prefix: a compressed flag and a 4-byte length. */
    private static final int GRPC_PREFIX_LENGTH = 5;

    /** The PBJ gRPC client implementations a test can call a server with. */
    public enum ClientTransport {
        /** {@link PbjGrpcClient}, on Helidon's HTTP/2 web client. */
        HELIDON,
        /** {@link PbjNettyGrpcClient}, directly on Netty. */
        NETTY
    }

    private record Options(Optional<String> authority, String contentType) implements ServiceInterface.RequestOptions {}

    public static final Options PROTO_OPTIONS =
            new Options(Optional.empty(), ServiceInterface.RequestOptions.APPLICATION_GRPC);

    /** sleep() for non-blocking GRPC calls to wait for results to arrive. */
    public static void sleep(final GrpcClient grpcClient) {
        boolean interrupted = false;
        // Wait a tad longer than the read timeout. The Netty client has no read timeout, so it waits as long as a
        // Helidon client created here would.
        final Duration readTimeout = grpcClient instanceof PbjGrpcClient helidonClient
                ? helidonClient.getConfig().readTimeout()
                : READ_TIMEOUT;
        // parkUntil may return early (spuriously, or at once if the thread is interrupted), so wait until the
        // deadline has really passed.
        final long deadline =
                System.currentTimeMillis() + readTimeout.plusSeconds(2).toMillis();
        while (System.currentTimeMillis() < deadline) {
            LockSupport.parkUntil(deadline);
            if (Thread.interrupted()) {
                // Clear the flag so parkUntil waits again; restored below for the caller.
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public static GrpcClient createGrpcClient(final int port, final ServiceInterface.RequestOptions requestOptions) {
        return createGrpcClient(ClientTransport.HELIDON, port, requestOptions);
    }

    public static GrpcClient createGrpcClient(
            final ClientTransport transport, final int port, final ServiceInterface.RequestOptions requestOptions) {
        return createGrpcClient(
                transport,
                port,
                requestOptions,
                GrpcCompression.IDENTITY,
                GrpcCompression.getDecompressorNames(),
                Codec.DEFAULT_MAX_SIZE,
                Codec.DEFAULT_MAX_SIZE * 5);
    }

    public static GrpcClient createGrpcClient(
            final int port,
            final ServiceInterface.RequestOptions requestOptions,
            String encoding,
            Set<String> acceptEncodings,
            int maxSize,
            int maxIncomingBufferSize) {
        return createGrpcClient(
                ClientTransport.HELIDON,
                port,
                requestOptions,
                encoding,
                acceptEncodings,
                maxSize,
                maxIncomingBufferSize);
    }

    /**
     * Create a client for a server on localhost.
     *
     * @param transport the client implementation
     * @param port the server's port
     * @param requestOptions the authority, if any, and content type of every call
     * @param encoding the request encoding
     * @param acceptEncodings the reply encodings the client accepts
     * @param maxSize the largest length-delimited field of a reply
     * @param maxIncomingBufferSize the largest reply message, including its 5-byte gRPC prefix
     * @return the client
     */
    public static GrpcClient createGrpcClient(
            final ClientTransport transport,
            final int port,
            final ServiceInterface.RequestOptions requestOptions,
            String encoding,
            Set<String> acceptEncodings,
            int maxSize,
            int maxIncomingBufferSize) {
        // If the requestOptions doesn't have an authority, provide one based on the port
        final String authority = requestOptions.authority().orElse("localhost:" + port);
        return switch (transport) {
            case HELIDON ->
                createHelidonClient(
                        port,
                        authority,
                        requestOptions.contentType(),
                        encoding,
                        acceptEncodings,
                        maxSize,
                        maxIncomingBufferSize);
            case NETTY ->
                PbjNettyGrpcClient.builder()
                        .target("localhost", port)
                        .authority(authority)
                        .contentType(requestOptions.contentType())
                        .encoding(encoding)
                        .acceptEncodings(acceptEncodings)
                        .maxFieldSize(maxSize)
                        // The same message limit as the Helidon client derives from its buffer size
                        .maxIncomingMessageSize(maxIncomingBufferSize - GRPC_PREFIX_LENGTH)
                        .build();
        };
    }

    private static GrpcClient createHelidonClient(
            final int port,
            final String authority,
            final String contentType,
            String encoding,
            Set<String> acceptEncodings,
            int maxSize,
            int maxIncomingBufferSize) {
        final Tls tls = Tls.builder().enabled(false).build();
        final WebClient webClient =
                WebClient.builder().baseUri("http://localhost:" + port).tls(tls).build();

        final PbjGrpcClientConfig config = new PbjGrpcClientConfig(
                READ_TIMEOUT,
                tls,
                Optional.of(authority),
                contentType,
                encoding,
                acceptEncodings,
                maxSize,
                maxIncomingBufferSize);

        return new PbjGrpcClient(webClient, config);
    }
}
