// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.helidon;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import greeter.GreeterGrpc;
import greeter.HelloReply;
import greeter.HelloRequest;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http2.Http2Config;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Server-streaming calls against a real Helidon server with a short idle-connection timeout. The client half-closes
 * right after its request, so these cover the time the response keeps streaming after that half-close.
 */
class PbjServerStreamingIdleConnectionTest {
    private static final Duration IDLE_CONNECTION_TIMEOUT = Duration.ofSeconds(1);
    private static final Duration IDLE_CONNECTION_PERIOD = Duration.ofMillis(250);
    private static final Duration REPLY_INTERVAL = Duration.ofMillis(100);
    private static final int MAX_CONCURRENT_STREAMS = 5;

    private final ScheduledExecutorService replyScheduler = Executors.newSingleThreadScheduledExecutor();
    private WebServer server;
    private ManagedChannel channel;

    @AfterEach
    void tearDown() {
        if (channel != null) {
            channel.shutdownNow();
        }
        if (server != null) {
            server.stop();
        }
        replyScheduler.shutdownNow();
    }

    @Test
    @Timeout(30)
    void serverStreamingCallOutlivesTheIdleConnectionTimeout() {
        // Three idle timeouts of streaming; the old CLOSED-on-half-close behaviour lost the connection after one.
        final int replyCount = (int) (IDLE_CONNECTION_TIMEOUT.multipliedBy(3).toMillis() / REPLY_INTERVAL.toMillis());
        startServer(new PacedStreamingGreeter(replyCount));

        final List<HelloReply> replies = new ArrayList<>();
        final Iterator<HelloReply> stream = GreeterGrpc.newBlockingStub(channel)
                .sayHelloStreamReply(HelloRequest.newBuilder().setName("PBJ").build());
        stream.forEachRemaining(replies::add);

        assertThat(replies).hasSize(replyCount);
    }

    @Test
    @Timeout(30)
    void completedServerStreamingCallsReleaseTheirStreams() {
        startServer(new PacedStreamingGreeter(1));
        final int callCount = MAX_CONCURRENT_STREAMS * 4;

        final AtomicInteger completedCalls = new AtomicInteger();
        for (int call = 0; call < callCount; call++) {
            GreeterGrpc.newBlockingStub(channel)
                    .sayHelloStreamReply(
                            HelloRequest.newBuilder().setName("PBJ").build())
                    .forEachRemaining(reply -> {});
            completedCalls.incrementAndGet();
        }

        assertThat(completedCalls).hasValue(callCount);
    }

    @Test
    @Timeout(30)
    void serverStopEndsALiveServerStreamingCall() {
        startServer(new PacedStreamingGreeter(Integer.MAX_VALUE));
        final Iterator<HelloReply> stream = GreeterGrpc.newBlockingStub(channel)
                .sayHelloStreamReply(HelloRequest.newBuilder().setName("PBJ").build());
        assertThat(stream.next().getMessage()).isEqualTo("Hello 1");

        server.stop();

        assertThat(server.isRunning()).isFalse();
    }

    @Test
    @Timeout(30)
    void droppedClientConnectionReleasesASilentServerStreamingCall() throws Exception {
        final SilentStreamingGreeter service = new SilentStreamingGreeter();
        startServer(service);
        try (TcpRelay relay = new TcpRelay(server.port())) {
            final ManagedChannel relayedChannel = ManagedChannelBuilder.forAddress("localhost", relay.port())
                    .usePlaintext()
                    .build();
            try {
                GreeterGrpc.newBlockingStub(relayedChannel)
                        .sayHelloStreamReply(
                                HelloRequest.newBuilder().setName("PBJ").build());
                final Thread heldStreamThread = service.endStreamThread.get(5, TimeUnit.SECONDS);
                // Held past the idle-connection timeout: the idle reaper does not end a live call.
                assertThat(heldStreamThread.join(IDLE_CONNECTION_TIMEOUT.multipliedBy(2)))
                        .isFalse();

                // Cut the TCP connection without any HTTP/2 frame, as when a client disappears.
                relay.close();

                assertThat(heldStreamThread.join(Duration.ofSeconds(5))).isTrue();
            } finally {
                relayedChannel.shutdownNow();
            }
        }
    }

    private void startServer(final GreeterService service) {
        server = WebServer.builder()
                .port(0)
                .idleConnectionTimeout(IDLE_CONNECTION_TIMEOUT)
                .idleConnectionPeriod(IDLE_CONNECTION_PERIOD)
                .addProtocol(Http2Config.builder()
                        .maxConcurrentStreams(MAX_CONCURRENT_STREAMS)
                        .build())
                .addRouting(PbjRouting.builder().service(service))
                .build()
                .start();
        channel = ManagedChannelBuilder.forAddress("localhost", server.port())
                .usePlaintext()
                .build();
    }

    /** Sends one reply per {@link #REPLY_INTERVAL} from a thread other than the Helidon stream thread. */
    private final class PacedStreamingGreeter extends GreeterServiceImpl {
        private final int replyCount;

        private PacedStreamingGreeter(final int replyCount) {
            this.replyCount = replyCount;
        }

        @Override
        public void sayHelloStreamReply(final HelloRequest request, final Pipeline<? super HelloReply> replies) {
            final ReplySender sender = new ReplySender(replies);
            sender.schedule = replyScheduler.scheduleAtFixedRate(
                    sender, REPLY_INTERVAL.toMillis(), REPLY_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
        }

        private final class ReplySender implements Runnable {
            private final Pipeline<? super HelloReply> replies;
            private int sent;
            private volatile ScheduledFuture<?> schedule;

            private ReplySender(final Pipeline<? super HelloReply> replies) {
                this.replies = replies;
            }

            @Override
            public void run() {
                if (sent == replyCount) {
                    return;
                }
                sent++;
                replies.onNext(
                        HelloReply.newBuilder().setMessage("Hello " + sent).build());
                if (sent == replyCount) {
                    replies.onComplete();
                    schedule.cancel(false);
                }
            }
        }
    }

    /** Never replies, and records the Helidon stream thread that delivers the client's END_STREAM. */
    private static final class SilentStreamingGreeter extends GreeterServiceImpl {
        private final CompletableFuture<Thread> endStreamThread = new CompletableFuture<>();

        @Override
        public Pipeline<? super Bytes> open(
                final Method method, final RequestOptions options, final Pipeline<? super Bytes> replies) {
            return new EndStreamProbe(super.open(method, options, replies), endStreamThread);
        }

        @Override
        public void sayHelloStreamReply(final HelloRequest request, final Pipeline<? super HelloReply> replies) {
            // Silent on purpose: the server has nothing to send.
        }
    }

    private static final class EndStreamProbe implements Pipeline<Bytes> {
        private final Pipeline<? super Bytes> delegate;
        private final CompletableFuture<Thread> endStreamThread;

        private EndStreamProbe(
                final Pipeline<? super Bytes> delegate, final CompletableFuture<Thread> endStreamThread) {
            this.delegate = delegate;
            this.endStreamThread = endStreamThread;
        }

        @Override
        public void onSubscribe(final Flow.Subscription subscription) {
            delegate.onSubscribe(subscription);
        }

        @Override
        public void onNext(final Bytes item) {
            delegate.onNext(item);
        }

        @Override
        public void onError(final Throwable throwable) {
            delegate.onError(throwable);
        }

        @Override
        public void onComplete() {
            delegate.onComplete();
        }

        @Override
        public void clientEndStreamReceived() {
            endStreamThread.complete(Thread.currentThread());
            delegate.clientEndStreamReceived();
        }
    }

    /** Relays one TCP connection to the server, so a test can cut it without the client sending any frame. */
    private static final class TcpRelay implements AutoCloseable {
        private final ServerSocket listener;
        private final int targetPort;
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();

        private TcpRelay(final int targetPort) throws IOException {
            this.listener = new ServerSocket(0);
            this.targetPort = targetPort;
            Thread.startVirtualThread(this::acceptOne);
        }

        private int port() {
            return listener.getLocalPort();
        }

        private void acceptOne() {
            try {
                final Socket client = listener.accept();
                final Socket target = new Socket("localhost", targetPort);
                sockets.add(client);
                sockets.add(target);
                Thread.startVirtualThread(new Pump(client, target));
                Thread.startVirtualThread(new Pump(target, client));
            } catch (final IOException e) {
                // The relay was closed.
            }
        }

        @Override
        public void close() throws IOException {
            listener.close();
            for (final Socket socket : sockets) {
                socket.close();
            }
        }
    }

    private record Pump(Socket from, Socket to) implements Runnable {
        @Override
        public void run() {
            try {
                from.getInputStream().transferTo(to.getOutputStream());
            } catch (final IOException e) {
                // The relay was closed.
            }
        }
    }
}
