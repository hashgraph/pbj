// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.pbj.grpc.netty.ByteService.ByteMethod;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.StreamObserver;
import io.netty.handler.codec.http2.Http2Error;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Keepalive, client ping policy, connection age and idle limits, and rapid reset protection. */
@Timeout(60)
class NettyConnectionManagementTest {
    private static final byte[] HELLO = {1, 2, 3};

    private final TestServers servers = new TestServers();
    private final List<TestPipeline> opened = new CopyOnWriteArrayList<>();
    private final RecordingMetrics metrics = new RecordingMetrics();

    @AfterEach
    void tearDown() throws InterruptedException {
        servers.close();
    }

    /** Echo every request; complete when the client does. Records each call's request pipeline in {@link #opened}. */
    private Pipeline<? super Bytes> echo(final Pipeline<? super Bytes> replies) {
        final TestPipeline pipeline = new TestPipeline(replies::onNext, replies::onComplete);
        replies.onSubscribe(pipeline.subscription());
        opened.add(pipeline);
        return pipeline;
    }

    private PbjNettyServer start(final Consumer<ConnectionSettings.Builder> connection) {
        return start(connection, Http2Settings.DEFAULT);
    }

    private PbjNettyServer start(final Consumer<ConnectionSettings.Builder> connection, final Http2Settings http2) {
        final ConnectionSettings.Builder settings = ConnectionSettings.builder();
        connection.accept(settings);
        final ByteService service = new ByteService((method, options, replies) -> echo(replies));
        return servers.start(
                listener ->
                        listener.service(service).connection(settings.build()).http2(http2),
                builder -> builder.metrics(metrics));
    }

    private static RawHttp2Client client(final PbjNettyServer server) throws InterruptedException {
        return new RawHttp2Client(server.port(TestServers.LISTENER));
    }

    @Test
    void serverKeepAlivePingsIdleClient() throws Exception {
        final PbjNettyServer server = start(c -> c.keepAliveTime(Duration.ofMillis(200)));
        try (RawHttp2Client client = client(server)) {
            Await.until(Duration.ofSeconds(1), () -> client.pingsReceived() >= 2);
            // The client acks, so the connection stays up.
            assertThat(client.channel().isActive()).isTrue();
            assertThat(client.goAway()).isNotDone();
        }
    }

    @Test
    void unansweredPingClosesConnection() throws Exception {
        final Duration keepAliveTime = Duration.ofMillis(200);
        final Duration keepAliveTimeout = Duration.ofMillis(300);
        final PbjNettyServer server = start(c -> c.keepAliveTime(keepAliveTime).keepAliveTimeout(keepAliveTimeout));
        try (RawHttp2Client client = client(server)) {
            client.ackPings(false);
            final long start = System.nanoTime();
            final long bound =
                    keepAliveTime.plus(keepAliveTimeout).plusMillis(500).toMillis();
            assertThat(client.channel().closeFuture().await(bound, TimeUnit.MILLISECONDS))
                    .isTrue();
            assertThat(client.pingsReceived()).isPositive();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(keepAliveTimeout);
        }
    }

    @Test
    void pingAbuseGetsGoAwayEnhanceYourCalm() throws Exception {
        final PbjNettyServer server = start(c -> {});
        try (RawHttp2Client client = client(server)) {
            for (int i = 0; i < 5; i++) {
                client.ping(i);
            }
            assertThat(client.goAway().get(5, TimeUnit.SECONDS)).isEqualTo(Http2Error.ENHANCE_YOUR_CALM.code());
            assertThat(client.goAways().getFirst().debugData()).isEqualTo("too_many_pings");
            assertThat(client.channel().closeFuture().await(5, TimeUnit.SECONDS))
                    .isTrue();
        }
    }

    @Test
    void permittedPingsAreAccepted() throws Exception {
        final PbjNettyServer server =
                start(c -> c.permitKeepAliveTime(Duration.ofMillis(50)).permitKeepAliveWithoutCalls(true));
        try (RawHttp2Client client = client(server)) {
            for (int i = 0; i < 6; i++) {
                client.ping(i).get(5, TimeUnit.SECONDS);
                Thread.sleep(100);
            }
            assertThat(client.goAway()).isNotDone();
        }
    }

    @Test
    void pingsWithoutCallsAreAbuseUnlessPermitted() throws Exception {
        // Pings are frequent enough for permitKeepAliveTime, but no call is open.
        final PbjNettyServer server = start(c -> c.permitKeepAliveTime(Duration.ofMillis(50)));
        try (RawHttp2Client client = client(server)) {
            for (int i = 0; i < 5 && !client.goAway().isDone(); i++) {
                client.ping(i);
                Thread.sleep(100);
            }
            assertThat(client.goAway().get(5, TimeUnit.SECONDS)).isEqualTo(Http2Error.ENHANCE_YOUR_CALM.code());
        }
    }

    @Test
    void maxConnectionAgeGracefullyDrains() throws Exception {
        final PbjNettyServer server = start(c -> c.maxConnectionAge(Duration.ofMillis(300)));
        final ManagedChannel channel = servers.channel(server);
        final Collector replies = new Collector();
        final StreamObserver<byte[]> requests = ClientCalls.asyncBidiStreamingCall(
                channel.newCall(ByteMethod.bidi.descriptor(), CallOptions.DEFAULT), replies);
        requests.onNext(HELLO);
        replies.awaitCount(1);
        // Past the age (with jitter): the connection is draining, but the call in flight carries on.
        Thread.sleep(800);
        requests.onNext(HELLO);
        replies.awaitCount(2);
        requests.onCompleted();
        replies.done.get(5, TimeUnit.SECONDS);
        assertThat(opened.getFirst().error).isNotDone();
        // A new call goes on a new connection; the old one closes once drained.
        final byte[] reply = ClientCalls.blockingUnaryCall(
                channel,
                ByteMethod.unary.descriptor(),
                CallOptions.DEFAULT.withDeadlineAfter(5, TimeUnit.SECONDS),
                HELLO);
        assertThat(reply).isEqualTo(HELLO);
        assertThat(metrics.count("connectionOpened:grpc")).isGreaterThanOrEqualTo(2);
        Await.until(Duration.ofSeconds(5), () -> metrics.count("connectionClosed:grpc") >= 1);
    }

    @Test
    void maxConnectionAgeSendsDoubleGoAwayThenClosesWhenDrained() throws Exception {
        final PbjNettyServer server = start(c -> c.maxConnectionAge(Duration.ofMillis(200)));
        try (RawHttp2Client client = client(server)) {
            client.headers(1, RawHttp2Client.grpcHeaders(path(ByteMethod.bidi), "application/grpc"), false);
            Await.until(Duration.ofSeconds(5), () -> client.goAways().size() >= 2);
            final List<RawHttp2Client.GoAway> goAways = client.goAways();
            // First "stop starting new calls", then, after a PING round trip, the real last stream.
            assertThat(goAways.get(0).lastStreamId()).isEqualTo(Integer.MAX_VALUE);
            assertThat(goAways.get(0).errorCode()).isEqualTo(Http2Error.NO_ERROR.code());
            assertThat(goAways.get(1).lastStreamId()).isEqualTo(1);
            assertThat(goAways.get(1).errorCode()).isEqualTo(Http2Error.NO_ERROR.code());
            assertThat(client.channel().isActive()).isTrue();
            // The open call finishes normally, then the connection closes.
            final RawHttp2Client.StreamResult result = client.stream(1);
            client.data(1, RawHttp2Client.grpcFrame(HELLO), true);
            result.done.get(5, TimeUnit.SECONDS);
            assertThat(result.last().get("grpc-status").toString()).isEqualTo("0");
            assertThat(client.channel().closeFuture().await(5, TimeUnit.SECONDS))
                    .isTrue();
        }
    }

    @Test
    void maxConnectionAgeGraceForcesClose() throws Exception {
        final PbjNettyServer server =
                start(c -> c.maxConnectionAge(Duration.ofMillis(200)).maxConnectionAgeGrace(Duration.ofMillis(300)));
        try (RawHttp2Client client = client(server)) {
            client.headers(1, RawHttp2Client.grpcHeaders(path(ByteMethod.bidi), "application/grpc"), false);
            // Age (at most 220 ms) + PING round trip + grace (300 ms), with generous slack.
            assertThat(client.channel().closeFuture().await(3, TimeUnit.SECONDS))
                    .isTrue();
            assertThat(client.goAways()).isNotEmpty();
            final Throwable error = opened.getFirst().error.get(2, TimeUnit.SECONDS);
            assertThat(error).isInstanceOfSatisfying(GrpcException.class, e -> assertThat(e.status())
                    .isEqualTo(GrpcStatus.CANCELLED));
        }
    }

    @Test
    void maxConnectionIdleClosesIdleConnection() throws Exception {
        final PbjNettyServer server = start(c -> c.maxConnectionIdle(Duration.ofMillis(600)));
        try (RawHttp2Client client = client(server)) {
            // An open call keeps the connection busy, however long it is quiet.
            final RawHttp2Client.StreamResult result =
                    client.headers(1, RawHttp2Client.grpcHeaders(path(ByteMethod.bidi), "application/grpc"), false);
            Thread.sleep(1800);
            assertThat(client.goAway()).isNotDone();
            client.data(1, RawHttp2Client.grpcFrame(HELLO), true);
            result.done.get(5, TimeUnit.SECONDS);
            // Once no call is open for the idle time, the connection is closed with GOAWAY.
            assertThat(client.goAway().get(3, TimeUnit.SECONDS)).isEqualTo(Http2Error.NO_ERROR.code());
            assertThat(client.channel().closeFuture().await(3, TimeUnit.SECONDS))
                    .isTrue();
        }
    }

    @Test
    void defaultsNeverCloseLongIdleStream() throws Exception {
        final PbjNettyServer server = start(c -> {});
        final ManagedChannel channel = servers.channel(server);
        final Collector replies = new Collector();
        final StreamObserver<byte[]> requests = ClientCalls.asyncBidiStreamingCall(
                channel.newCall(ByteMethod.bidi.descriptor(), CallOptions.DEFAULT), replies);
        requests.onNext(HELLO);
        replies.awaitCount(1);
        Thread.sleep(3000);
        requests.onNext(HELLO);
        replies.awaitCount(2);
        requests.onCompleted();
        replies.done.get(5, TimeUnit.SECONDS);
        assertThat(metrics.count("connectionOpened:grpc")).isEqualTo(1);
        assertThat(metrics.count("connectionClosed:grpc")).isZero();
    }

    @Test
    void rapidResetGoesAway() throws Exception {
        final PbjNettyServer server = start(
                c -> {},
                Http2Settings.builder()
                        .maxRstFramesPerWindow(200)
                        .rstWindow(Duration.ofSeconds(10))
                        .build());
        try (RawHttp2Client client = client(server)) {
            client.headersAndResets(1, 300, RawHttp2Client.grpcHeaders(path(ByteMethod.bidi), "application/grpc"));
            assertThat(client.goAway().get(5, TimeUnit.SECONDS)).isEqualTo(Http2Error.ENHANCE_YOUR_CALM.code());
            assertThat(client.channel().closeFuture().await(5, TimeUnit.SECONDS))
                    .isTrue();
        }
    }

    private static String path(final ByteMethod method) {
        return "/" + ByteService.FULL_NAME + "/" + method.name();
    }

    /** Collects response messages and the outcome of a call. */
    private static final class Collector implements StreamObserver<byte[]> {
        final List<byte[]> messages = new CopyOnWriteArrayList<>();
        final CompletableFuture<Void> done = new CompletableFuture<>();

        void awaitCount(final int count) {
            Await.until(Duration.ofSeconds(5), () -> messages.size() >= count);
        }

        @Override
        public void onNext(final byte[] value) {
            messages.add(value);
        }

        @Override
        public void onError(final Throwable t) {
            done.completeExceptionally(t);
        }

        @Override
        public void onCompleted() {
            done.complete(null);
        }
    }
}
