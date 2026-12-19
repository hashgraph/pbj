// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Tests binding, unbinding and event loop ownership of {@link PbjNettyServer}. */
class PbjNettyServerLifecycleTest {
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();
    private static final Duration GRACE = Duration.ofSeconds(2);

    private final List<PbjNettyServer> servers = new ArrayList<>();

    @AfterEach
    void stopServers() {
        servers.forEach(server -> server.stop(Duration.ZERO));
    }

    private PbjNettyServer track(final PbjNettyServer server) {
        servers.add(server);
        return server;
    }

    private static PbjListener listener(final String name, final int port) {
        return PbjListener.builder(name)
                .bind(new InetSocketAddress(LOOPBACK, port))
                .build();
    }

    @Test
    void startOnEphemeralPortReportsPort() throws IOException {
        final PbjNettyServer server =
                track(PbjNettyServer.builder().listener(listener("plain", 0)).build());
        assertThat(server.isRunning()).isFalse();
        server.start();
        assertThat(server.isRunning()).isTrue();
        final int port = server.port("plain");
        assertThat(port).isPositive();
        try (Socket socket = new Socket(LOOPBACK, port)) {
            assertThat(socket.isConnected()).isTrue();
        }
        assertThatThrownBy(() -> server.port("missing")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void twoListenersTwoPorts() {
        final PbjNettyServer server = track(PbjNettyServer.builder()
                .listener(listener("a", 0))
                .listener(listener("b", 0))
                .build());
        server.start();
        assertThat(server.port("a")).isPositive().isNotEqualTo(server.port("b"));
        assertThat(server.port("b")).isPositive();
    }

    @Test
    void duplicateListenerNamesRejected() {
        final PbjNettyServer.Builder builder =
                PbjNettyServer.builder().listener(listener("a", 0)).listener(listener("a", 0));
        assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void bindFailureUnbindsOthersAndThrows() throws IOException {
        final int firstPort = freePort();
        try (ServerSocket held = new ServerSocket(0, 50, LOOPBACK)) {
            final PbjNettyServer server = track(PbjNettyServer.builder()
                    .listener(listener("first", firstPort))
                    .listener(listener("second", held.getLocalPort()))
                    .build());
            assertThatThrownBy(server::start).isInstanceOf(UncheckedIOException.class);
            assertThat(server.isRunning()).isFalse();
        }
        // The first listener was unbound, so its port can be bound again.
        try (ServerSocket rebound = new ServerSocket(firstPort, 50, LOOPBACK)) {
            assertThat(rebound.getLocalPort()).isEqualTo(firstPort);
        }
    }

    @Test
    void stopReleasesPort() throws IOException {
        final PbjNettyServer server =
                track(PbjNettyServer.builder().listener(listener("plain", 0)).build());
        server.start();
        final int port = server.port("plain");
        server.stop(GRACE);
        assertThat(server.isRunning()).isFalse();
        assertThatThrownBy(() -> server.port("plain")).isInstanceOf(IllegalStateException.class);
        final PbjNettyServer again =
                track(PbjNettyServer.builder().listener(listener("plain", port)).build());
        again.start();
        assertThat(again.port("plain")).isEqualTo(port);
    }

    @Test
    void startAfterStopIsRejected() {
        final PbjNettyServer server =
                track(PbjNettyServer.builder().listener(listener("plain", 0)).build());
        server.start();
        server.stop(GRACE);
        assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void autoTransportResolvesToAvailable() {
        final NettyEventLoops loops = NettyEventLoops.owned(NettyTransport.AUTO, 1, 1);
        try {
            final NettyTransport resolved = loops.resolvedTransport();
            assertThat(resolved).isNotEqualTo(NettyTransport.AUTO);
            assertThat(NettyEventLoops.isAvailable(resolved)).isTrue();
            // Native transports are not on the test module path, so AUTO falls back to NIO.
            assertThat(resolved).isEqualTo(NettyTransport.NIO);
            assertThat(loops.serverChannelClass()).isEqualTo(NioServerSocketChannel.class);
            assertThat(loops.channelClass()).isEqualTo(NioSocketChannel.class);
            assertThat(NettyEventLoops.isAvailable(NettyTransport.EPOLL)).isFalse();
            assertThatThrownBy(() -> NettyEventLoops.owned(NettyTransport.EPOLL, 1, 1))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            loops.shutdownIfOwned(GRACE);
        }
        assertThat(loops.workerGroup().isShutdown()).isTrue();
        assertThat(loops.acceptorGroup().isShutdown()).isTrue();
    }

    @Test
    void maxConnectionsClosesExtraSockets() throws IOException {
        final PbjNettyServer server = track(PbjNettyServer.builder()
                .listener(PbjListener.builder("limited")
                        .bind(new InetSocketAddress(LOOPBACK, 0))
                        .socket(SocketSettings.builder().maxConnections(2).build())
                        .build())
                .build());
        server.start();
        final int port = server.port("limited");
        try (Socket first = new Socket(LOOPBACK, port);
                Socket second = new Socket(LOOPBACK, port)) {
            first.setSoTimeout(300);
            second.setSoTimeout(300);
            // Make sure both are accepted and counted before the third connects.
            assertStaysOpen(first);
            assertStaysOpen(second);
            try (Socket third = new Socket(LOOPBACK, port)) {
                third.setSoTimeout(1000);
                assertThat(readOrEof(third.getInputStream())).isEqualTo(-1);
            }
            assertStaysOpen(first);
        }
        // Closed connections free their slot.
        waitUntilAccepting(port);
    }

    @Test
    void sharedEventLoopsNotShutDown() {
        final EventLoopGroup acceptor = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        final EventLoopGroup worker = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
        try {
            final NettyEventLoops loops =
                    NettyEventLoops.shared(acceptor, worker, NioServerSocketChannel.class, NioSocketChannel.class);
            assertThat(loops.resolvedTransport()).isEqualTo(NettyTransport.NIO);
            final PbjNettyServer server = track(PbjNettyServer.builder()
                    .eventLoops(loops)
                    .listener(listener("plain", 0))
                    .build());
            server.start();
            assertThat(server.port("plain")).isPositive();
            server.stop(GRACE);
            assertThat(acceptor.isShuttingDown()).isFalse();
            assertThat(worker.isShuttingDown()).isFalse();
        } finally {
            acceptor.shutdownGracefully(0, 1, TimeUnit.SECONDS);
            worker.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    @Test
    void ownedEventLoopsShutDownOnStop() {
        final NettyEventLoops loops = NettyEventLoops.owned(NettyTransport.NIO, 1, 1);
        final PbjNettyServer server = track(PbjNettyServer.builder()
                .eventLoops(loops)
                .listener(listener("plain", 0))
                .build());
        server.start();
        server.stop(GRACE);
        assertThat(loops.acceptorGroup().isShutdown()).isTrue();
        assertThat(loops.workerGroup().isShutdown()).isTrue();
    }

    private static void assertStaysOpen(final Socket socket) throws IOException {
        assertThatThrownBy(() -> socket.getInputStream().read()).isInstanceOf(SocketTimeoutException.class);
    }

    private static int readOrEof(final InputStream in) throws IOException {
        try {
            return in.read();
        } catch (final IOException e) {
            // A reset is also a refused connection.
            return -1;
        }
    }

    private static void waitUntilAccepting(final int port) throws IOException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (true) {
            try (Socket socket = new Socket(LOOPBACK, port)) {
                socket.setSoTimeout(300);
                try {
                    socket.getInputStream().read();
                } catch (final SocketTimeoutException e) {
                    return; // accepted and kept open
                }
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("listener did not accept a connection after others closed");
            }
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 50, LOOPBACK)) {
            return socket.getLocalPort();
        }
    }
}
