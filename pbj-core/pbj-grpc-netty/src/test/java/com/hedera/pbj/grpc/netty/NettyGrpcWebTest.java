// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.util.JsonFormat;
import com.hedera.pbj.grpc.common.Base64ChunkDecoder;
import com.hedera.pbj.grpc.common.GrpcFramer;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.grpc.Pipelines;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import greeter.GreeterGrpc;
import greeter.HelloReply;
import greeter.HelloRequest;
import io.grpc.ManagedChannel;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Headers;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * gRPC-Web on the Netty server, over HTTP/1.1 (JDK {@link HttpClient} and raw sockets) and HTTP/2 with prior knowledge
 * ({@link RawHttp2Client}). Ports the behavioural cases of the Helidon {@code PbjGrpcWebServiceTest},
 * {@code PbjGrpcWebServiceHardeningTest}, {@code PbjGrpcWebServiceLifecycleTest} and {@code PbjGrpcWebSlowReaderTest},
 * with the same inputs and expected statuses and bytes.
 */
@Timeout(30)
class NettyGrpcWebTest {
    private static final String ALLOWED_ORIGIN = "https://allowed.example";
    private static final String OTHER_ORIGIN = "https://other.example";
    private static final String SAY_HELLO = "/greeter.Greeter/sayHello";
    private static final String STREAM_REPLY = "/greeter.Greeter/sayHelloStreamReply";
    private static final String STREAM_REQUEST = "/greeter.Greeter/sayHelloStreamRequest";
    private static final String STREAM_BIDI = "/greeter.Greeter/sayHelloStreamBidi";
    private static final String TEST_PATH = "/web.Test/Call";
    private static final String GRPC_WEB = "application/grpc-web";
    private static final String GRPC_WEB_PROTO = "application/grpc-web+proto";
    private static final String GRPC_WEB_TEXT = "application/grpc-web-text";
    private static final String GRPC_WEB_TEXT_PROTO = "application/grpc-web-text+proto";
    private static final int MAX_MESSAGE_SIZE = 1000;
    private static final byte[] EMPTY_MESSAGE = new byte[5];
    private static final HelloRequest REQUEST =
            HelloRequest.newBuilder().setName("PBJ").build();

    /** Which HTTP version a test sends its requests with. */
    enum Transport {
        HTTP_1_1,
        HTTP_2
    }

    private final TestServers servers = new TestServers();
    private final HttpClient http1 =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @AfterEach
    void tearDown() throws InterruptedException {
        http1.close();
        servers.close();
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Servers

    /** Start a server with the greeter service, native gRPC and gRPC-Web, as in the Helidon shared-port setup. */
    private PbjNettyServer greeter(final GreeterService service) {
        return start(
                service,
                web -> web.allowedOrigins(ALLOWED_ORIGIN).allowedHeaders("x-custom"),
                listener -> listener.maxMessageSizeBytes(MAX_MESSAGE_SIZE)
                        .httpRoute("/healthz/livez", _ -> HttpRouteResponse.ok("OK")));
    }

    private PbjNettyServer start(final ServiceInterface service, final Consumer<PbjGrpcWebConfig.Builder> web) {
        return start(service, web, _ -> {});
    }

    private PbjNettyServer start(
            final ServiceInterface service,
            final Consumer<PbjGrpcWebConfig.Builder> web,
            final Consumer<PbjListener.Builder> listener) {
        return start(service, web, listener, _ -> {});
    }

    private PbjNettyServer start(
            final ServiceInterface service,
            final Consumer<PbjGrpcWebConfig.Builder> web,
            final Consumer<PbjListener.Builder> listener,
            final Consumer<PbjNettyServer.Builder> server) {
        final PbjGrpcWebConfig.Builder config = PbjGrpcWebConfig.builder();
        web.accept(config);
        return servers.start(
                builder -> {
                    builder.service(service).grpcWeb(config.build());
                    listener.accept(builder);
                },
                server);
    }

    private static int port(final PbjNettyServer server) {
        return server.port(TestServers.LISTENER);
    }

    private static URI uri(final PbjNettyServer server, final String path) {
        return URI.create("http://127.0.0.1:" + port(server) + path);
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Requests

    private WebResponse post(
            final PbjNettyServer server,
            final Transport transport,
            final String path,
            final String contentType,
            final byte[] body,
            final Map<String, String> headers)
            throws Exception {
        if (transport == Transport.HTTP_1_1) {
            final HttpResponse<byte[]> response = http1.send(
                    request(server, path, contentType, body, headers), HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.version()).isEqualTo(HttpClient.Version.HTTP_1_1);
            final Map<String, String> responseHeaders = new HashMap<>();
            response.headers()
                    .map()
                    .forEach((name, values) -> responseHeaders.put(name.toLowerCase(Locale.ROOT), values.getFirst()));
            return WebResponse.parse(response.statusCode(), responseHeaders, response.body());
        }
        try (RawHttp2Client client = new RawHttp2Client(port(server))) {
            final Http2Headers request = new DefaultHttp2Headers()
                    .method("POST")
                    .scheme("http")
                    .path(path)
                    .authority("localhost")
                    .add("content-type", contentType)
                    .add("x-grpc-web", "1");
            headers.forEach((name, value) -> request.add(name.toLowerCase(Locale.ROOT), value));
            final RawHttp2Client.StreamResult result = client.headers(1, request, body.length == 0);
            if (body.length > 0) {
                client.data(1, body, true);
            }
            result.done.get(10, TimeUnit.SECONDS);
            return http2Response(result);
        }
    }

    private static WebResponse http2Response(final RawHttp2Client.StreamResult result) {
        final Http2Headers first = result.headers.getFirst();
        final Map<String, String> responseHeaders = new HashMap<>();
        for (final Map.Entry<CharSequence, CharSequence> header : first) {
            final String name = header.getKey().toString();
            if (!name.startsWith(":")) {
                responseHeaders.putIfAbsent(name, header.getValue().toString());
            }
        }
        return WebResponse.parse(Integer.parseInt(first.status().toString()), responseHeaders, result.dataBytes());
    }

    private static HttpRequest request(
            final PbjNettyServer server,
            final String path,
            final String contentType,
            final byte[] body,
            final Map<String, String> headers) {
        final HttpRequest.Builder request = HttpRequest.newBuilder(uri(server, path))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .header("content-type", contentType)
                .header("x-grpc-web", "1");
        headers.forEach(request::header);
        return request.build();
    }

    /** Send a CORS preflight request. */
    private PreflightResponse preflight(
            final PbjNettyServer server,
            final Transport transport,
            final String path,
            final Map<String, String> headers)
            throws Exception {
        if (transport == Transport.HTTP_1_1) {
            final HttpRequest.Builder request =
                    HttpRequest.newBuilder(uri(server, path)).method("OPTIONS", HttpRequest.BodyPublishers.noBody());
            headers.forEach(request::header);
            final HttpResponse<byte[]> response = http1.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            final Map<String, String> responseHeaders = new HashMap<>();
            response.headers()
                    .map()
                    .forEach((name, values) -> responseHeaders.put(name.toLowerCase(Locale.ROOT), values.getFirst()));
            return new PreflightResponse(response.statusCode(), responseHeaders);
        }
        try (RawHttp2Client client = new RawHttp2Client(port(server))) {
            final Http2Headers request = new DefaultHttp2Headers()
                    .method("OPTIONS")
                    .scheme("http")
                    .path(path)
                    .authority("localhost");
            headers.forEach((name, value) -> request.add(name.toLowerCase(Locale.ROOT), value));
            final RawHttp2Client.StreamResult result = client.headers(1, request, true);
            result.done.get(10, TimeUnit.SECONDS);
            final WebResponse response = http2Response(result);
            return new PreflightResponse(response.status(), response.headers());
        }
    }

    private record PreflightResponse(int status, Map<String, String> headers) {
        String header(final String name) {
            return headers.get(name);
        }
    }

    private static HelloReply reply(final String message) {
        return HelloReply.newBuilder().setMessage(message).build();
    }

    private static byte[] frame(final HelloRequest request) {
        return GrpcFramer.frame(GrpcFramer.UNCOMPRESSED_FLAG, Bytes.wrap(request.toByteArray()));
    }

    /** A parsed gRPC-Web response. */
    private record WebResponse(
            int status, Map<String, String> headers, byte[] body, List<byte[]> messages, Map<String, String> trailers) {

        static WebResponse parse(final int status, final Map<String, String> headers, final byte[] body) {
            byte[] data = body;
            if (headers.getOrDefault("content-type", "").startsWith(GRPC_WEB_TEXT)) {
                try (Base64ChunkDecoder decoder = new Base64ChunkDecoder()) {
                    data = decoder.decode(body, 0, body.length);
                }
            }
            final List<byte[]> messages = new ArrayList<>();
            final Map<String, String> trailers = new HashMap<>();
            int position = 0;
            while (position < data.length) {
                final int flags = data[position] & 0xFF;
                final int length = ByteBuffer.wrap(data, position + 1, 4).getInt();
                final byte[] payload = Arrays.copyOfRange(data, position + 5, position + 5 + length);
                position += 5 + length;
                if ((flags & GrpcFramer.TRAILERS_FLAG) != 0) {
                    assertThat(position).as("the trailer frame must be last").isEqualTo(data.length);
                    for (final String line : new String(payload, StandardCharsets.US_ASCII).split("\r\n")) {
                        final int colon = line.indexOf(':');
                        trailers.put(
                                line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                                line.substring(colon + 1).trim());
                    }
                } else {
                    assertThat(trailers)
                            .as("no message may follow the trailers")
                            .isEmpty();
                    messages.add(payload);
                }
            }
            return new WebResponse(status, headers, body, messages, trailers);
        }

        String header(final String name) {
            return headers.get(name);
        }

        int grpcStatus() {
            final String status =
                    headers.containsKey("grpc-status") ? header("grpc-status") : trailers.get("grpc-status");
            if (status == null) {
                throw new AssertionError("Response has no grpc-status");
            }
            return Integer.parseInt(status);
        }

        List<HelloReply> replies() throws Exception {
            final List<HelloReply> replies = new ArrayList<>();
            for (final byte[] message : messages) {
                replies.add(HelloReply.parseFrom(message));
            }
            return replies;
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // PbjGrpcWebServiceTest

    @Nested
    class Unary {
        @ParameterizedTest
        @EnumSource(Transport.class)
        void binaryMode(final Transport transport) throws Exception {
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()), transport, SAY_HELLO, GRPC_WEB_PROTO, frame(REQUEST), Map.of());

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.header("content-type")).isEqualTo(GRPC_WEB_PROTO);
            assertThat(response.replies()).containsExactly(reply("Hello PBJ"));
            assertThat(response.trailers()).containsEntry("grpc-status", "0");
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void textMode(final Transport transport) throws Exception {
            final byte[] body = Base64.getEncoder().encode(frame(REQUEST));
            final WebResponse response =
                    post(greeter(new GreeterServiceImpl()), transport, SAY_HELLO, GRPC_WEB_TEXT, body, Map.of());

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.header("content-type")).isEqualTo(GRPC_WEB_TEXT_PROTO);
            assertThat(response.replies()).containsExactly(reply("Hello PBJ"));
            assertThat(response.trailers()).containsEntry("grpc-status", "0");
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void binaryRequestCanAcceptTextResponse(final Transport transport) throws Exception {
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()),
                    transport,
                    SAY_HELLO,
                    GRPC_WEB_PROTO,
                    frame(REQUEST),
                    Map.of("accept", GRPC_WEB_TEXT));

            assertThat(response.header("content-type")).isEqualTo(GRPC_WEB_TEXT_PROTO);
            assertThat(response.replies()).containsExactly(reply("Hello PBJ"));
            assertThat(response.trailers()).containsEntry("grpc-status", "0");
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void textRequestCanAcceptBinaryResponse(final Transport transport) throws Exception {
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()),
                    transport,
                    SAY_HELLO,
                    GRPC_WEB_TEXT,
                    Base64.getEncoder().encode(frame(REQUEST)),
                    Map.of("accept", GRPC_WEB_PROTO));

            assertThat(response.header("content-type")).isEqualTo(GRPC_WEB_PROTO);
            assertThat(response.replies()).containsExactly(reply("Hello PBJ"));
            assertThat(response.trailers()).containsEntry("grpc-status", "0");
        }

        @Test
        void acceptQualityChoosesPreferredResponseEncoding() throws Exception {
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()),
                    Transport.HTTP_1_1,
                    SAY_HELLO,
                    GRPC_WEB_PROTO,
                    frame(REQUEST),
                    Map.of("accept", GRPC_WEB_PROTO + ";q=0.2, " + GRPC_WEB_TEXT + ";q=0.9"));

            assertThat(response.header("content-type")).isEqualTo(GRPC_WEB_TEXT_PROTO);
            assertThat(response.replies()).containsExactly(reply("Hello PBJ"));
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void unsupportedAcceptIsRejected(final Transport transport) throws Exception {
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()),
                    transport,
                    SAY_HELLO,
                    GRPC_WEB_PROTO,
                    frame(REQUEST),
                    Map.of("accept", "application/json"));

            assertThat(response.status()).isEqualTo(406);
            assertThat(response.header("grpc-status")).isEqualTo("" + GrpcStatus.INVALID_ARGUMENT.ordinal());
        }

        @Test
        void bareContentTypeIsTreatedAsProtobuf() throws Exception {
            final AtomicReference<ServiceInterface.RequestOptions> options = new AtomicReference<>();
            final GreeterServiceImpl service = new GreeterServiceImpl() {
                @Override
                @NonNull
                public Pipeline<? super Bytes> open(
                        @NonNull final Method method,
                        @NonNull final RequestOptions opts,
                        @NonNull final Pipeline<? super Bytes> replies) {
                    options.set(opts);
                    return super.open(method, opts, replies);
                }
            };

            final WebResponse response = post(
                    greeter(service),
                    Transport.HTTP_1_1,
                    SAY_HELLO,
                    GRPC_WEB,
                    frame(REQUEST),
                    Map.of("x-custom", "custom-value"));

            assertThat(response.header("content-type")).isEqualTo(GRPC_WEB_PROTO);
            assertThat(response.replies()).containsExactly(reply("Hello PBJ"));
            assertThat(options.get().contentType()).isEqualTo(GRPC_WEB_PROTO);
            assertThat(options.get().isProtobuf()).isTrue();
            assertThat(options.get().maxMessageSizeBytes()).isEqualTo(MAX_MESSAGE_SIZE);
            assertThat(options.get().metadata()).containsEntry("x-custom", "custom-value");
        }

        @Test
        void jsonMode() throws Exception {
            final byte[] json = JsonFormat.printer().print(REQUEST).getBytes(StandardCharsets.UTF_8);
            final byte[] body = GrpcFramer.frame(GrpcFramer.UNCOMPRESSED_FLAG, Bytes.wrap(json));
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()),
                    Transport.HTTP_1_1,
                    SAY_HELLO,
                    "application/grpc-web+json",
                    body,
                    Map.of());

            assertThat(response.header("content-type")).isEqualTo("application/grpc-web+json");
            assertThat(response.messages()).hasSize(1);
            final HelloReply.Builder builder = HelloReply.newBuilder();
            JsonFormat.parser().merge(new String(response.messages().getFirst(), StandardCharsets.UTF_8), builder);
            assertThat(builder.build()).isEqualTo(reply("Hello PBJ"));
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void compressedRequest(final Transport transport) throws Exception {
            final byte[] body = GrpcFramer.frameMessage(Bytes.wrap(REQUEST.toByteArray()), "gzip");
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()),
                    transport,
                    SAY_HELLO,
                    GRPC_WEB_PROTO,
                    body,
                    Map.of("grpc-encoding", "gzip"));

            assertThat(response.replies()).containsExactly(reply("Hello PBJ"));
            assertThat(response.trailers()).containsEntry("grpc-status", "0");
        }

        @Test
        void metricsUseTheGrpcWebTransport() throws Exception {
            final RecordingMetrics metrics = new RecordingMetrics();
            final PbjNettyServer server =
                    start(new GreeterServiceImpl(), _ -> {}, _ -> {}, builder -> builder.metrics(metrics));

            assertThat(post(server, Transport.HTTP_1_1, SAY_HELLO, GRPC_WEB_PROTO, frame(REQUEST), Map.of())
                            .grpcStatus())
                    .isZero();

            Await.until(
                    Duration.ofSeconds(5),
                    () -> metrics.count("callCompleted:grpc-web:greeter.Greeter/sayHello:OK") == 1);
            assertThat(metrics.events)
                    .contains(
                            "callStarted:grpc-web:greeter.Greeter/sayHello",
                            "messageReceived:grpc-web:greeter.Greeter/sayHello",
                            "messageSent:grpc-web:greeter.Greeter/sayHello");
        }
    }

    @Nested
    class ServerStreaming {
        @ParameterizedTest
        @EnumSource(Transport.class)
        void streamsEveryReplyThenTheTrailers(final Transport transport) throws Exception {
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()),
                    transport,
                    STREAM_REPLY,
                    GRPC_WEB_PROTO,
                    frame(REQUEST),
                    Map.of());

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.replies()).hasSize(10).containsOnly(reply("Hello!"));
            assertThat(response.trailers()).containsEntry("grpc-status", "0");
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void textModeEncodesEachFrame(final Transport transport) throws Exception {
            final byte[] body = Base64.getEncoder().encode(frame(REQUEST));
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()), transport, STREAM_REPLY, GRPC_WEB_TEXT_PROTO, body, Map.of());

            assertThat(response.replies()).hasSize(10).containsOnly(reply("Hello!"));
            assertThat(response.trailers()).containsEntry("grpc-status", "0");
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void errorAfterRepliesGoesInTheTrailerFrame(final Transport transport) throws Exception {
            final GreeterServiceImpl service = new GreeterServiceImpl() {
                @Override
                public void sayHelloStreamReply(HelloRequest request, Pipeline<? super HelloReply> replies) {
                    replies.onNext(reply("one"));
                    replies.onNext(reply("two"));
                    replies.onError(new GrpcException(GrpcStatus.ABORTED, "stream broke"));
                }
            };

            final WebResponse response =
                    post(greeter(service), transport, STREAM_REPLY, GRPC_WEB_PROTO, frame(REQUEST), Map.of());

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.replies()).containsExactly(reply("one"), reply("two"));
            assertThat(response.trailers())
                    .containsEntry("grpc-status", "" + GrpcStatus.ABORTED.ordinal())
                    .containsEntry("grpc-message", "stream%20broke");
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void repliesFromAnotherThreadAreWritten(final Transport transport) throws Exception {
            final GreeterServiceImpl service = new GreeterServiceImpl() {
                @Override
                public void sayHelloStreamReply(HelloRequest request, Pipeline<? super HelloReply> replies) {
                    Thread.ofVirtual().start(() -> {
                        for (int i = 0; i < 5; i++) {
                            replies.onNext(reply("async " + i));
                        }
                        replies.onComplete();
                    });
                }
            };

            final WebResponse response =
                    post(greeter(service), transport, STREAM_REPLY, GRPC_WEB_PROTO, frame(REQUEST), Map.of());

            assertThat(response.replies()).hasSize(5).first().isEqualTo(reply("async 0"));
            assertThat(response.trailers()).containsEntry("grpc-status", "0");
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void directCallbacksRunOnTheEventLoop(final Transport transport) throws Exception {
            final AtomicReference<String> thread = new AtomicReference<>();
            final GreeterServiceImpl service = new GreeterServiceImpl() {
                @Override
                public void sayHelloStreamReply(HelloRequest request, Pipeline<? super HelloReply> replies) {
                    thread.set(Thread.currentThread().getName());
                    super.sayHelloStreamReply(request, replies);
                }
            };
            final PbjNettyServer server =
                    start(service, _ -> {}, listener -> listener.callbackMode(CallbackMode.DIRECT));

            final WebResponse response =
                    post(server, transport, STREAM_REPLY, GRPC_WEB_PROTO, frame(REQUEST), Map.of());

            assertThat(response.replies()).hasSize(10);
            assertThat(response.trailers()).containsEntry("grpc-status", "0");
            assertThat(thread.get()).startsWith("pbj-netty-worker");
        }
    }

    @Nested
    class Errors {
        @ParameterizedTest
        @EnumSource(Transport.class)
        void errorBeforeAnyReplyIsTrailersOnly(final Transport transport) throws Exception {
            final GreeterServiceImpl service = new GreeterServiceImpl();
            service.errorToThrow = GrpcStatus.PERMISSION_DENIED;

            final WebResponse response =
                    post(greeter(service), transport, SAY_HELLO, GRPC_WEB_PROTO, frame(REQUEST), Map.of());

            assertThat(response.status()).isEqualTo(200);
            assertThat(response.header("grpc-status")).isEqualTo("" + GrpcStatus.PERMISSION_DENIED.ordinal());
            assertThat(response.body()).isEmpty();
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void clientStreamingIsUnimplemented(final Transport transport) throws Exception {
            final PbjNettyServer server = greeter(new GreeterServiceImpl());
            for (final String path : List.of(STREAM_REQUEST, STREAM_BIDI)) {
                final WebResponse response = post(server, transport, path, GRPC_WEB_PROTO, frame(REQUEST), Map.of());

                assertThat(response.status()).isEqualTo(200);
                assertThat(response.header("grpc-status")).isEqualTo("" + GrpcStatus.UNIMPLEMENTED.ordinal());
                assertThat(response.body()).isEmpty();
            }
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void unknownMethodIsNotFoundAsOnHelidon(final Transport transport) throws Exception {
            // Helidon serves gRPC-Web through its HTTP routing, which answers an unknown path 404.
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()),
                    transport,
                    "/greeter.Greeter/noSuchMethod",
                    GRPC_WEB_PROTO,
                    frame(REQUEST),
                    Map.of("origin", ALLOWED_ORIGIN));

            assertThat(response.status()).isEqualTo(404);
            assertThat(response.header("content-type")).startsWith("text/plain");
            assertThat(response.header("grpc-status")).isNull();
            assertThat(response.header("access-control-allow-origin")).isNull();
        }

        @Test
        void unsupportedContentTypeIs415() throws Exception {
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()),
                    Transport.HTTP_1_1,
                    SAY_HELLO,
                    "application/json",
                    frame(REQUEST),
                    Map.of());

            assertThat(response.status()).isEqualTo(415);
            assertThat(response.header("grpc-status")).isEqualTo("" + GrpcStatus.INVALID_ARGUMENT.ordinal());
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void unsupportedGrpcWebContentTypeIs415(final Transport transport) throws Exception {
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()),
                    transport,
                    SAY_HELLO,
                    "application/grpc-web+thrift",
                    frame(REQUEST),
                    Map.of());

            assertThat(response.status()).isEqualTo(415);
            assertThat(response.header("grpc-status")).isEqualTo("" + GrpcStatus.INVALID_ARGUMENT.ordinal());
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void messageLargerThanTheMaximumIsRejected(final Transport transport) throws Exception {
            final HelloRequest large = HelloRequest.newBuilder()
                    .setName("x".repeat(MAX_MESSAGE_SIZE))
                    .build();
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()), transport, SAY_HELLO, GRPC_WEB_PROTO, frame(large), Map.of());

            assertThat(response.header("grpc-status")).isEqualTo("" + GrpcStatus.INVALID_ARGUMENT.ordinal());
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void invalidBase64IsRejected(final Transport transport) throws Exception {
            final byte[] body = "not*base64".getBytes(StandardCharsets.US_ASCII);
            final WebResponse response =
                    post(greeter(new GreeterServiceImpl()), transport, SAY_HELLO, GRPC_WEB_TEXT, body, Map.of());

            assertThat(response.header("grpc-status")).isEqualTo("" + GrpcStatus.INVALID_ARGUMENT.ordinal());
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void deadlineExceeded(final Transport transport) throws Exception {
            final GreeterServiceImpl service = new GreeterServiceImpl() {
                @Override
                public void sayHelloStreamReply(HelloRequest request, Pipeline<? super HelloReply> replies) {
                    // Never reply, never complete
                }
            };

            final long start = System.nanoTime();
            final WebResponse response = post(
                    greeter(service),
                    transport,
                    STREAM_REPLY,
                    GRPC_WEB_PROTO,
                    frame(REQUEST),
                    Map.of("grpc-timeout", "200m"));

            assertThat(response.header("grpc-status")).isEqualTo("" + GrpcStatus.DEADLINE_EXCEEDED.ordinal());
            assertThat(System.nanoTime() - start).isLessThan(10_000_000_000L);
        }
    }

    @Nested
    class Cors {
        @ParameterizedTest
        @ValueSource(
                strings = {
                    "https://allowed.exampl",
                    "https://allowed.example.evil.test",
                    "http://allowed.example",
                    "https://allowed.example:8443",
                    "https://allowed.example/path"
                })
        void lookalikeOriginsDoNotMatchTheAllowlist(final String origin) throws Exception {
            final PreflightResponse response = preflight(
                    greeter(new GreeterServiceImpl()),
                    Transport.HTTP_1_1,
                    SAY_HELLO,
                    Map.of("origin", origin, "Access-Control-Request-Method", "POST"));

            assertThat(response.status()).isEqualTo(403);
            assertThat(response.header("access-control-allow-origin")).isNull();
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void preflightFromAnAllowedOrigin(final Transport transport) throws Exception {
            final PreflightResponse response = preflight(
                    greeter(new GreeterServiceImpl()),
                    transport,
                    SAY_HELLO,
                    Map.of(
                            "Origin",
                            ALLOWED_ORIGIN,
                            "Access-Control-Request-Method",
                            "POST",
                            "Access-Control-Request-Headers",
                            "content-type,x-grpc-web"));

            assertThat(response.status()).isEqualTo(204);
            assertThat(response.header("access-control-allow-origin")).isEqualTo(ALLOWED_ORIGIN);
            assertThat(response.header("access-control-allow-methods")).isEqualTo("POST, OPTIONS");
            assertThat(response.header("access-control-allow-headers"))
                    .isEqualTo("content-type, x-grpc-web, x-user-agent, grpc-timeout, x-custom");
            assertThat(response.header("access-control-max-age")).isNotNull();
            assertThat(response.header("vary")).isEqualTo("Origin");
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void preflightFromAnotherOriginIsForbidden(final Transport transport) throws Exception {
            final PreflightResponse response = preflight(
                    greeter(new GreeterServiceImpl()),
                    transport,
                    SAY_HELLO,
                    Map.of("Origin", OTHER_ORIGIN, "Access-Control-Request-Method", "POST"));

            assertThat(response.status()).isEqualTo(403);
            assertThat(response.header("access-control-allow-origin")).isNull();
            assertThat(response.header("vary")).isEqualTo("Origin");
        }

        @Test
        void preflightOfAnUnknownPathIsNotFound() throws Exception {
            final PreflightResponse response = preflight(
                    greeter(new GreeterServiceImpl()),
                    Transport.HTTP_1_1,
                    "/no/such/path",
                    Map.of("Origin", ALLOWED_ORIGIN, "Access-Control-Request-Method", "POST"));

            assertThat(response.status()).isEqualTo(404);
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void callFromAnAllowedOriginExposesTheStatusHeaders(final Transport transport) throws Exception {
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()),
                    transport,
                    SAY_HELLO,
                    GRPC_WEB_PROTO,
                    frame(REQUEST),
                    Map.of("origin", ALLOWED_ORIGIN));

            assertThat(response.header("access-control-allow-origin")).isEqualTo(ALLOWED_ORIGIN);
            assertThat(response.header("access-control-expose-headers")).isEqualTo("grpc-status, grpc-message");
            assertThat(response.header("vary")).isEqualTo("Origin");
            assertThat(response.replies()).containsExactly(reply("Hello PBJ"));
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void callFromAnotherOriginGetsNoCorsHeaders(final Transport transport) throws Exception {
            final WebResponse response = post(
                    greeter(new GreeterServiceImpl()),
                    transport,
                    SAY_HELLO,
                    GRPC_WEB_PROTO,
                    frame(REQUEST),
                    Map.of("origin", OTHER_ORIGIN));

            assertThat(response.header("access-control-allow-origin")).isNull();
            assertThat(response.header("vary")).isEqualTo("Origin");
        }
    }

    @Nested
    class SharedPort {
        @Test
        void nativeGrpcStillWorks() throws Exception {
            final PbjNettyServer server = greeter(new GreeterServiceImpl());
            final ManagedChannel channel = servers.channel(server);
            assertThat(GreeterGrpc.newBlockingStub(channel).sayHello(REQUEST)).isEqualTo(reply("Hello PBJ"));
        }

        @Test
        void otherHttp2PostsAreStillClaimedByNativeGrpc() throws Exception {
            final PbjNettyServer server = greeter(new GreeterServiceImpl());
            try (RawHttp2Client client = new RawHttp2Client(port(server))) {
                final RawHttp2Client.StreamResult result =
                        client.headers(1, RawHttp2Client.grpcHeaders(SAY_HELLO, "application/grpc+proto"), false);
                client.data(1, frame(REQUEST), true);
                result.done.get(10, TimeUnit.SECONDS);
                assertThat(result.headers.getFirst().status().toString()).isEqualTo("200");
                assertThat(result.headers.getFirst().get("content-type").toString())
                        .isEqualTo("application/grpc+proto");
                assertThat(result.last().get("grpc-status").toString()).isEqualTo("0");
            }
        }

        @Test
        void plainRoutesStillWork() throws Exception {
            final PbjNettyServer server = greeter(new GreeterServiceImpl());
            final HttpResponse<String> response = http1.send(
                    HttpRequest.newBuilder(uri(server, "/healthz/livez")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("OK");
            // A GET of a gRPC method path is still not found.
            assertThat(http1.send(
                                    HttpRequest.newBuilder(uri(server, SAY_HELLO))
                                            .GET()
                                            .build(),
                                    HttpResponse.BodyHandlers.discarding())
                            .statusCode())
                    .isEqualTo(404);
        }

        @Test
        void nativeGrpcOverHttp1StillNeedsHttp2() throws Exception {
            final PbjNettyServer server = greeter(new GreeterServiceImpl());
            final HttpResponse<byte[]> response = http1.send(
                    request(server, SAY_HELLO, "application/grpc", frame(REQUEST), Map.of()),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.statusCode()).isEqualTo(505);
        }

        @Test
        void callsOnOneKeepAliveConnectionAreAnsweredInOrder() throws Exception {
            final PbjNettyServer server = greeter(new GreeterServiceImpl());
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port(server))) {
                socket.setSoTimeout(5_000);
                final OutputStream out = socket.getOutputStream();
                final byte[] body = frame(REQUEST);
                final String head = "POST " + SAY_HELLO + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: "
                        + GRPC_WEB_PROTO + "\r\nContent-Length: " + body.length + "\r\n\r\n";
                // Two pipelined calls, then a route request, in one write.
                final java.io.ByteArrayOutputStream requests = new java.io.ByteArrayOutputStream();
                for (int i = 0; i < 2; i++) {
                    requests.writeBytes(head.getBytes(StandardCharsets.US_ASCII));
                    requests.writeBytes(body);
                }
                requests.writeBytes("GET /healthz/livez HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                out.write(requests.toByteArray());
                out.flush();
                final String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                assertThat(response.split("HTTP/1.1 200", -1)).hasSize(4);
                assertThat(response).endsWith("OK");
            }
        }

        @Test
        void callOverH2cUpgrade() throws Exception {
            final PbjNettyServer server = greeter(new GreeterServiceImpl());
            final byte[] request = RawHttp2Client.h2cUpgradeRequest(
                    "POST", SAY_HELLO, "Content-Type: " + GRPC_WEB_PROTO + "\r\n", frame(REQUEST));
            try (RawHttp2Client client = new RawHttp2Client(port(server), request)) {
                assertThat(client.upgradeResponse().get(5, TimeUnit.SECONDS)).startsWith("HTTP/1.1 101");
                final RawHttp2Client.StreamResult result = client.stream(1);
                result.done.get(10, TimeUnit.SECONDS);
                final WebResponse response = http2Response(result);
                assertThat(response.replies()).containsExactly(reply("Hello PBJ"));
                assertThat(response.grpcStatus()).isZero();
            }
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // HTTP/1.1 request bodies that arrive after the call starts

    /** Read from a socket until the text read so far contains {@code expected}. */
    private static String readUntil(final InputStream in, final String expected) throws IOException {
        final StringBuilder read = new StringBuilder();
        final byte[] buffer = new byte[1024];
        while (!read.toString().contains(expected)) {
            final int count = in.read(buffer);
            if (count < 0) {
                break;
            }
            read.append(new String(buffer, 0, count, StandardCharsets.ISO_8859_1));
        }
        return read.toString();
    }

    @Nested
    class Http1Bodies {
        private static final String LIVEZ = "GET /healthz/livez HTTP/1.1\r\nHost: localhost\r\n\r\n";

        private PbjNettyServer server() {
            return start(
                    echoService(),
                    web -> web.defaultTimeout(Duration.ofSeconds(30)),
                    listener -> listener.httpRoute("/healthz/livez", _ -> HttpRouteResponse.ok("OK")));
        }

        private static String webHead(final String contentType, final String extraHeaders) {
            return "POST " + TEST_PATH + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: " + contentType
                    + "\r\nContent-Length: " + EMPTY_MESSAGE.length + "\r\nConnection: close\r\n" + extraHeaders
                    + "\r\n";
        }

        @Test
        void queuedCallReadsABodySentAfterTheRequestAheadIsAnswered() throws Exception {
            final PbjNettyServer server = server();
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port(server))) {
                socket.setSoTimeout(5_000);
                final OutputStream out = socket.getOutputStream();
                // The call's head is read while the route request ahead of it is answered, so it is queued.
                out.write((LIVEZ + webHead(GRPC_WEB_PROTO, "")).getBytes(StandardCharsets.US_ASCII));
                out.flush();
                final InputStream in = socket.getInputStream();
                final String first = readUntil(in, "OK");
                assertThat(first).startsWith("HTTP/1.1 200");
                // Only now send the call's body, in a separate write.
                out.write(EMPTY_MESSAGE);
                out.flush();
                final String rest = first + new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
                assertThat(rest.split("HTTP/1.1 200", -1)).hasSize(3);
                assertThat(rest).contains("grpc-status: 0");
            }
        }

        @Test
        void queuedCallWithExpectContinueIsInvitedToSendItsBody() throws Exception {
            final PbjNettyServer server = server();
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port(server))) {
                socket.setSoTimeout(5_000);
                final OutputStream out = socket.getOutputStream();
                out.write((LIVEZ + webHead(GRPC_WEB_PROTO, "Expect: 100-continue\r\n"))
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                final InputStream in = socket.getInputStream();
                final String head = readUntil(in, "HTTP/1.1 100 Continue\r\n\r\n");
                assertThat(head).startsWith("HTTP/1.1 200").contains("HTTP/1.1 100 Continue");
                out.write(EMPTY_MESSAGE);
                out.flush();
                final String rest = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
                assertThat(rest).startsWith("HTTP/1.1 200").contains("grpc-status: 0");
            }
        }

        @Test
        void rejectedCallIsNotInvitedToSendItsBody() throws Exception {
            final PbjNettyServer server = server();
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port(server))) {
                socket.setSoTimeout(5_000);
                socket.getOutputStream()
                        .write(webHead("application/grpc-web+xml", "Expect: 100-continue\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                final String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                assertThat(response).startsWith("HTTP/1.1 415").doesNotContain("100 Continue");
            }
        }

        @Test
        void callOverAdmissionIsNotInvitedToSendItsBody() throws Exception {
            final CountDownLatch release = new CountDownLatch(1);
            final TestService service = new TestService(ServiceInterface.MethodType.UNARY, (bytes, replies) -> {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                replies.onNext(bytes);
                replies.onComplete();
            });
            final PbjNettyServer server = start(service, web -> web.maxConcurrentCalls(1));
            try (Socket holder = new Socket(InetAddress.getLoopbackAddress(), port(server));
                    Socket socket = new Socket(InetAddress.getLoopbackAddress(), port(server))) {
                holder.getOutputStream().write(webHead(GRPC_WEB_PROTO, "").getBytes(StandardCharsets.US_ASCII));
                holder.getOutputStream().write(EMPTY_MESSAGE);
                holder.getOutputStream().flush();
                Await.until(Duration.ofSeconds(5), () -> service.calls.get() == 1);
                socket.setSoTimeout(5_000);
                socket.getOutputStream()
                        .write(webHead(GRPC_WEB_PROTO, "Expect: 100-continue\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                final String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                assertThat(response)
                        .startsWith("HTTP/1.1 200")
                        .doesNotContain("100 Continue")
                        .contains("grpc-status: " + GrpcStatus.RESOURCE_EXHAUSTED.ordinal());
            } finally {
                release.countDown();
            }
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // PbjGrpcWebServiceHardeningTest

    /** A one-method service whose request pipeline hands each message to a handler. */
    private static final class TestService implements ServiceInterface {
        private final MethodType type;
        private final BiConsumer<Bytes, Pipeline<? super Bytes>> handler;
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicReference<RequestOptions> options = new AtomicReference<>();
        private final CountDownLatch failed = new CountDownLatch(1);
        private volatile Consumer<Throwable> onError = _ -> {};

        private TestService(final MethodType type, final BiConsumer<Bytes, Pipeline<? super Bytes>> handler) {
            this.type = type;
            this.handler = handler;
        }

        @Override
        @NonNull
        public String serviceName() {
            return "Test";
        }

        @Override
        @NonNull
        public String fullName() {
            return "web.Test";
        }

        @Override
        @NonNull
        public List<Method> methods() {
            return List.of(method(type));
        }

        @Override
        @NonNull
        public Pipeline<? super Bytes> open(
                @NonNull final Method method,
                @NonNull final RequestOptions opts,
                @NonNull final Pipeline<? super Bytes> replies) {
            options.set(opts);
            return new Pipeline<Bytes>() {
                @Override
                public void onSubscribe(final Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(final Bytes bytes) {
                    calls.incrementAndGet();
                    handler.accept(bytes, replies);
                }

                @Override
                public void onError(final Throwable error) {
                    onError.accept(error);
                    failed.countDown();
                }

                @Override
                public void onComplete() {}
            };
        }
    }

    private static ServiceInterface.Method method(final ServiceInterface.MethodType type) {
        return new ServiceInterface.Method() {
            @Override
            @NonNull
            public String name() {
                return "Call";
            }

            @Override
            @NonNull
            public ServiceInterface.MethodType type() {
                return type;
            }
        };
    }

    private static TestService echoService() {
        return new TestService(ServiceInterface.MethodType.UNARY, (bytes, replies) -> {
            replies.onNext(bytes);
            replies.onComplete();
        });
    }

    static Stream<Arguments> malformedRequests() {
        return Arrays.stream(Transport.values()).flatMap(transport -> Stream.of(
                        ServiceInterface.MethodType.UNARY,
                        ServiceInterface.MethodType.SERVER_STREAMING,
                        ServiceInterface.MethodType.UNKNOWN)
                .flatMap(type -> Stream.of(
                                new byte[0],
                                new byte[] {0},
                                new byte[] {0, 0, 0, 0, 3, 1},
                                new byte[10],
                                new byte[5000],
                                new byte[] {0, 0, 0, 0, 0, 0})
                        .map(body -> Arguments.of(transport, type, body))));
    }

    @Nested
    class Hardening {
        @ParameterizedTest
        @MethodSource("com.hedera.pbj.grpc.netty.NettyGrpcWebTest#malformedRequests")
        void rejectsMissingTruncatedAndMultipleMessagesBeforeDispatch(
                final Transport transport, final ServiceInterface.MethodType type, final byte[] body) throws Exception {
            final TestService service = new TestService(type, (_, replies) -> replies.onComplete());
            final PbjNettyServer server = start(service, _ -> {});

            final WebResponse response = post(server, transport, TEST_PATH, GRPC_WEB_PROTO, body, Map.of());

            assertThat(response.grpcStatus()).isEqualTo(GrpcStatus.INVALID_ARGUMENT.ordinal());
            assertThat(service.calls).hasValue(0);
            assertThat(service.failed.await(2, TimeUnit.SECONDS)).isTrue();
        }

        @Test
        void rejectsDuplicateMessagesBeforeClosingAnUnreadStalledBody() throws Exception {
            final TestService service = echoService();
            final PbjNettyServer server = start(service, _ -> {});
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port(server))) {
                socket.setSoTimeout(2000);
                socket.getOutputStream()
                        .write(("POST " + TEST_PATH + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: " + GRPC_WEB_PROTO
                                        + "\r\nContent-Length: 1000\r\n\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().write(new byte[10]);
                socket.getOutputStream().flush();
                final String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                assertThat(response).contains("grpc-status: 3\r\n");
                assertThat(service.calls).hasValue(0);
            }
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void acceptsExactlyOneEmptyMessage(final Transport transport) throws Exception {
            final TestService service = echoService();
            final PbjNettyServer server = start(service, _ -> {});

            assertThat(post(server, transport, TEST_PATH, GRPC_WEB_PROTO, EMPTY_MESSAGE, Map.of())
                            .grpcStatus())
                    .isZero();
            assertThat(service.calls).hasValue(1);
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void errorThrownByTheRequestPipelineEndsTheCallAtOnce(final Transport transport) throws Exception {
            final TestService service = new TestService(ServiceInterface.MethodType.UNARY, (_, _) -> {
                throw new AssertionError("request handler failed");
            });
            final AtomicReference<Throwable> reported = new AtomicReference<>();
            service.onError = reported::set;
            final PbjNettyServer server = start(service, web -> web.defaultTimeout(Duration.ofSeconds(30)));

            final long start = System.nanoTime();
            final WebResponse response = post(server, transport, TEST_PATH, GRPC_WEB_PROTO, EMPTY_MESSAGE, Map.of());

            // As on Helidon: INTERNAL at once, not DEADLINE_EXCEEDED when the call's lifetime ends.
            assertThat(response.grpcStatus()).isEqualTo(GrpcStatus.INTERNAL.ordinal());
            assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(5));
            assertThat(service.failed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(reported.get()).isInstanceOf(AssertionError.class);
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "99999999H", "invalid"})
        void serverTimeoutBoundsMissingOversizedAndInvalidClientTimeouts(final String timeout) throws Exception {
            final TestService service = new TestService(ServiceInterface.MethodType.SERVER_STREAMING, (_, _) -> {});
            final PbjNettyServer server = start(
                    service, web -> web.defaultTimeout(Duration.ofMillis(100)).maxTimeout(Duration.ofMillis(150)));
            final Map<String, String> headers = timeout.isEmpty() ? Map.of() : Map.of("grpc-timeout", timeout);

            final long start = System.nanoTime();
            assertThat(post(server, Transport.HTTP_1_1, TEST_PATH, GRPC_WEB_PROTO, EMPTY_MESSAGE, headers)
                            .grpcStatus())
                    .isEqualTo(GrpcStatus.DEADLINE_EXCEEDED.ordinal());
            assertThat(System.nanoTime() - start).isLessThan(TimeUnit.SECONDS.toNanos(2));
            assertThat(service.failed.await(2, TimeUnit.SECONDS)).isTrue();
        }

        @Test
        void cancelledWorkerKeepsAdmissionUntilItsCallbackReturnsAndErrorIsSerialized() throws Exception {
            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final AtomicBoolean active = new AtomicBoolean();
            final AtomicBoolean overlap = new AtomicBoolean();
            final AtomicBoolean echo = new AtomicBoolean();
            final TestService service = new TestService(ServiceInterface.MethodType.UNARY, (_, replies) -> {
                if (echo.get()) {
                    replies.onComplete();
                    return;
                }
                active.set(true);
                entered.countDown();
                try {
                    while (release.getCount() != 0) {
                        try {
                            release.await();
                        } catch (final InterruptedException ignored) {
                            // Simulate an application that does not cooperate with interruption.
                        }
                    }
                } finally {
                    active.set(false);
                }
            });
            service.onError = _ -> overlap.set(active.get());
            final PbjNettyServer server = start(service, web -> web.maxConcurrentCalls(1)
                    .defaultTimeout(Duration.ofMillis(150))
                    .maxTimeout(Duration.ofMillis(150)));
            try {
                final CompletableFuture<HttpResponse<byte[]>> first = http1.sendAsync(
                        request(server, TEST_PATH, GRPC_WEB_PROTO, EMPTY_MESSAGE, Map.of()),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                final HttpResponse<byte[]> firstResponse = first.get(3, TimeUnit.SECONDS);
                assertThat(firstResponse.headers().firstValue("grpc-status"))
                        .hasValue("" + GrpcStatus.DEADLINE_EXCEEDED.ordinal());
                assertThat(post(server, Transport.HTTP_1_1, TEST_PATH, GRPC_WEB_PROTO, EMPTY_MESSAGE, Map.of())
                                .grpcStatus())
                        .isEqualTo(GrpcStatus.RESOURCE_EXHAUSTED.ordinal());
                assertThat(post(server, Transport.HTTP_2, TEST_PATH, GRPC_WEB_PROTO, EMPTY_MESSAGE, Map.of())
                                .grpcStatus())
                        .isEqualTo(GrpcStatus.RESOURCE_EXHAUSTED.ordinal());
                assertThat(service.failed.getCount()).isEqualTo(1);
                assertThat(overlap).isFalse();
            } finally {
                echo.set(true);
                release.countDown();
            }
            assertThat(service.failed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(overlap).isFalse();
            WebResponse next = null;
            for (int attempt = 0; attempt < 30; attempt++) {
                next = post(server, Transport.HTTP_1_1, TEST_PATH, GRPC_WEB_PROTO, EMPTY_MESSAGE, Map.of());
                if (next.grpcStatus() == 0) {
                    break;
                }
                Thread.sleep(10);
            }
            assertThat(next.grpcStatus()).isZero();
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void cookiesRequireOptInAndTransportHeadersAreExcluded(final boolean cookies) throws Exception {
            final TestService service = echoService();
            final PbjNettyServer server = start(service, web -> web.forwardCookies(cookies));
            for (final Transport transport : Transport.values()) {
                assertThat(post(
                                        server,
                                        transport,
                                        TEST_PATH,
                                        GRPC_WEB_PROTO,
                                        EMPTY_MESSAGE,
                                        Map.of(
                                                "cookie",
                                                "session=example",
                                                "authorization",
                                                "Bearer example",
                                                "origin",
                                                "https://example.test",
                                                "x-custom",
                                                "custom-value"))
                                .grpcStatus())
                        .isZero();
                final Map<String, String> metadata = service.options.get().metadata();
                assertThat(metadata)
                        .containsEntry("authorization", "Bearer example")
                        .containsEntry("x-custom", "custom-value");
                assertThat(metadata)
                        .doesNotContainKeys(
                                "host", "origin", "content-type", "content-length", "connection", "x-grpc-web");
                assertThat(metadata.keySet()).noneMatch(name -> name.startsWith(":"));
                if (cookies) {
                    assertThat(metadata).containsEntry("cookie", "session=example");
                } else {
                    assertThat(metadata).doesNotContainKey("cookie");
                }
            }
        }

        @ParameterizedTest
        @ValueSource(
                strings = {
                    "null",
                    "https://example.test/",
                    "https://example.test/path",
                    "https://user@example.test",
                    "https://example.test?q=1",
                    "https://example.test#fragment",
                    "file:///example",
                    "https://example.test:99999"
                })
        void invalidOrOpaqueOriginsFailAtConfiguration(final String origin) {
            assertThatThrownBy(() -> PbjGrpcWebConfig.builder().allowedOrigins(origin))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void originConfigurationNormalizesCaseAndDefaultPortsAndVariesRejectedResponses() throws Exception {
            final PbjNettyServer server = start(echoService(), web -> web.allowedOrigins("HTTPS://EXAMPLE.TEST:443"));
            final WebResponse allowed = post(
                    server,
                    Transport.HTTP_1_1,
                    TEST_PATH,
                    GRPC_WEB_PROTO,
                    EMPTY_MESSAGE,
                    Map.of("origin", "https://example.test"));
            assertThat(allowed.header("access-control-allow-origin")).isEqualTo("https://example.test");
            final WebResponse rejected = post(
                    server,
                    Transport.HTTP_1_1,
                    TEST_PATH,
                    GRPC_WEB_PROTO,
                    EMPTY_MESSAGE,
                    Map.of("origin", "https://other.test"));
            assertThat(rejected.header("access-control-allow-origin")).isNull();
            assertThat(rejected.header("vary")).isEqualTo("Origin");
            final PreflightResponse preflight =
                    preflight(server, Transport.HTTP_1_1, TEST_PATH, Map.of("origin", "https://other.test"));
            assertThat(preflight.status()).isEqualTo(403);
            assertThat(preflight.header("vary")).isEqualTo("Origin");
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void wildcardPreflightDoesNotEnableCredentials(final Transport transport) throws Exception {
            final PbjNettyServer server = start(echoService(), web -> web.allowedOrigins("*"));
            final PreflightResponse response =
                    preflight(server, transport, TEST_PATH, Map.of("origin", "https://example.test"));
            assertThat(response.status()).isEqualTo(204);
            assertThat(response.header("access-control-allow-origin")).isEqualTo("*");
            assertThat(response.header("access-control-allow-credentials")).isNull();
            assertThat(response.header("vary")).isNull();
        }

        static Stream<Arguments> compressedRequests() {
            return Arrays.stream(Transport.values())
                    .flatMap(transport -> Stream.of("gzip", "zstd").map(encoding -> Arguments.of(transport, encoding)));
        }

        @ParameterizedTest
        @MethodSource("compressedRequests")
        void webOnlyServerSupportsCompressionAndEnforcesExpandedLimit(final Transport transport, final String encoding)
                throws Exception {
            final TestService service = echoService();
            final PbjNettyServer server = start(service, _ -> {}, listener -> listener.maxMessageSizeBytes(2000));
            final byte[] small = GrpcFramer.frameMessage(Bytes.wrap("hello"), encoding);
            assertThat(post(server, transport, TEST_PATH, GRPC_WEB_PROTO, small, Map.of("grpc-encoding", encoding))
                            .grpcStatus())
                    .isZero();
            final byte[] bomb = GrpcFramer.frameMessage(Bytes.wrap(new byte[1024 * 1024]), encoding);
            assertThat(bomb.length).isLessThan(2000);
            assertThat(post(server, transport, TEST_PATH, GRPC_WEB_PROTO, bomb, Map.of("grpc-encoding", encoding))
                            .grpcStatus())
                    .isEqualTo(GrpcStatus.RESOURCE_EXHAUSTED.ordinal());
            assertThat(service.calls).hasValue(1);
        }

        @ParameterizedTest
        @ValueSource(strings = {"application/grpc-web+json", "application/grpc-web-text+json"})
        void jsonTransferNegotiationPreservesJsonCodec(final String type) throws Exception {
            final TestService service = echoService();
            final PbjNettyServer server = start(service, _ -> {});
            final byte[] json = GrpcFramer.frame(0, Bytes.wrap("{}"));
            final byte[] body = type.contains("text") ? Base64.getEncoder().encode(json) : json;
            final WebResponse implicit = post(server, Transport.HTTP_1_1, TEST_PATH, type, body, Map.of());
            assertThat(implicit.header("content-type")).isEqualTo(type);
            assertThat(service.options.get().isJson()).isTrue();
            final WebResponse response = post(
                    server,
                    Transport.HTTP_1_1,
                    TEST_PATH,
                    type,
                    body,
                    Map.of("accept", "application/grpc-web-text+json"));
            assertThat(response.header("content-type")).isEqualTo("application/grpc-web-text+json");
            assertThat(service.options.get().isJson()).isTrue();
            try (Base64ChunkDecoder decoder = new Base64ChunkDecoder()) {
                final byte[] decoded = decoder.decode(response.body(), 0, response.body().length);
                assertThat(decoded).startsWith(json);
            }
        }

        @Test
        void invalidResourceLimitsFailAtConfiguration() {
            assertThatThrownBy(() -> PbjGrpcWebConfig.builder().maxConcurrentCalls(0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> PbjGrpcWebConfig.builder().maxTimeout(Duration.ZERO))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> PbjGrpcWebConfig.builder().defaultTimeout(Duration.ofSeconds(Long.MAX_VALUE)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // PbjGrpcWebServiceLifecycleTest

    /** A one-method service whose {@code open} is supplied by the test. */
    private static final class OpenService implements ServiceInterface {
        private final MethodType type;
        private final Function<Pipeline<? super Bytes>, Pipeline<? super Bytes>> opener;

        private OpenService(
                final MethodType type, final Function<Pipeline<? super Bytes>, Pipeline<? super Bytes>> opener) {
            this.type = type;
            this.opener = opener;
        }

        @Override
        @NonNull
        public String serviceName() {
            return "Test";
        }

        @Override
        @NonNull
        public String fullName() {
            return "web.Test";
        }

        @Override
        @NonNull
        public List<Method> methods() {
            return List.of(method(type));
        }

        @Override
        @NonNull
        public Pipeline<? super Bytes> open(
                @NonNull final Method method,
                @NonNull final RequestOptions opts,
                @NonNull final Pipeline<? super Bytes> responses) {
            return opener.apply(responses);
        }
    }

    /** Records errors, and passes everything to a delegate if there is one. */
    private static final class RecordingPipeline implements Pipeline<Bytes> {
        private final Pipeline<? super Bytes> delegate;
        private final CountDownLatch errorDelivered = new CountDownLatch(1);
        private final AtomicInteger errors = new AtomicInteger();
        private final AtomicReference<Throwable> lastError = new AtomicReference<>();

        private RecordingPipeline(final Pipeline<? super Bytes> delegate) {
            this.delegate = delegate;
        }

        @Override
        public void onSubscribe(final Flow.Subscription subscription) {
            if (delegate != null) {
                delegate.onSubscribe(subscription);
            }
        }

        @Override
        public void onNext(final Bytes bytes) {
            if (delegate != null) {
                delegate.onNext(bytes);
            }
        }

        @Override
        public void onError(final Throwable error) {
            errors.incrementAndGet();
            lastError.set(error);
            try {
                if (delegate != null) {
                    delegate.onError(error);
                }
            } finally {
                errorDelivered.countDown();
            }
        }

        @Override
        public void onComplete() {
            if (delegate != null) {
                delegate.onComplete();
            }
        }

        @Override
        public void clientEndStreamReceived() {
            if (delegate != null) {
                delegate.clientEndStreamReceived();
            }
        }

        GrpcStatus lastStatus() {
            return ((GrpcException) lastError.get()).status();
        }
    }

    @Nested
    class Lifecycle {
        private CompletableFuture<WebResponse> postAsync(final PbjNettyServer server, final Transport transport) {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return post(
                            server,
                            transport,
                            TEST_PATH,
                            GRPC_WEB_PROTO,
                            EMPTY_MESSAGE,
                            Map.of("grpc-timeout", "200m"));
                } catch (final Exception e) {
                    throw new IllegalStateException(e);
                }
            });
        }

        private void assertDeadline(final WebResponse response) {
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.grpcStatus()).isEqualTo(GrpcStatus.DEADLINE_EXCEEDED.ordinal());
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void deadlineDuringOpenInterruptsWorkerAndCleansUpLatePipeline(final Transport transport) throws Exception {
            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final CountDownLatch interrupted = new CountDownLatch(1);
            final RecordingPipeline requests = new RecordingPipeline(null);
            final PbjNettyServer server = start(
                    new OpenService(ServiceInterface.MethodType.UNARY, _ -> {
                        entered.countDown();
                        try {
                            release.await();
                        } catch (final InterruptedException e) {
                            interrupted.countDown();
                            Thread.currentThread().interrupt();
                        }
                        return requests;
                    }),
                    _ -> {});
            try {
                final CompletableFuture<WebResponse> response = postAsync(server, transport);
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertDeadline(response.get(3, TimeUnit.SECONDS));
                assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(requests.errorDelivered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(requests.errors).hasValue(1);
                assertThat(requests.lastStatus()).isEqualTo(GrpcStatus.DEADLINE_EXCEEDED);
            } finally {
                release.countDown();
            }
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void deadlineDuringSynchronousUnaryDispatchInterruptsWorker(final Transport transport) throws Exception {
            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final CountDownLatch interrupted = new CountDownLatch(1);
            final AtomicReference<RecordingPipeline> requestPipeline = new AtomicReference<>();
            final PbjNettyServer server = start(
                    new OpenService(ServiceInterface.MethodType.UNARY, replies -> {
                        final Pipeline<? super Bytes> unary = Pipelines.<Bytes, Bytes>unary()
                                .mapRequest(bytes -> bytes)
                                .method(_ -> {
                                    entered.countDown();
                                    try {
                                        release.await();
                                    } catch (final InterruptedException e) {
                                        interrupted.countDown();
                                        Thread.currentThread().interrupt();
                                        throw e;
                                    }
                                    return Bytes.EMPTY;
                                })
                                .mapResponse(bytes -> bytes)
                                .respondTo(replies)
                                .build();
                        final RecordingPipeline requests = new RecordingPipeline(unary);
                        requestPipeline.set(requests);
                        return requests;
                    }),
                    _ -> {});
            try {
                final CompletableFuture<WebResponse> response = postAsync(server, transport);
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertDeadline(response.get(3, TimeUnit.SECONDS));
                assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(requestPipeline.get().errorDelivered.await(2, TimeUnit.SECONDS))
                        .isTrue();
                assertThat(requestPipeline.get().errors).hasValue(1);
            } finally {
                release.countDown();
            }
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void lateCallbacksCannotReplaceDeadlineOrWriteToFinishedResponse(final Transport transport) throws Exception {
            final AtomicReference<Pipeline<? super Bytes>> replies = new AtomicReference<>();
            final RecordingPipeline requests = new RecordingPipeline(null);
            final PbjNettyServer server = start(
                    new OpenService(ServiceInterface.MethodType.UNARY, responses -> {
                        replies.set(responses);
                        return requests;
                    }),
                    _ -> {});

            assertDeadline(postAsync(server, transport).get(3, TimeUnit.SECONDS));
            assertThat(requests.errorDelivered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatCode(() -> {
                        replies.get().onNext(Bytes.wrap("late"));
                        replies.get().onComplete();
                        replies.get().onError(new GrpcException(GrpcStatus.INTERNAL));
                    })
                    .doesNotThrowAnyException();
            assertThat(requests.errors).hasValue(1);
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void errorDuringServiceOpenCompletesWithUnknown(final Transport transport) throws Exception {
            final PbjNettyServer server = start(
                    new OpenService(ServiceInterface.MethodType.UNARY, _ -> {
                        throw new AssertionError("Service initialization failed");
                    }),
                    _ -> {});

            final WebResponse response = postAsync(server, transport).get(3, TimeUnit.SECONDS);
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.grpcStatus()).isEqualTo(GrpcStatus.UNKNOWN.ordinal());
        }

        @ParameterizedTest
        @ValueSource(strings = {GRPC_WEB_PROTO, "application/grpc-web-text+proto"})
        void deadlineDuringStalledHttp1BodySendsStatusBeforeClosingConnection(final String contentType)
                throws Exception {
            final RecordingPipeline requests = new RecordingPipeline(null);
            final PbjNettyServer server =
                    start(new OpenService(ServiceInterface.MethodType.UNARY, _ -> requests), _ -> {});
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port(server))) {
                socket.setSoTimeout(3_000);
                socket.getOutputStream()
                        .write(("POST " + TEST_PATH + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: " + contentType
                                        + "\r\ngrpc-timeout: 200m\r\nContent-Length: 5\r\n\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                // Leave a frame unfinished without half-closing the socket: the call must hit its deadline.
                socket.getOutputStream().write(contentType.contains("text") ? 'A' : 0);
                socket.getOutputStream().flush();
                final BufferedReader reader =
                        new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                assertThat(reader.readLine()).isEqualTo("HTTP/1.1 200 OK");
                final StringBuilder headers = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null && !line.isEmpty()) {
                    headers.append(line.toLowerCase(Locale.ROOT)).append('\n');
                }
                assertThat(headers.toString()).contains("grpc-status: 4\n").contains("connection: close\n");
                assertThat(reader.read()).isEqualTo(-1);
                assertThat(requests.errorDelivered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(requests.errors).hasValue(1);
            }
        }

        @Test
        void deadlineBeforeRequestEofDoesNotDispatchTheFirstMessage() throws Exception {
            final AtomicReference<Pipeline<? super Bytes>> replies = new AtomicReference<>();
            final AtomicInteger dispatched = new AtomicInteger();
            final RecordingPipeline requests = new RecordingPipeline(new Pipeline<Bytes>() {
                @Override
                public void onSubscribe(final Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(final Bytes bytes) {
                    dispatched.incrementAndGet();
                    replies.get().onNext(Bytes.EMPTY);
                }

                @Override
                public void onError(final Throwable error) {}

                @Override
                public void onComplete() {}
            });
            final PbjNettyServer server = start(
                    new OpenService(ServiceInterface.MethodType.SERVER_STREAMING, responses -> {
                        replies.set(responses);
                        return requests;
                    }),
                    _ -> {});
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port(server))) {
                socket.setSoTimeout(3_000);
                socket.getOutputStream()
                        .write(("POST " + TEST_PATH + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: " + GRPC_WEB_PROTO
                                        + "\r\ngrpc-timeout: 200m\r\nContent-Length: 10\r\n\r\n")
                                .getBytes(StandardCharsets.US_ASCII));
                // Do not dispatch the first complete message until the request body has been validated through EOF.
                socket.getOutputStream().write(new byte[5]);
                socket.getOutputStream().flush();
                final String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                assertThat(response).startsWith("HTTP/1.1 200 OK\r\n").contains("grpc-status: 4\r\n");
                assertThat(dispatched).hasValue(0);
                assertThat(requests.errorDelivered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(requests.errors).hasValue(1);
            }
        }

        /**
         * The Helidon {@code responseWriteFailureTerminatesCallEvenWhenProducerOnlyCatchesTheFailure}: a client that
         * goes away cancels the call, even when the producer never completes it. On Netty, later replies are ignored
         * rather than thrown, as for native gRPC.
         */
        @ParameterizedTest
        @EnumSource(Transport.class)
        void clientDisconnectCancelsTheCall(final Transport transport) throws Exception {
            final AtomicReference<Pipeline<? super Bytes>> replies = new AtomicReference<>();
            final CountDownLatch firstReply = new CountDownLatch(1);
            final RecordingPipeline requests = new RecordingPipeline(new Pipeline<Bytes>() {
                @Override
                public void onSubscribe(final Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(final Bytes bytes) {
                    replies.get().onNext(Bytes.EMPTY);
                    firstReply.countDown();
                }

                @Override
                public void onError(final Throwable error) {}

                @Override
                public void onComplete() {}
            });
            final PbjNettyServer server = start(
                    new OpenService(ServiceInterface.MethodType.SERVER_STREAMING, responses -> {
                        replies.set(responses);
                        return requests;
                    }),
                    _ -> {});

            if (transport == Transport.HTTP_1_1) {
                try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port(server))) {
                    socket.setSoTimeout(3_000);
                    socket.setSoLinger(true, 0);
                    socket.getOutputStream()
                            .write(("POST " + TEST_PATH + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: "
                                            + GRPC_WEB_PROTO + "\r\nContent-Length: 5\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().write(new byte[5]);
                    socket.getOutputStream().flush();
                    final BufferedReader reader = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    assertThat(reader.readLine()).isEqualTo("HTTP/1.1 200 OK");
                    assertThat(firstReply.await(2, TimeUnit.SECONDS)).isTrue();
                }
            } else {
                try (RawHttp2Client client = new RawHttp2Client(port(server))) {
                    final RawHttp2Client.StreamResult result =
                            client.headers(1, RawHttp2Client.grpcHeaders(TEST_PATH, GRPC_WEB_PROTO), false);
                    client.data(1, EMPTY_MESSAGE, true);
                    assertThat(firstReply.await(2, TimeUnit.SECONDS)).isTrue();
                    Await.until(Duration.ofSeconds(5), () -> !result.headers.isEmpty());
                    client.rst(1, Http2Error.CANCEL.code());
                    assertThat(requests.errorDelivered.await(2, TimeUnit.SECONDS))
                            .isTrue();
                }
            }

            assertThat(requests.errorDelivered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(requests.errors).hasValue(1);
            assertThat(requests.lastStatus()).isEqualTo(GrpcStatus.CANCELLED);
            // Replies after the cancel are ignored, not thrown.
            assertThatCode(() -> {
                        for (int i = 0; i < 64; i++) {
                            replies.get().onNext(Bytes.wrap(new byte[64 * 1024]));
                        }
                        replies.get().onComplete();
                    })
                    .doesNotThrowAnyException();
            assertThat(requests.errors).hasValue(1);
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // PbjGrpcWebSlowReaderTest

    /** A server-streaming service that starts a publisher of {@code reply} messages on its own thread. */
    private static final class SlowService implements ServiceInterface {
        private final Bytes reply;
        private final int count;
        private final CountDownLatch writeEntered = new CountDownLatch(1);
        private final CountDownLatch writeExited = new CountDownLatch(1);
        private final CountDownLatch cleanupDelivered = new CountDownLatch(1);
        private final AtomicInteger completedWrites = new AtomicInteger();
        private final AtomicInteger errors = new AtomicInteger();
        private final AtomicReference<Throwable> error = new AtomicReference<>();

        private SlowService(final Bytes reply, final int count) {
            this.reply = reply;
            this.count = count;
        }

        @Override
        @NonNull
        public String serviceName() {
            return "Test";
        }

        @Override
        @NonNull
        public String fullName() {
            return "web.Test";
        }

        @Override
        @NonNull
        public List<Method> methods() {
            return List.of(method(MethodType.SERVER_STREAMING));
        }

        @Override
        @NonNull
        public Pipeline<? super Bytes> open(
                @NonNull final Method method,
                @NonNull final RequestOptions options,
                @NonNull final Pipeline<? super Bytes> replies) {
            return new Pipeline<Bytes>() {
                @Override
                public void onSubscribe(final Flow.Subscription subscription) {}

                @Override
                public void onNext(final Bytes item) {
                    Thread.ofVirtual().name("slow-reader-publisher").start(() -> {
                        writeEntered.countDown();
                        try {
                            for (int i = 0; i < count; i++) {
                                replies.onNext(reply);
                                completedWrites.incrementAndGet();
                            }
                        } finally {
                            writeExited.countDown();
                        }
                    });
                }

                @Override
                public void onError(final Throwable throwable) {
                    error.set(throwable);
                    errors.incrementAndGet();
                    cleanupDelivered.countDown();
                }

                @Override
                public void onComplete() {}
            };
        }
    }

    @Nested
    class SlowReader {
        private PbjNettyServer slowServer(final SlowService service) {
            return start(
                    service,
                    web -> web.defaultTimeout(Duration.ofSeconds(1)).maxTimeout(Duration.ofSeconds(1)),
                    listener -> listener.service(echoServiceAt())
                            .connection(ConnectionSettings.builder()
                                    .maxPendingOutboundBytesPerStream(128 * 1024)
                                    .build()),
                    // One event loop for every connection, so a blocked event loop would stall the second call.
                    server -> server.eventLoops(NettyEventLoops.owned(NettyTransport.NIO, 1, 1)));
        }

        @Test
        void finiteServerDeadlineBoundsAnIdleCallAfterHttp2Reset() throws Exception {
            final SlowService service = new SlowService(Bytes.wrap("initial reply"), 1);
            final PbjNettyServer server = slowServer(service);
            try (RawHttp2Client client = new RawHttp2Client(port(server))) {
                final RawHttp2Client.StreamResult result =
                        client.headers(1, RawHttp2Client.grpcHeaders(TEST_PATH, GRPC_WEB_PROTO), false);
                client.data(1, EMPTY_MESSAGE, true);
                Await.until(Duration.ofSeconds(5), () -> !result.headers.isEmpty());
                assertThat(service.writeExited.await(1, TimeUnit.SECONDS)).isTrue();
                assertThat(service.completedWrites).hasValue(1);
                client.rst(1, Http2Error.CANCEL.code());

                assertThat(service.cleanupDelivered.await(3, TimeUnit.SECONDS))
                        .as("a reset idle stream must be cleaned up")
                        .isTrue();
                assertThat(service.errors).hasValue(1);
                assertThat(service.error.get()).isInstanceOf(GrpcException.class);
                assertThat(((GrpcException) service.error.get()).status())
                        .isIn(GrpcStatus.DEADLINE_EXCEEDED, GrpcStatus.CANCELLED);
            }
        }

        @ParameterizedTest
        @EnumSource(Transport.class)
        void deadlineReleasesAPublisherBlockedByASlowReaderWithoutBlockingTheEventLoop(final Transport transport)
                throws Exception {
            final SlowService service = new SlowService(Bytes.wrap(new byte[64 * 1024]), 4096);
            final PbjNettyServer server = slowServer(service);
            Socket http1Client = null;
            RawHttp2Client http2Client = null;
            try {
                if (transport == Transport.HTTP_1_1) {
                    http1Client = new Socket();
                    http1Client.setReceiveBufferSize(1024);
                    http1Client.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port(server)));
                    http1Client
                            .getOutputStream()
                            .write(("POST " + TEST_PATH + " HTTP/1.1\r\nHost: localhost\r\nContent-Type: "
                                            + GRPC_WEB_PROTO + "\r\ngrpc-timeout: 1S\r\nContent-Length: 5\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
                    http1Client.getOutputStream().write(new byte[5]);
                    http1Client.getOutputStream().flush();
                    // Never read the response.
                } else {
                    http2Client = new RawHttp2Client(port(server));
                    // Never return window credit: the reply stalls on HTTP/2 flow control.
                    http2Client.autoWindowUpdate(false);
                    final Http2Headers headers = RawHttp2Client.grpcHeaders(TEST_PATH, GRPC_WEB_PROTO);
                    headers.add("grpc-timeout", "1S");
                    http2Client.headers(1, headers, false);
                    http2Client.data(1, EMPTY_MESSAGE, true);
                }
                assertThat(service.writeEntered.await(1, TimeUnit.SECONDS)).isTrue();
                assertThat(service.writeExited.await(200, TimeUnit.MILLISECONDS))
                        .as("the replies must meet real socket or HTTP/2 flow-control backpressure")
                        .isFalse();
                final int blockedAt = service.completedWrites.get();
                assertThat(blockedAt).isLessThan(service.count);

                // The publisher is parked; the only event loop still serves another connection.
                final long start = System.nanoTime();
                assertThat(post(server, Transport.HTTP_2, "/web.Echo/Call", GRPC_WEB_PROTO, EMPTY_MESSAGE, Map.of())
                                .grpcStatus())
                        .isZero();
                assertThat(System.nanoTime() - start).isLessThan(TimeUnit.MILLISECONDS.toNanos(900));

                assertThat(service.cleanupDelivered.await(4, TimeUnit.SECONDS)).isTrue();
                assertThat(service.writeExited.await(4, TimeUnit.SECONDS))
                        .as("the server must release the blocked publisher while the client stays connected")
                        .isTrue();
                assertThat(service.errors).hasValue(1);
                assertThat(service.error.get()).isInstanceOf(GrpcException.class);
                assertThat(((GrpcException) service.error.get()).status()).isEqualTo(GrpcStatus.DEADLINE_EXCEEDED);
            } finally {
                if (http1Client != null) {
                    http1Client.close();
                }
                if (http2Client != null) {
                    http2Client.close();
                }
            }
        }
    }

    /** An echo service at {@code /web.Echo/Call}, next to a {@link SlowService}. */
    private static ServiceInterface echoServiceAt() {
        final TestService echo = echoService();
        return new ServiceInterface() {
            @Override
            @NonNull
            public String serviceName() {
                return "Echo";
            }

            @Override
            @NonNull
            public String fullName() {
                return "web.Echo";
            }

            @Override
            @NonNull
            public List<Method> methods() {
                return echo.methods();
            }

            @Override
            @NonNull
            public Pipeline<? super Bytes> open(
                    @NonNull final Method method,
                    @NonNull final RequestOptions options,
                    @NonNull final Pipeline<? super Bytes> replies) {
                return echo.open(method, options, replies);
            }
        };
    }
}
