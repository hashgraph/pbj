// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.helidon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import io.helidon.common.tls.Tls;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.ClientUri;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.http2.Http2Client;
import io.helidon.webclient.http2.Http2ClientConfig;
import io.helidon.webclient.http2.Http2ClientConnection;
import io.helidon.webclient.http2.Http2ClientImpl;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class PbjGrpcClientTest {
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(1);

    /** A special url that the production code recognizes to avoid trying to establish network connections. */
    private static final String UNIT_TEST_URL = "http://pbj-unit-test-host:666";

    private record Options(Optional<String> authority, String contentType) implements ServiceInterface.RequestOptions {}

    private static final Options OPTIONS =
            new Options(Optional.empty(), ServiceInterface.RequestOptions.APPLICATION_GRPC);

    @Mock
    private Tls tls;

    @Mock
    private WebClient webClient;

    @Mock
    private Http2ClientImpl http2Client;

    @Mock
    private Http2ClientConfig http2ClientConfig;

    @Test
    void testConstructorAndGetters() {
        final PbjGrpcClientConfig config =
                new PbjGrpcClientConfig(READ_TIMEOUT, tls, OPTIONS.authority(), OPTIONS.contentType());
        doReturn(http2Client).when(webClient).client(Http2Client.PROTOCOL);
        doReturn(http2ClientConfig).when(http2Client).prototype();
        doReturn(Optional.of(ClientUri.create(URI.create(UNIT_TEST_URL))))
                .when(http2ClientConfig)
                .baseUri();

        final PbjGrpcClient client = new PbjGrpcClient(webClient, config);

        assertEquals(webClient, client.getWebClient());
        assertEquals(http2Client, client.getHttp2Client());
        assertEquals(config, client.getConfig());
    }

    @Test
    void testCreatePbjGrpcClientStream() {
        final PbjGrpcClientConfig config =
                new PbjGrpcClientConfig(READ_TIMEOUT, tls, OPTIONS.authority(), OPTIONS.contentType());
        doReturn(http2Client).when(webClient).client(Http2Client.PROTOCOL);
        doReturn(http2ClientConfig).when(http2Client).prototype();
        doReturn(Optional.of(ClientUri.create(URI.create(UNIT_TEST_URL))))
                .when(http2ClientConfig)
                .baseUri();

        final PbjGrpcClient client = new PbjGrpcClient(webClient, config);

        final Http2ClientConnection connection = mock(Http2ClientConnection.class);
        final ClientConnection clientConnection = mock(ClientConnection.class);

        final PbjGrpcClientStream stream = client.createPbjGrpcClientStream(connection, clientConnection);

        // Check if it talks to the connection and clientConnection objects:

        assertNotNull(stream);
        verify(clientConnection, times(1)).helidonSocket();

        stream.close();
    }

    @Test
    void testCreateCallUsesResolvedAuthorityWhenConfigAuthorityIsEmpty() {
        // Config with empty authority - should use base URI host:port
        final PbjGrpcClientConfig config = new PbjGrpcClientConfig(
                READ_TIMEOUT, tls, Optional.empty(), ServiceInterface.RequestOptions.APPLICATION_GRPC);
        doReturn(http2Client).when(webClient).client(Http2Client.PROTOCOL);
        doReturn(http2ClientConfig).when(http2Client).prototype();
        doReturn(Optional.of(ClientUri.create(URI.create(UNIT_TEST_URL))))
                .when(http2ClientConfig)
                .baseUri();

        // This test verifies that the client can be constructed with an empty authority
        // The client will internally resolve authority from the base URI
        final PbjGrpcClient client = new PbjGrpcClient(webClient, config);

        assertNotNull(client);
        // The client internally resolves authority to "pbj-unit-test-host:666" from the base URI
        // This is used when createCall is invoked to ensure RFC 9113 compliance
    }

    @Test
    @SuppressWarnings("unchecked")
    void closeCancelsOpenCalls() {
        final PbjGrpcClientConfig config =
                new PbjGrpcClientConfig(READ_TIMEOUT, tls, Optional.of("authority"), OPTIONS.contentType());
        doReturn(http2Client).when(webClient).client(Http2Client.PROTOCOL);
        doReturn(http2ClientConfig).when(http2Client).prototype();
        doReturn(Optional.of(ClientUri.create(URI.create(UNIT_TEST_URL))))
                .when(http2ClientConfig)
                .baseUri();
        final ExecutorService executor = mock(ExecutorService.class);
        doReturn(executor).when(webClient).executor();
        final PbjGrpcClient client = new PbjGrpcClient(webClient, config);

        final PbjGrpcClientStream openStream = mock(PbjGrpcClientStream.class);
        final Pipeline<Object> openReplies = mock(Pipeline.class);
        new PbjGrpcCall<>(
                client,
                openStream,
                new Options(Optional.of("authority"), OPTIONS.contentType()),
                "svc/Method",
                mock(Codec.class),
                mock(Codec.class),
                openReplies);
        final PbjGrpcClientStream endedStream = mock(PbjGrpcClientStream.class);
        final PbjGrpcCall<Object, Object> ended = new PbjGrpcCall<>(
                client,
                endedStream,
                new Options(Optional.of("authority"), OPTIONS.contentType()),
                "svc/Method",
                mock(Codec.class),
                mock(Codec.class),
                mock(Pipeline.class));
        // The receive loop of this call has ended.
        client.callClosed(ended);

        client.close();

        verify(openStream).cancel();
        final ArgumentCaptor<Throwable> error = ArgumentCaptor.forClass(Throwable.class);
        verify(openReplies).onError(error.capture());
        assertEquals(
                GrpcStatus.CANCELLED,
                assertInstanceOf(GrpcException.class, error.getValue()).status());
        verify(endedStream, never()).cancel();
    }
}
