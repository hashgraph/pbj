// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.helidon;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.pbj.runtime.grpc.Pipeline;
import greeter.GreeterGrpc;
import greeter.HelloReply;
import greeter.HelloRequest;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.helidon.webserver.WebServer;
import io.helidon.webserver.http2.Http2Config;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.Executors;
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
}
