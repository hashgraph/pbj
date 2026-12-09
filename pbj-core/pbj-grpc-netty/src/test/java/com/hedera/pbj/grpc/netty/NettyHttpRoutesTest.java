// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2Headers;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Plain HTTP routes: HTTP/1.1 (JDK {@link HttpClient} and raw sockets), HTTP/2 over TLS with ALPN and over h2c upgrade
 * (JDK client), and HTTP/2 with prior knowledge ({@link RawHttp2Client}).
 */
@Timeout(30)
class NettyHttpRoutesTest {
    private static final String SAY_HELLO = "/greeter.Greeter/sayHello";
    private static final HttpRouteHandler LIVEZ = _ -> HttpRouteResponse.ok("OK");

    private final TestServers servers = new TestServers();
    private HttpClient client;

    @AfterEach
    void tearDown() throws InterruptedException {
        if (client != null) {
            client.close();
        }
        servers.close();
    }

    private PbjNettyServer start(final Consumer<PbjListener.Builder> listener) {
        return servers.start(builder -> {
            builder.service(new GreeterServiceImpl()).httpRoute("/healthz/livez", LIVEZ);
            listener.accept(builder);
        });
    }

    private PbjNettyServer start() {
        return start(_ -> {});
    }

    private static URI uri(final String scheme, final PbjNettyServer server, final String path) {
        return URI.create(scheme + "://127.0.0.1:" + server.port(TestServers.LISTENER) + path);
    }

    private HttpResponse<String> get(final HttpClient.Version version, final PbjNettyServer server, final String path)
            throws IOException, InterruptedException {
        if (client == null) {
            client = HttpClient.newBuilder().version(version).build();
        }
        return client.send(
                HttpRequest.newBuilder(uri("http", server, path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void getOverHttp1() throws Exception {
        final HttpResponse<String> response = get(HttpClient.Version.HTTP_1_1, start(), "/healthz/livez");
        assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_1_1);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("content-type"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("text/plain"));
        assertThat(response.body()).isEqualTo("OK");
    }

    @Test
    void getOverHttp2() throws Exception {
        // Prior knowledge.
        final PbjNettyServer plain = start();
        try (RawHttp2Client raw = new RawHttp2Client(plain.port(TestServers.LISTENER))) {
            final RawHttp2Client.StreamResult result = raw.headers(1, getHeaders("/healthz/livez"), true);
            result.done.get(5, TimeUnit.SECONDS);
            assertThat(result.headers.getFirst().status().toString()).isEqualTo("200");
            assertThat(result.headers.getFirst().get("content-type").toString()).startsWith("text/plain");
            assertThat(new String(result.dataBytes(), StandardCharsets.UTF_8)).isEqualTo("OK");
        }
        // h2c upgrade from HTTP/1.1: the upgrade request itself is served as HTTP/2 stream 1.
        final HttpResponse<String> upgraded = get(HttpClient.Version.HTTP_2, plain, "/healthz/livez");
        assertThat(upgraded.version()).isEqualTo(HttpClient.Version.HTTP_2);
        assertThat(upgraded.statusCode()).isEqualTo(200);
        assertThat(upgraded.body()).isEqualTo("OK");
        // TLS, with ALPN choosing h2.
        final PbjNettyServer tls =
                start(listener -> listener.tls(PbjTlsConfig.fromPem(resource("server.crt"), resource("server.key"))
                        .build()));
        try (HttpClient tlsClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .sslContext(trustTestCa())
                .build()) {
            final HttpResponse<String> response = tlsClient.send(
                    HttpRequest.newBuilder(uri("https", tls, "/healthz/livez"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_2);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("content-type"))
                    .hasValueSatisfying(v -> assertThat(v).startsWith("text/plain"));
            assertThat(response.body()).isEqualTo("OK");
        }
    }

    @Test
    void prefixRoute() throws Exception {
        final AtomicReference<HttpRouteRequest> seen = new AtomicReference<>();
        final PbjNettyServer server = start(listener -> listener.httpRoute("/statusz/*", request -> {
            seen.set(request);
            return HttpRouteResponse.json("{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
        }));
        final HttpResponse<String> response = get(HttpClient.Version.HTTP_1_1, server, "/statusz/inbound?x=1");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("content-type")).hasValue("application/json");
        assertThat(response.body()).isEqualTo("{\"ok\":true}");
        assertThat(seen.get().method()).isEqualTo("GET");
        assertThat(seen.get().path()).isEqualTo("/statusz/inbound");
        assertThat(seen.get().protocolVersion()).isEqualTo("HTTP/1.1");
        assertThat(seen.get().headers().get("host")).isNotNull();

        try (RawHttp2Client raw = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final Http2Headers headers = getHeaders("/statusz/outbound");
            headers.add("x-test", "yes");
            final RawHttp2Client.StreamResult result = raw.headers(1, headers, true);
            result.done.get(5, TimeUnit.SECONDS);
            assertThat(result.headers.getFirst().status().toString()).isEqualTo("200");
        }
        assertThat(seen.get().path()).isEqualTo("/statusz/outbound");
        assertThat(seen.get().protocolVersion()).isEqualTo("HTTP/2.0");
        assertThat(seen.get().headers().get("x-test")).isEqualTo("yes");
    }

    @Test
    void unknownPath404TextPlain() throws Exception {
        final PbjNettyServer server = start();
        final HttpResponse<String> response = get(HttpClient.Version.HTTP_1_1, server, "/nope");
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("content-type"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("text/plain"));
        try (RawHttp2Client raw = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final RawHttp2Client.StreamResult result = raw.headers(1, getHeaders("/nope"), true);
            result.done.get(5, TimeUnit.SECONDS);
            assertThat(result.headers.getFirst().status().toString()).isEqualTo("404");
            assertThat(result.headers.getFirst().get("content-type").toString()).startsWith("text/plain");
        }
    }

    @Test
    void grpcPathWithGetIs404() throws Exception {
        final PbjNettyServer server = start();
        assertThat(get(HttpClient.Version.HTTP_1_1, server, SAY_HELLO).statusCode())
                .isEqualTo(404);
        try (RawHttp2Client raw = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final Http2Headers headers = RawHttp2Client.grpcHeaders(SAY_HELLO, "application/grpc");
            headers.method("GET");
            final RawHttp2Client.StreamResult result = raw.headers(1, headers, true);
            result.done.get(5, TimeUnit.SECONDS);
            assertThat(result.headers.getFirst().status().toString()).isEqualTo("404");
        }
    }

    @Test
    void closeConnectionHonouredOnHttp1() throws Exception {
        final PbjNettyServer server = start(listener -> listener.httpRoute(
                "/bye", _ -> new HttpRouteResponse(200, "text/plain", "bye".getBytes(StandardCharsets.UTF_8), true)));
        final String response = http1ByeExchange(server, true);
        assertThat(response).startsWith("HTTP/1.1 200");
        assertThat(response.toLowerCase()).contains("connection: close");
        assertThat(response).endsWith("bye");
    }

    @Test
    void closeConnectionIgnoredOnHttp2() throws Exception {
        final PbjNettyServer server = start(listener -> listener.httpRoute(
                "/bye", _ -> new HttpRouteResponse(200, "text/plain", "bye".getBytes(StandardCharsets.UTF_8), true)));
        try (RawHttp2Client raw = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            for (int streamId = 1; streamId <= 3; streamId += 2) {
                final RawHttp2Client.StreamResult result = raw.headers(streamId, getHeaders("/bye"), true);
                result.done.get(5, TimeUnit.SECONDS);
                assertThat(result.rst).isNotDone();
                assertThat(result.headers.getFirst().status().toString()).isEqualTo("200");
                assertThat(result.headers.getFirst().contains("connection")).isFalse();
                assertThat(new String(result.dataBytes(), StandardCharsets.UTF_8))
                        .isEqualTo("bye");
            }
            raw.ping(42).get(5, TimeUnit.SECONDS);
            assertThat(raw.goAway()).isNotDone();
            assertThat(raw.channel().isActive()).isTrue();
        }
    }

    @Test
    void handlerExceptionIs500() throws Exception {
        final PbjNettyServer server = start(listener -> listener.httpRoute("/boom", _ -> {
            throw new IllegalStateException("boom");
        }));
        final HttpResponse<String> response = get(HttpClient.Version.HTTP_1_1, server, "/boom");
        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.headers().firstValue("content-type"))
                .hasValueSatisfying(v -> assertThat(v).startsWith("text/plain"));
        // The connection is still usable.
        assertThat(get(HttpClient.Version.HTTP_1_1, server, "/healthz/livez").statusCode())
                .isEqualTo(200);
        try (RawHttp2Client raw = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final RawHttp2Client.StreamResult result = raw.headers(1, getHeaders("/boom"), true);
            result.done.get(5, TimeUnit.SECONDS);
            assertThat(result.headers.getFirst().status().toString()).isEqualTo("500");
        }
    }

    @Test
    void handlerErrorIs500() throws Exception {
        final PbjNettyServer server = start(listener -> listener.httpRoute("/error", _ -> {
            throw new AssertionError("handler bug");
        }));
        final HttpResponse<String> response = get(HttpClient.Version.HTTP_1_1, server, "/error");
        assertThat(response.statusCode()).isEqualTo(500);
        // The connection is still usable.
        assertThat(get(HttpClient.Version.HTTP_1_1, server, "/healthz/livez").statusCode())
                .isEqualTo(200);
        try (RawHttp2Client raw = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final RawHttp2Client.StreamResult result = raw.headers(1, getHeaders("/error"), true);
            result.done.get(5, TimeUnit.SECONDS);
            assertThat(result.headers.getFirst().status().toString()).isEqualTo("500");
        }
    }

    @Test
    void noContentAndNotModifiedHaveNoBodyOrLength() throws Exception {
        final byte[] ignored = "ignored".getBytes(StandardCharsets.UTF_8);
        final PbjNettyServer server =
                start(listener -> listener.httpRoute("/204", _ -> new HttpRouteResponse(204, null, ignored, false))
                        .httpRoute("/304", _ -> new HttpRouteResponse(304, null, ignored, false)));
        for (final String path : new String[] {"/204", "/304"}) {
            final HttpResponse<String> response = get(HttpClient.Version.HTTP_1_1, server, path);
            assertThat(response.statusCode()).isEqualTo(Integer.parseInt(path.substring(1)));
            assertThat(response.headers().firstValue("content-length")).isEmpty();
            assertThat(response.body()).isEmpty();
        }
        // The kept-alive connection is still in step: the next response is read correctly.
        final HttpResponse<String> next = get(HttpClient.Version.HTTP_1_1, server, "/healthz/livez");
        assertThat(next.body()).isEqualTo("OK");
        try (RawHttp2Client raw = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            int streamId = 1;
            for (final String path : new String[] {"/204", "/304"}) {
                final RawHttp2Client.StreamResult result = raw.headers(streamId, getHeaders(path), true);
                result.done.get(5, TimeUnit.SECONDS);
                assertThat(result.headers.getFirst().status().toString()).isEqualTo(path.substring(1));
                assertThat(result.headers.getFirst().contains("content-length")).isFalse();
                assertThat(result.dataBytes()).isEmpty();
                streamId += 2;
            }
        }
    }

    @Test
    void blockingHandlerRunsOffEventLoop() throws Exception {
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch blocked = new CountDownLatch(1);
        final AtomicReference<String> thread = new AtomicReference<>();
        // Even with direct callbacks for gRPC, routes run on the offload pool.
        final PbjNettyServer server =
                start(listener -> listener.callbackMode(CallbackMode.DIRECT).httpRoute("/block", _ -> {
                    thread.set(Thread.currentThread().getName());
                    blocked.countDown();
                    release.await();
                    return HttpRouteResponse.ok("done");
                }));
        try (RawHttp2Client raw = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final RawHttp2Client.StreamResult slow = raw.headers(1, getHeaders("/block"), true);
            assertThat(blocked.await(5, TimeUnit.SECONDS)).isTrue();
            // The same connection, so the same event loop, still serves requests.
            final RawHttp2Client.StreamResult fast = raw.headers(3, getHeaders("/healthz/livez"), true);
            fast.done.get(5, TimeUnit.SECONDS);
            assertThat(fast.headers.getFirst().status().toString()).isEqualTo("200");
            assertThat(slow.done).isNotDone();
            release.countDown();
            slow.done.get(5, TimeUnit.SECONDS);
            assertThat(new String(slow.dataBytes(), StandardCharsets.UTF_8)).isEqualTo("done");
        }
        assertThat(thread.get()).startsWith("pbj-grpc-");
    }

    @Test
    void http1KeepAliveConnectionsDoNotLeak() throws Exception {
        final PbjNettyServer server = start(listener -> listener.httpRoute(
                "/bye", _ -> new HttpRouteResponse(200, "text/plain", "bye".getBytes(StandardCharsets.UTF_8), true)));
        for (int i = 0; i < 100; i++) {
            // The client asks to keep the connection open; the handler closes it.
            assertThat(http1ByeExchange(server, false)).startsWith("HTTP/1.1 200");
        }
        Await.until(Duration.ofSeconds(5), () -> server.openConnections() == 0);
    }

    @Test
    void oversizedBodyIs413() throws Exception {
        final PbjNettyServer server = start(
                listener -> listener.maxMessageSizeBytes(1024).httpRoute("/post", _ -> HttpRouteResponse.ok("posted")));
        final byte[] big = new byte[2048];
        if (client == null) {
            client =
                    HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        }
        final HttpResponse<String> tooBig = client.send(
                HttpRequest.newBuilder(uri("http", server, "/post"))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(big))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(tooBig.statusCode()).isEqualTo(413);
        final HttpResponse<String> small = client.send(
                HttpRequest.newBuilder(uri("http", server, "/post"))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[100]))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(small.statusCode()).isEqualTo(200);
        assertThat(small.body()).isEqualTo("posted");

        try (RawHttp2Client raw = new RawHttp2Client(server.port(TestServers.LISTENER))) {
            final Http2Headers headers = getHeaders("/post").method("POST");
            final RawHttp2Client.StreamResult result = raw.headers(1, headers, false);
            raw.data(1, big, true);
            result.done.get(5, TimeUnit.SECONDS);
            assertThat(result.headers.getFirst().status().toString()).isEqualTo("413");
            final RawHttp2Client.StreamResult ok =
                    raw.headers(3, getHeaders("/post").method("POST"), false);
            raw.data(3, new byte[100], true);
            ok.done.get(5, TimeUnit.SECONDS);
            assertThat(ok.headers.getFirst().status().toString()).isEqualTo("200");
        }
    }

    /** HTTP/2 request headers for a GET. */
    private static Http2Headers getHeaders(final String path) {
        return new DefaultHttp2Headers().method("GET").scheme("http").path(path).authority("localhost");
    }

    /**
     * Send one HTTP/1.1 GET of {@code /bye} on a new socket and read until the server closes it.
     *
     * @param close whether the request asks for {@code Connection: close}
     * @return the whole response
     */
    private static String http1ByeExchange(final PbjNettyServer server, final boolean close) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port(TestServers.LISTENER))) {
            socket.setSoTimeout(5000);
            final OutputStream out = socket.getOutputStream();
            out.write(("GET /bye HTTP/1.1\r\nHost: localhost\r\n" + (close ? "Connection: close\r\n" : "") + "\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            final InputStream in = socket.getInputStream();
            final ByteArrayOutputStream response = new ByteArrayOutputStream();
            // Reading to end of stream proves the server closed the socket; a timeout fails the test.
            in.transferTo(response);
            return response.toString(StandardCharsets.US_ASCII);
        }
    }

    private static Path resource(final String name) {
        try {
            return Path.of(Objects.requireNonNull(NettyHttpRoutesTest.class.getResource("/tls/" + name))
                    .toURI());
        } catch (final URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /** An SSL context that trusts the test CA. */
    private static SSLContext trustTestCa() throws Exception {
        final KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        try (InputStream in = Files.newInputStream(resource("ca.crt"))) {
            store.setCertificateEntry(
                    "ca", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        final TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(store);
        final SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        return context;
    }
}
