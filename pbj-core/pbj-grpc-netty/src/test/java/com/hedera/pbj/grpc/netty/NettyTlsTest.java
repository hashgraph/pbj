// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import greeter.GreeterGrpc;
import greeter.HelloReply;
import greeter.HelloRequest;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.NettyChannelBuilder;
import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.SslContextBuilder;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * TLS with ALPN, mutual TLS, and h2c upgrade on plaintext listeners.
 *
 * <p>The PEM files in {@code src/test/resources/tls} were generated once with OpenSSL 4.1, with 100-year validity.
 * The keys are ECDSA P-256 in PKCS#8, so the server can use the Consensus Node's ECDSA cipher on TLSv1.2:
 *
 * <pre>
 * openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -noenc -keyout ca.key -out ca.crt \
 *     -days 36500 -subj "/CN=PBJ Test CA" \
 *     -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign"
 *
 * openssl req -new -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -noenc -keyout server.key -out server.csr \
 *     -subj "/CN=localhost"
 * printf "basicConstraints=CA:FALSE\nkeyUsage=critical,digitalSignature\nextendedKeyUsage=serverAuth\n\
 * subjectAltName=DNS:localhost,IP:127.0.0.1\n" &gt; server.ext
 * openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -set_serial 2 -days 36500 -extfile server.ext \
 *     -out server.crt
 *
 * openssl req -new -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -noenc -keyout client.key -out client.csr \
 *     -subj "/CN=pbj-test-client"
 * printf "basicConstraints=CA:FALSE\nkeyUsage=critical,digitalSignature\nextendedKeyUsage=clientAuth\n" \
 *     &gt; client.ext
 * openssl x509 -req -in client.csr -CA ca.crt -CAkey ca.key -set_serial 3 -days 36500 -extfile client.ext \
 *     -out client.crt
 * </pre>
 *
 * <p>Only {@code ca.crt}, {@code server.crt}, {@code server.key}, {@code client.crt} and {@code client.key} are
 * kept; the CA key was discarded.
 */
@Timeout(20)
class NettyTlsTest {
    private static final Path CA = resource("ca.crt");
    private static final Path SERVER_CRT = resource("server.crt");
    private static final Path SERVER_KEY = resource("server.key");
    private static final Path CLIENT_CRT = resource("client.crt");
    private static final Path CLIENT_KEY = resource("client.key");

    /** The Consensus Node's TLS protocols and ciphers. */
    private static final String[] CN_PROTOCOLS = {"TLSv1.2", "TLSv1.3"};

    private static final String[] CN_CIPHERS = {
        "TLS_DHE_RSA_WITH_AES_256_GCM_SHA384", "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384", "TLS_AES_256_GCM_SHA384"
    };

    private static final HelloRequest PBJ =
            HelloRequest.newBuilder().setName("PBJ").build();
    private static final String SAY_HELLO = "/greeter.Greeter/sayHello";

    private final TestServers servers = new TestServers();
    private final NettyGrpcServerTest.RecordingGreeter greeter = new NettyGrpcServerTest.RecordingGreeter();
    private ManagedChannel channel;

    @AfterEach
    void tearDown() throws InterruptedException {
        if (channel != null) {
            channel.shutdownNow();
            channel.awaitTermination(5, TimeUnit.SECONDS);
        }
        servers.close();
    }

    private static Path resource(final String name) {
        try {
            return Path.of(Objects.requireNonNull(NettyTlsTest.class.getResource("/tls/" + name))
                    .toURI());
        } catch (final URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private PbjNettyServer startTls(final PbjTlsConfig tls) {
        return servers.start(listener -> listener.service(greeter).tls(tls));
    }

    /** An io.grpc TLS channel to the server, trusting the test CA, with the client certificate if asked. */
    private GreeterGrpc.GreeterBlockingStub tlsStub(final PbjNettyServer server, final boolean clientCert)
            throws SSLException {
        final SslContextBuilder ssl = GrpcSslContexts.forClient().trustManager(CA.toFile());
        if (clientCert) {
            ssl.keyManager(CLIENT_CRT.toFile(), CLIENT_KEY.toFile());
        }
        channel = NettyChannelBuilder.forAddress("localhost", server.port(TestServers.LISTENER))
                .sslContext(ssl.build())
                .build();
        return GreeterGrpc.newBlockingStub(channel);
    }

    @Test
    void tlsUnaryWithIoGrpcClient() throws Exception {
        final PbjNettyServer server =
                startTls(PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY).build());
        assertThat(tlsStub(server, false).sayHello(PBJ).getMessage()).isEqualTo("Hello PBJ");
        assertThat(greeter.lastOptions.get().remoteCertificateChain()).isEmpty();
    }

    @Test
    void tlsFromKeyManager() throws Exception {
        final KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        final String pem = Files.readString(SERVER_KEY, StandardCharsets.US_ASCII)
                .replaceAll("-----[A-Z ]+-----", "")
                .replaceAll("\\s", "");
        final PrivateKey key = KeyFactory.getInstance("EC")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        store.setKeyEntry("server", key, new char[0], readCerts(SERVER_CRT).toArray(new Certificate[0]));
        final KeyManagerFactory keyManager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManager.init(store, new char[0]);
        final PbjNettyServer server =
                startTls(PbjTlsConfig.fromKeyManager(keyManager).build());
        assertThat(tlsStub(server, false).sayHello(PBJ).getMessage()).isEqualTo("Hello PBJ");
    }

    @Test
    void cnProtocolsAndCiphersEnforced() throws Exception {
        final PbjTlsConfig tls = PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                .protocols(CN_PROTOCOLS)
                .ciphers(CN_CIPHERS)
                .build();
        assertThat(tls.protocols()).containsExactly(CN_PROTOCOLS);
        assertThat(tls.ciphers()).containsExactly(CN_CIPHERS);
        final SSLEngine engine = tls.sslContext().newEngine(ByteBufAllocator.DEFAULT);
        assertThat(engine.getEnabledProtocols()).containsExactlyInAnyOrder(CN_PROTOCOLS);
        assertThat(engine.getEnabledCipherSuites()).containsExactlyInAnyOrder(CN_CIPHERS);
        engine.closeOutbound();

        final PbjNettyServer server = startTls(tls);
        final int port = server.port(TestServers.LISTENER);
        assertThat(tlsStub(server, false).sayHello(PBJ).getMessage()).isEqualTo("Hello PBJ");

        try (SSLSocket socket = handshake(port, s -> s.setEnabledProtocols(new String[] {"TLSv1.3"}))) {
            assertThat(socket.getSession().getProtocol()).isEqualTo("TLSv1.3");
            assertThat(socket.getSession().getCipherSuite()).isEqualTo("TLS_AES_256_GCM_SHA384");
        }
        try (SSLSocket socket = handshake(port, s -> s.setEnabledProtocols(new String[] {"TLSv1.2"}))) {
            assertThat(socket.getSession().getProtocol()).isEqualTo("TLSv1.2");
            assertThat(socket.getSession().getCipherSuite()).isEqualTo("TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384");
        }
        // A cipher the server does not allow.
        assertThatThrownBy(() -> handshake(port, s -> {
                            s.setEnabledProtocols(new String[] {"TLSv1.2"});
                            s.setEnabledCipherSuites(new String[] {"TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256"});
                        })
                        .close())
                .isInstanceOf(SSLException.class);
        // A protocol the server does not allow. The JDK disables TLSv1.1, so this client fails on its own side;
        // the enabled-protocols assertion above and serverOnlyAllowingTls13RejectsTls12Client cover the server.
        assertThatThrownBy(() -> handshake(port, s -> s.setEnabledProtocols(new String[] {"TLSv1.1"}))
                        .close())
                .isInstanceOf(SSLException.class);
    }

    @Test
    void serverOnlyAllowingTls13RejectsTls12Client() {
        final PbjNettyServer server = startTls(PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                .protocols("TLSv1.3")
                .build());
        final int port = server.port(TestServers.LISTENER);
        assertThatThrownBy(() -> handshake(port, s -> s.setEnabledProtocols(new String[] {"TLSv1.2"}))
                        .close())
                .isInstanceOf(SSLException.class);
    }

    @Test
    void mtlsPeerCertificateChainInRequestOptions() throws Exception {
        final PbjNettyServer server = startTls(PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                .clientAuth(PbjTlsConfig.ClientAuth.REQUIRE)
                .trustPem(CA)
                .build());
        assertThat(tlsStub(server, true).sayHello(PBJ).getMessage()).isEqualTo("Hello PBJ");
        final Optional<Certificate[]> chain = greeter.lastOptions.get().remoteCertificateChain();
        assertThat(chain).isPresent();
        final X509Certificate peer = (X509Certificate) chain.orElseThrow()[0];
        assertThat(peer.getSubjectX500Principal().getName()).isEqualTo("CN=pbj-test-client");
    }

    @Test
    void mtlsOptionalAcceptsClientWithoutCert() throws Exception {
        final PbjNettyServer server = startTls(PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                .clientAuth(PbjTlsConfig.ClientAuth.OPTIONAL)
                .trustManager(trustManagerFactory())
                .build());
        assertThat(tlsStub(server, false).sayHello(PBJ).getMessage()).isEqualTo("Hello PBJ");
        assertThat(greeter.lastOptions.get().remoteCertificateChain()).isEmpty();
    }

    @Test
    void mtlsRequiredRejectsClientWithoutCert() throws Exception {
        final PbjNettyServer server = startTls(PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                .clientAuth(PbjTlsConfig.ClientAuth.REQUIRE)
                .trustPem(CA)
                .build());
        final GreeterGrpc.GreeterBlockingStub stub = tlsStub(server, false);
        assertThatThrownBy(() -> stub.sayHello(PBJ))
                .isInstanceOfSatisfying(
                        StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
        assertThat(greeter.lastOptions.get()).isNull();
    }

    @Test
    void alpnHttp1GoesToTheHttp1Handler() throws Exception {
        final PbjNettyServer server =
                startTls(PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY).build());
        try (SSLSocket socket = handshake(server.port(TestServers.LISTENER), s -> {
            final SSLParameters parameters = s.getSSLParameters();
            parameters.setApplicationProtocols(new String[] {"http/1.1"});
            s.setSSLParameters(parameters);
        })) {
            assertThat(socket.getApplicationProtocol()).isEqualTo("http/1.1");
            assertThat(http1Exchange(socket)).startsWith("HTTP/1.1 404");
        }
    }

    @Test
    void h2cUpgradeFromHttp1() throws Exception {
        final PbjNettyServer server = servers.start(listener -> listener.service(greeter));
        final byte[] upgrade = RawHttp2Client.h2cUpgradeRequest("GET", "/", "", new byte[0]);
        try (RawHttp2Client client = new RawHttp2Client(server.port(TestServers.LISTENER), upgrade)) {
            assertThat(client.upgradeResponse().get(5, TimeUnit.SECONDS)).startsWith("HTTP/1.1 101");
            // The upgrade request itself is answered on stream 1; it is not a gRPC call.
            final RawHttp2Client.StreamResult upgraded = client.stream(1);
            upgraded.done.get(5, TimeUnit.SECONDS);
            assertThat(upgraded.headers.getFirst().status().toString()).isEqualTo("404");

            final RawHttp2Client.StreamResult call =
                    client.headers(3, RawHttp2Client.grpcHeaders(SAY_HELLO, "application/grpc"), false);
            client.data(3, RawHttp2Client.grpcFrame(PBJ.toByteArray()), true);
            call.done.get(5, TimeUnit.SECONDS);
            assertHelloPbjReply(call);
        }
    }

    @Test
    void h2cUpgradeRequestThatIsAGrpcCall() throws Exception {
        final PbjNettyServer server = servers.start(listener -> listener.service(greeter));
        final byte[] upgrade = RawHttp2Client.h2cUpgradeRequest(
                "POST",
                SAY_HELLO,
                "Content-Type: application/grpc\r\nTE: trailers\r\n",
                RawHttp2Client.grpcFrame(PBJ.toByteArray()));
        try (RawHttp2Client client = new RawHttp2Client(server.port(TestServers.LISTENER), upgrade)) {
            assertThat(client.upgradeResponse().get(5, TimeUnit.SECONDS)).startsWith("HTTP/1.1 101");
            final RawHttp2Client.StreamResult upgraded = client.stream(1);
            upgraded.done.get(5, TimeUnit.SECONDS);
            assertHelloPbjReply(upgraded);

            // The connection carries more calls after the upgrade.
            final RawHttp2Client.StreamResult call =
                    client.headers(3, RawHttp2Client.grpcHeaders(SAY_HELLO, "application/grpc"), false);
            client.data(3, RawHttp2Client.grpcFrame(PBJ.toByteArray()), true);
            call.done.get(5, TimeUnit.SECONDS);
            assertHelloPbjReply(call);
        }
    }

    @Test
    void priorKnowledgeStillWorks() {
        final PbjNettyServer server = servers.start(listener -> listener.service(greeter));
        assertThat(GreeterGrpc.newBlockingStub(servers.channel(server))
                        .sayHello(PBJ)
                        .getMessage())
                .isEqualTo("Hello PBJ");
    }

    @Test
    void http1WithoutUpgradeGoesToTheHttp1Handler() throws Exception {
        final PbjNettyServer server = servers.start(listener -> listener.service(greeter));
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port(TestServers.LISTENER))) {
            assertThat(http1Exchange(socket)).startsWith("HTTP/1.1 404");
        }
    }

    @Test
    void missingCertFileThrowsAtBuild() {
        final Path missing = SERVER_CRT.resolveSibling("missing.crt");
        assertThatThrownBy(() -> PbjTlsConfig.fromPem(missing, SERVER_KEY).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(missing.toString());
        assertThatThrownBy(() -> PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                        .clientAuth(PbjTlsConfig.ClientAuth.REQUIRE)
                        .trustPem(missing)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(missing.toString());
    }

    @Test
    void clientAuthWithoutTrustThrowsAtBuild() {
        for (final PbjTlsConfig.ClientAuth auth :
                List.of(PbjTlsConfig.ClientAuth.OPTIONAL, PbjTlsConfig.ClientAuth.REQUIRE)) {
            assertThatThrownBy(() -> PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                            .clientAuth(auth)
                            .build())
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("trust");
        }
    }

    @Test
    void trustWithoutClientAuthThrowsAtBuild() throws Exception {
        assertThatThrownBy(() -> PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                        .trustPem(CA)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("clientAuth");
        final TrustManagerFactory trust = trustManagerFactory();
        assertThatThrownBy(() -> PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                        .clientAuth(PbjTlsConfig.ClientAuth.NONE)
                        .trustManager(trust)
                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("clientAuth");
    }

    @Test
    void handshakeTimeoutClosesSilentClient() throws Exception {
        final PbjNettyServer server = startTls(PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                .handshakeTimeout(Duration.ofMillis(200))
                .build());
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port(TestServers.LISTENER))) {
            socket.setSoTimeout(5000);
            final long start = System.nanoTime();
            // The client sends nothing; the server closes once the handshake times out.
            assertThat(socket.getInputStream().read()).isEqualTo(-1);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
        }
    }

    @Test
    void peerCertificateChainIsCopiedPerCall() throws Exception {
        final PbjNettyServer server = startTls(PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                .clientAuth(PbjTlsConfig.ClientAuth.REQUIRE)
                .trustPem(CA)
                .build());
        final GreeterGrpc.GreeterBlockingStub stub = tlsStub(server, true);
        stub.sayHello(PBJ);
        final Certificate[] first =
                greeter.lastOptions.get().remoteCertificateChain().orElseThrow();
        Arrays.fill(first, null);
        // A second call on the same connection sees the chain unchanged.
        stub.sayHello(PBJ);
        final Certificate[] second =
                greeter.lastOptions.get().remoteCertificateChain().orElseThrow();
        assertThat(second).isNotSameAs(first).doesNotContainNull();
        assertThat(((X509Certificate) second[0]).getSubjectX500Principal().getName())
                .isEqualTo("CN=pbj-test-client");
    }

    @Test
    void invalidSettingsThrowAtBuild() {
        assertThatThrownBy(() -> PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                        .ciphers("NOT_A_CIPHER")
                        .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY).handshakeTimeout(Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        // A certificate where the key should be.
        assertThatThrownBy(() -> PbjTlsConfig.fromPem(SERVER_CRT, SERVER_CRT).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void listenerExposesTls() {
        final PbjTlsConfig tls = PbjTlsConfig.fromPem(SERVER_CRT, SERVER_KEY)
                .handshakeTimeout(Duration.ofSeconds(3))
                .build();
        final PbjListener listener = PbjListener.builder("tls")
                .bind(new InetSocketAddress(0))
                .tls(tls)
                .build();
        assertThat(listener.tls()).isSameAs(tls);
        assertThat(tls.handshakeTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(tls.clientAuth()).isEqualTo(PbjTlsConfig.ClientAuth.NONE);
        assertThat(tls.protocols()).isEmpty();
        assertThat(tls.ciphers()).isEmpty();
        assertThat(PbjListener.builder("plain")
                        .bind(new InetSocketAddress(0))
                        .build()
                        .tls())
                .isNull();
    }

    // -----------------------------------------------------------------------------------------------------------------

    private static void assertHelloPbjReply(final RawHttp2Client.StreamResult result) throws IOException {
        assertThat(result.headers.getFirst().status().toString()).isEqualTo("200");
        assertThat(result.last().get("grpc-status").toString()).isEqualTo("0");
        final byte[] data = result.dataBytes();
        assertThat(data.length).isGreaterThan(5);
        assertThat(HelloReply.parseFrom(Arrays.copyOfRange(data, 5, data.length))
                        .getMessage())
                .isEqualTo("Hello PBJ");
    }

    /**
     * Send a plain HTTP/1.1 GET of a path with no route, asking to close the connection, and read the whole response,
     * which ends when the server closes.
     */
    private static String http1Exchange(final Socket socket) throws IOException {
        socket.setSoTimeout(5000);
        socket.getOutputStream()
                .write("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        final InputStream in = socket.getInputStream();
        return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
    }

    /** Connect a JDK TLS socket that trusts the test CA, configure it, and complete the handshake. */
    private static SSLSocket handshake(final int port, final Consumer<SSLSocket> configure)
            throws IOException, GeneralSecurityException {
        final SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustManagerFactory().getTrustManagers(), null);
        final SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket("localhost", port);
        try {
            socket.setSoTimeout(5000);
            configure.accept(socket);
            socket.startHandshake();
            return socket;
        } catch (final IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    private static List<Certificate> readCerts(final Path pem) throws GeneralSecurityException, IOException {
        return List.copyOf(CertificateFactory.getInstance("X.509")
                .generateCertificates(new ByteArrayInputStream(Files.readAllBytes(pem))));
    }

    private static TrustManagerFactory trustManagerFactory() throws GeneralSecurityException, IOException {
        final KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        store.setCertificateEntry("ca", readCerts(CA).getFirst());
        final TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        return factory;
    }
}
