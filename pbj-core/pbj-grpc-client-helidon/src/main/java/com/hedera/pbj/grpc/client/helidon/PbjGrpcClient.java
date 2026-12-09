// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.helidon;

import com.hedera.pbj.grpc.common.compression.GrpcCompressionRegistry;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.grpc.GrpcCall;
import com.hedera.pbj.runtime.grpc.GrpcClient;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.helidon.http.http2.Http2Settings;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.ConnectionKey;
import io.helidon.webclient.api.DefaultDnsResolver;
import io.helidon.webclient.api.DnsAddressLookup;
import io.helidon.webclient.api.Proxy;
import io.helidon.webclient.api.TcpClientConnection;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientConnection;
import io.helidon.webclient.http2.Http2ClientImpl;
import io.helidon.webclient.http2.Http2StreamConfig;
import java.io.UncheckedIOException;
import java.net.SocketAddress;
import java.net.SocketException;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A PBJ GRPC client that uses the Helidon WebClient and its HTTP2 client implementation to call remote GRPC services.
 */
public final class PbjGrpcClient implements GrpcClient, AutoCloseable {
    static {
        GrpcCompressionRegistry.initialize();
    }

    private final WebClient webClient;
    private final PbjGrpcClientConfig config;

    private final Http2Client http2Client;
    private final ClientUri baseUri;
    private final String resolvedAuthority;

    private final ClientConnection clientConnection;
    private final Http2ClientConnection connection;

    /** Calls whose receive loop is still running. */
    private final Set<PbjGrpcCall<?, ?>> openCalls = ConcurrentHashMap.newKeySet();

    /**
     * Create a new PBJ GRPC client.
     * @param webClient Helidon WebClient instance that MUST specify the baseURI for the service
     * @param config a configuration for this client
     */
    public PbjGrpcClient(final WebClient webClient, final PbjGrpcClientConfig config) {
        this.webClient = webClient;
        this.config = config;
        this.http2Client = webClient.client(Http2Client.PROTOCOL);
        this.baseUri = this.http2Client
                .prototype()
                .baseUri()
                .orElseThrow(() -> new IllegalStateException("No base URI provided in the WebClient."));
        this.resolvedAuthority = config.authority()
                .filter(authority -> !authority.isBlank())
                .orElseGet(() -> createAuthorityFromClientUri(this.baseUri));

        this.clientConnection = createClientConnection();
        this.connection = createHttp2ClientConnection(clientConnection);
    }

    /**
     * Close this client: every open call is cancelled first, so its replies pipeline receives
     * {@code onError(GrpcException(CANCELLED))}, then the connection is closed.
     */
    @Override
    public void close() {
        for (final PbjGrpcCall<?, ?> call : openCalls) {
            call.cancel();
        }
        if (connection == null) {
            // Must be a unit test, there's no any actual connections established, nothing to close.
            return;
        }
        try {
            connection.close();
        } catch (UncheckedIOException e) {
            if (e.getCause() instanceof SocketException) {
                // Ignore as the server has already closed the connection.
            } else {
                throw e;
            }
        }
    }

    /**
     * Create a new GRPC call.
     *
     * @param <RequestT> request type
     * @param <ReplyT> reply type
     * @param fullMethodName a full GRPC method name that includes the fully-qualified service name and the method name
     * @param requestCodec a PBJ codec for requests that MUST correspond to the content type in the PbjGrpcClientConfig
     * @param replyCodec a PBJ codec for replies that MUST correspond to the content type in the PbjGrpcClientConfig
     * @param pipeline a pipeline for receiving replies
     * @param metadata metadata to be sent to the service
     */
    @Override
    public <RequestT, ReplyT> GrpcCall<RequestT, ReplyT> createCall(
            final String fullMethodName,
            final Codec<RequestT> requestCodec,
            final Codec<ReplyT> replyCodec,
            final Pipeline<ReplyT> pipeline,
            final Map<String, String> metadata) {
        return createCall(fullMethodName, requestCodec, replyCodec, pipeline, metadata, null);
    }

    /**
     * Create a new GRPC call with an optional deadline. The deadline is sent to the service in the
     * {@code grpc-timeout} header, and when it expires the call is cancelled and the replies pipeline receives
     * {@code onError(GrpcException(DEADLINE_EXCEEDED))}.
     *
     * @param <RequestT> request type
     * @param <ReplyT> reply type
     * @param fullMethodName a full GRPC method name that includes the fully-qualified service name and the method name
     * @param requestCodec a PBJ codec for requests that MUST correspond to the content type in the PbjGrpcClientConfig
     * @param replyCodec a PBJ codec for replies that MUST correspond to the content type in the PbjGrpcClientConfig
     * @param pipeline a pipeline for receiving replies
     * @param metadata metadata to be sent to the service
     * @param deadline the call deadline, or null for none
     */
    @Override
    public <RequestT, ReplyT> GrpcCall<RequestT, ReplyT> createCall(
            final String fullMethodName,
            final Codec<RequestT> requestCodec,
            final Codec<ReplyT> replyCodec,
            final Pipeline<ReplyT> pipeline,
            final Map<String, String> metadata,
            @Nullable final Duration deadline) {
        final Options options = new Options(Optional.of(resolvedAuthority), config.contentType(), metadata);
        return new PbjGrpcCall<>(
                this,
                createPbjGrpcClientStream(connection, clientConnection),
                options,
                fullMethodName,
                requestCodec,
                replyCodec,
                pipeline,
                deadline);
    }

    /** Track a call whose receive loop has started, so {@link #close()} can cancel it. */
    void callOpened(final PbjGrpcCall<?, ?> call) {
        openCalls.add(call);
    }

    /** Stop tracking a call whose receive loop has ended. */
    void callClosed(final PbjGrpcCall<?, ?> call) {
        openCalls.remove(call);
    }

    WebClient getWebClient() {
        return webClient;
    }

    Http2Client getHttp2Client() {
        return http2Client;
    }

    ClientConnection getClientConnection() {
        return clientConnection;
    }

    /// Return the local `SocketAddress` of this client instance.
    public SocketAddress getLocalAddress() {
        return clientConnection.helidonSocket().localPeer().address();
    }

    Http2ClientConnection createHttp2ClientConnection(final ClientConnection clientConnection) {
        if (clientConnection == null) {
            // Must be a unit test, there's no any actual connections established, nothing to do.
            return null;
        }
        return Http2ClientConnection.create((Http2ClientImpl) getHttp2Client(), clientConnection, true);
    }

    PbjGrpcClientStream createPbjGrpcClientStream(
            final Http2ClientConnection connection, final ClientConnection clientConnection) {
        return new PbjGrpcClientStream(
                connection,
                Http2Settings.create(),
                clientConnection.helidonSocket(),
                new Http2StreamConfig() {
                    @Override
                    public boolean priorKnowledge() {
                        return true;
                    }

                    @Override
                    public int priority() {
                        return 0;
                    }

                    @Override
                    public Duration readTimeout() {
                        return getConfig().readTimeout();
                    }
                },
                ((Http2ClientImpl) http2Client).prototype(),
                connection.streamIdSequence(),
                (Http2ClientImpl) http2Client);
    }

    /**
     * @return the PbjGrpcClientConfig of this client
     */
    public PbjGrpcClientConfig getConfig() {
        return config;
    }

    /** Simple implementation of the {@link ServiceInterface.RequestOptions} interface. */
    private record Options(Optional<String> authority, String contentType, Map<String, String> metadata)
            implements ServiceInterface.RequestOptions {}

    private ClientConnection createClientConnection() {
        // We cannot (don't want to) establish connections when unit-testing, so we use a marker:
        if ("pbj-unit-test-host".equals(this.baseUri.host())) {
            return null;
        }
        final ConnectionKey connectionKey = new ConnectionKey(
                this.baseUri.scheme(),
                this.baseUri.host(),
                this.baseUri.port(),
                config.readTimeout(),
                config.tls(),
                DefaultDnsResolver.create(),
                DnsAddressLookup.defaultLookup(),
                Proxy.noProxy());
        return TcpClientConnection.create(
                        webClient, connectionKey, Collections.emptyList(), connection -> false, connection -> {})
                .connect();
    }

    private static String createAuthorityFromClientUri(final ClientUri clientUri) {
        final String host = clientUri.host();
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("Cannot derive authority because the base URI host is empty.");
        }
        final int port = clientUri.port();
        if (port > 0) {
            return host + ":" + port;
        }
        return host;
    }
}
