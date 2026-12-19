// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Starts servers on ephemeral loopback ports with io.grpc channels to them, and stops them all on close. */
final class TestServers implements AutoCloseable {
    static final String LISTENER = "plain";

    private final List<PbjNettyServer> servers = new ArrayList<>();
    private final List<ManagedChannel> channels = new ArrayList<>();

    PbjNettyServer start(final Consumer<PbjListener.Builder> listener) {
        return start(listener, server -> {});
    }

    PbjNettyServer start(final Consumer<PbjListener.Builder> listener, final Consumer<PbjNettyServer.Builder> server) {
        final PbjListener.Builder listenerBuilder =
                PbjListener.builder(LISTENER).bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        listener.accept(listenerBuilder);
        final PbjNettyServer.Builder serverBuilder = PbjNettyServer.builder().listener(listenerBuilder.build());
        server.accept(serverBuilder);
        final PbjNettyServer started = serverBuilder.build();
        servers.add(started);
        started.start();
        return started;
    }

    ManagedChannel channel(final PbjNettyServer server) {
        final ManagedChannel channel = ManagedChannelBuilder.forAddress(
                        InetAddress.getLoopbackAddress().getHostAddress(), server.port(LISTENER))
                .usePlaintext()
                .build();
        channels.add(channel);
        return channel;
    }

    @Override
    public void close() throws InterruptedException {
        for (final ManagedChannel channel : channels) {
            channel.shutdownNow();
            channel.awaitTermination(5, TimeUnit.SECONDS);
        }
        for (final PbjNettyServer server : servers) {
            server.stop(Duration.ZERO);
        }
    }
}
