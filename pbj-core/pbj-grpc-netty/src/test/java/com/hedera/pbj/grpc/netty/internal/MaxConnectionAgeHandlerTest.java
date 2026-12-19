// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.channel.embedded.EmbeddedChannel;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Tests the age and idle timers on an embedded event loop with a fake connection. */
class MaxConnectionAgeHandlerTest {
    private final EmbeddedChannel channel = new EmbeddedChannel();
    private final FakeConnection connection = new FakeConnection();

    @AfterEach
    void tearDown() {
        channel.finishAndReleaseAll();
    }

    @Test
    void closingTheConnectionDoesNotRearmTheIdleTimer() {
        final MaxConnectionAgeHandler limits =
                new MaxConnectionAgeHandler(connection, channel.eventLoop(), null, null, Duration.ofHours(1));
        limits.start();
        assertThat(channel.runScheduledPendingTasks()).isPositive();
        connection.openStreams = 1;

        // The connection closes: timers stop, then Netty closes the open streams.
        limits.stop();
        connection.openStreams = 0;
        limits.onStreamClosed(0);

        assertThat(channel.runScheduledPendingTasks()).isEqualTo(-1);
    }

    @Test
    void idleConnectionIsDrainedWithDoubleGoAway() throws Exception {
        final MaxConnectionAgeHandler limits = new MaxConnectionAgeHandler(
                connection, channel.eventLoop(), null, Duration.ofSeconds(3), Duration.ofMillis(1));
        connection.lastStreamCreated = 7;
        limits.start();
        Thread.sleep(5);
        channel.advanceTimeBy(1, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
        assertThat(connection.events).containsExactly("goAway:" + Integer.MAX_VALUE + ":max_idle", "ping");

        limits.onPingAck(MaxConnectionAgeHandler.DRAIN_PING_DATA);
        assertThat(connection.events)
                .containsExactly(
                        "goAway:" + Integer.MAX_VALUE + ":max_idle", "ping", "goAway:7:max_idle", "close:3000");
    }

    private static final class FakeConnection implements MaxConnectionAgeHandler.Connection {
        final List<String> events = new CopyOnWriteArrayList<>();
        volatile int openStreams;
        volatile int lastStreamCreated;

        @Override
        public int openStreams() {
            return openStreams;
        }

        @Override
        public int lastStreamCreated() {
            return lastStreamCreated;
        }

        @Override
        public boolean isOpenForDrain() {
            return true;
        }

        @Override
        public void sendGoAway(final int lastStreamId, final String debugData) {
            events.add("goAway:" + lastStreamId + ":" + debugData);
        }

        @Override
        public void sendPing(final long data) {
            assertThat(data).isEqualTo(MaxConnectionAgeHandler.DRAIN_PING_DATA);
            events.add("ping");
        }

        @Override
        public void closeGracefully(final long graceMillis) {
            events.add("close:" + graceMillis);
        }
    }
}
