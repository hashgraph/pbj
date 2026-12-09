// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.metrics.GrpcMetrics;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.netty.internal.ConnectionLimiter;
import com.hedera.pbj.grpc.netty.internal.ListenerContext;
import com.hedera.pbj.grpc.netty.internal.OffloadExecutor;
import com.hedera.pbj.grpc.netty.internal.ServerConnections;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.WriteBufferWaterMark;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * A gRPC server for PBJ services on Netty, with one or more {@link PbjListener listeners}.
 *
 * <pre>{@code
 * PbjNettyServer server = PbjNettyServer.builder()
 *         .listener(PbjListener.builder("plain").bind(new InetSocketAddress(50211)).service(myService).build())
 *         .build();
 * server.start();
 * int port = server.port("plain");
 * ...
 * server.stop(Duration.ofSeconds(5));
 * }</pre>
 *
 * <p>A server is started at most once. After {@link #stop} or a failed {@link #start}, build a new one.
 */
public final class PbjNettyServer {
    /** The protocol name reported to {@link GrpcMetrics} for connections and offload pool saturation. */
    private static final String METRICS_TRANSPORT = "grpc";

    /** The lifecycle states of a server. */
    private enum State {
        NEW,
        RUNNING,
        STOPPED
    }

    private final NettyEventLoops configuredEventLoops;
    private final List<PbjListener> listeners;
    private final GrpcMetrics metrics;
    private final CallbackMode callbackMode;
    private final int offloadPoolMaxThreads;
    private final ByteBufAllocator allocator;

    /** Open connections on every listener, so stop can close them. */
    private final Set<Channel> connections = ConcurrentHashMap.newKeySet();

    private volatile State state = State.NEW;
    /** Bound listening channels by listener name, in listener order. Empty unless running. */
    private volatile Map<String, Channel> serverChannels = Map.of();

    private NettyEventLoops eventLoops;
    private OffloadExecutor offloadPool;

    private PbjNettyServer(@NonNull final Builder builder) {
        this.configuredEventLoops = builder.eventLoops;
        this.listeners = List.copyOf(builder.listeners);
        this.metrics = builder.metrics;
        this.callbackMode = builder.callbackMode;
        this.offloadPoolMaxThreads = builder.offloadPoolMaxThreads;
        this.allocator = builder.allocator;
    }

    /**
     * Create a builder.
     *
     * @return a new builder
     */
    @NonNull
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Bind every listener, in order. If any bind fails, the listeners already bound are unbound, everything the
     * server owns is released, and the server cannot be started again.
     *
     * @throws UncheckedIOException if a listener cannot be bound
     * @throws IllegalStateException if the server was already started or stopped
     */
    public synchronized void start() {
        if (state != State.NEW) {
            throw new IllegalStateException("server can only be started once; it is " + state);
        }
        eventLoops =
                configuredEventLoops != null ? configuredEventLoops : NettyEventLoops.owned(NettyTransport.AUTO, 1, 0);
        offloadPool = new OffloadExecutor(offloadPoolMaxThreads, () -> metrics.executorSaturated(METRICS_TRANSPORT));
        final Map<String, Channel> bound = new LinkedHashMap<>();
        for (final PbjListener listener : listeners) {
            final ChannelFuture bind =
                    bootstrap(listener).bind(listener.address()).awaitUninterruptibly();
            if (!bind.isSuccess()) {
                serverChannels = Collections.unmodifiableMap(bound);
                release(Duration.ZERO);
                throw bindFailure(listener, bind.cause());
            }
            bound.put(listener.name(), bind.channel());
        }
        serverChannels = Collections.unmodifiableMap(bound);
        state = State.RUNNING;
    }

    /**
     * Get the port a running listener is bound to, which is useful when it was bound to port 0.
     *
     * @param listenerName the listener's name
     * @return the bound port
     * @throws IllegalStateException if the server is not running
     * @throws IllegalArgumentException if there is no listener with that name
     */
    public int port(@NonNull final String listenerName) {
        requireNonNull(listenerName, "listenerName");
        if (state != State.RUNNING) {
            throw new IllegalStateException("server is not running");
        }
        final Channel channel = serverChannels.get(listenerName);
        if (channel == null) {
            throw new IllegalArgumentException("no listener named '" + listenerName + "'");
        }
        return ((InetSocketAddress) channel.localAddress()).getPort();
    }

    /**
     * Check whether the server is running: started, and not yet stopped.
     *
     * @return true if running
     */
    public boolean isRunning() {
        return state == State.RUNNING;
    }

    /**
     * Stop the server: unbind every listener, send {@code GOAWAY} on every open connection so clients start no new
     * calls, let open calls finish for up to {@code grace}, then close the rest (cancelling their calls), and shut
     * down the offload pool and owned event loops. Shared event loops are left running. Does nothing
     * if already stopped. Must not be called from an event loop thread.
     *
     * @param grace the longest time to wait for open connections and callbacks to finish
     */
    public synchronized void stop(@NonNull final Duration grace) {
        requireNonNull(grace, "grace");
        if (state == State.STOPPED) {
            return;
        }
        release(grace);
    }

    /** Unbind, close connections, and shut down owned resources. Leaves the server stopped. */
    private void release(@NonNull final Duration grace) {
        state = State.STOPPED;
        final long deadline = System.nanoTime() + Math.max(0, grace.toNanos());
        for (final Channel channel : serverChannels.values()) {
            channel.close().awaitUninterruptibly();
        }
        serverChannels = Map.of();
        // GOAWAY every connection so clients stop starting calls, then let open calls finish within the grace.
        final Set<Channel> open = Set.copyOf(connections);
        for (final Channel connection : open) {
            ServerConnections.closeGracefully(connection, remainingMillis(deadline));
        }
        for (final Channel connection : open) {
            connection.closeFuture().awaitUninterruptibly(remainingMillis(deadline));
        }
        for (final Channel connection : new HashSet<>(connections)) {
            // Close the socket itself, skipping the graceful HTTP/2 close.
            final ChannelHandlerContext first = connection.pipeline().firstContext();
            (first != null ? first.close() : connection.close()).awaitUninterruptibly();
        }
        if (offloadPool != null) {
            offloadPool.shutdown(Duration.ofMillis(remainingMillis(deadline)));
        }
        final NettyEventLoops loops = eventLoops != null ? eventLoops : configuredEventLoops;
        if (loops != null) {
            loops.shutdownIfOwned(Duration.ofMillis(remainingMillis(deadline)));
        }
    }

    private static long remainingMillis(final long deadlineNanos) {
        return Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
    }

    /** Create the bootstrap for one listener. */
    private ServerBootstrap bootstrap(@NonNull final PbjListener listener) {
        final SocketSettings socket = listener.socket();
        final PbjTlsConfig tls = listener.tls();
        final Executor callbacks = callbackExecutor(listener);
        final ListenerContext context = new ListenerContext(
                listener,
                listener.router(),
                listener.httpRoutes(),
                callbacks,
                // Route handlers may block, so they never run on an event loop.
                callbacks == GrpcServiceOptions.DIRECT_EXECUTOR ? offloadPool : callbacks,
                metrics,
                allocator,
                tls == null ? null : new ListenerContext.Tls(tls.sslContext(), tls.handshakeTimeout()));
        final ConnectionLimiter limiter = new ConnectionLimiter(socket.maxConnections());
        final ServerBootstrap bootstrap = new ServerBootstrap()
                .group(eventLoops.acceptorGroup(), eventLoops.workerGroup())
                .channel(eventLoops.serverChannelClass())
                .option(ChannelOption.SO_BACKLOG, socket.backlog())
                .option(ChannelOption.ALLOCATOR, allocator)
                .childOption(ChannelOption.TCP_NODELAY, socket.tcpNoDelay())
                .childOption(ChannelOption.SO_KEEPALIVE, socket.keepAlive())
                .childOption(ChannelOption.ALLOCATOR, allocator)
                .childOption(
                        ChannelOption.WRITE_BUFFER_WATER_MARK,
                        new WriteBufferWaterMark(socket.writeBufferLowWaterMark(), socket.writeBufferHighWaterMark()))
                .childHandler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(final Channel channel) {
                        if (limiter.admit(channel)) {
                            connections.add(channel);
                            channel.closeFuture().addListener(_ -> connections.remove(channel));
                            initConnection(channel, context);
                        }
                    }
                });
        // Set on the listening socket so accepted sockets inherit it before the TCP handshake completes.
        if (socket.receiveBufferSize() > 0) {
            bootstrap.option(ChannelOption.SO_RCVBUF, socket.receiveBufferSize());
        }
        if (socket.sendBufferSize() > 0) {
            bootstrap.childOption(ChannelOption.SO_SNDBUF, socket.sendBufferSize());
        }
        return bootstrap;
    }

    /** Build the pipeline of an admitted connection. */
    private static void initConnection(@NonNull final Channel channel, @NonNull final ListenerContext context) {
        final GrpcMetrics connectionMetrics = context.metrics();
        connectionMetrics.connectionOpened(METRICS_TRANSPORT);
        channel.closeFuture().addListener(_ -> connectionMetrics.connectionClosed(METRICS_TRANSPORT));
        ServerConnections.init(channel, context);
    }

    /**
     * Get the number of open connections on every listener.
     *
     * @return the open connection count
     */
    int openConnections() {
        return connections.size();
    }

    /**
     * Resolve the executor for a listener's callbacks: the listener's mode if set, otherwise the server's.
     * {@link CallbackMode#DIRECT} maps to {@link GrpcServiceOptions#DIRECT_EXECUTOR}. The server's own pool only
     * exists once the server has started.
     */
    @NonNull
    Executor callbackExecutor(@NonNull final PbjListener listener) {
        final CallbackMode mode = listener.callbackMode() != null ? listener.callbackMode() : callbackMode;
        return switch (mode) {
            case CallbackMode.Direct _ -> GrpcServiceOptions.DIRECT_EXECUTOR;
            case CallbackMode.Offload offload -> offload.executor() != null ? offload.executor() : offloadPool;
        };
    }

    private static UncheckedIOException bindFailure(@NonNull final PbjListener listener, final Throwable cause) {
        final String message = "Failed to bind listener '" + listener.name() + "' to " + listener.address();
        if (cause instanceof final IOException io) {
            return new UncheckedIOException(message, io);
        }
        return new UncheckedIOException(new IOException(message, cause));
    }

    /** Builds a {@link PbjNettyServer}. */
    public static final class Builder {
        private final List<PbjListener> listeners = new ArrayList<>();
        private NettyEventLoops eventLoops;
        private GrpcMetrics metrics = GrpcMetrics.NOOP;
        private CallbackMode callbackMode = CallbackMode.OFFLOAD_DEFAULT;
        private int offloadPoolMaxThreads = 4096;
        private ByteBufAllocator allocator = ByteBufAllocator.DEFAULT;

        private Builder() {}

        /**
         * Set the event loops. Default: owned loops created at start with {@link NettyTransport#AUTO}, one acceptor
         * thread and Netty's default worker thread count.
         *
         * @param eventLoops the event loops; owned loops are shut down when the server stops, shared ones are not
         * @return this builder
         */
        @NonNull
        public Builder eventLoops(@NonNull final NettyEventLoops eventLoops) {
            this.eventLoops = requireNonNull(eventLoops, "eventLoops");
            return this;
        }

        /**
         * Add a listener. At least one is required.
         *
         * @param listener the listener; its name must be unique within the server
         * @return this builder
         */
        @NonNull
        public Builder listener(@NonNull final PbjListener listener) {
            listeners.add(requireNonNull(listener, "listener"));
            return this;
        }

        /**
         * Set the metrics listener. Default {@link GrpcMetrics#NOOP}.
         *
         * @param metrics the metrics listener
         * @return this builder
         */
        @NonNull
        public Builder metrics(@NonNull final GrpcMetrics metrics) {
            this.metrics = requireNonNull(metrics, "metrics");
            return this;
        }

        /**
         * Set where application callbacks run, for listeners that do not set their own. Default
         * {@link CallbackMode#OFFLOAD_DEFAULT}.
         *
         * @param callbackMode the callback mode
         * @return this builder
         */
        @NonNull
        public Builder callbackMode(@NonNull final CallbackMode callbackMode) {
            this.callbackMode = requireNonNull(callbackMode, "callbackMode");
            return this;
        }

        /**
         * Set the most threads in the server's own callback pool ({@link CallbackMode#OFFLOAD_DEFAULT}). Past the
         * limit, callbacks queue. Default 4096.
         *
         * @param maxThreads the thread limit
         * @return this builder
         */
        @NonNull
        public Builder offloadPoolMaxThreads(final int maxThreads) {
            if (maxThreads <= 0) {
                throw new IllegalArgumentException("offloadPoolMaxThreads must be positive");
            }
            this.offloadPoolMaxThreads = maxThreads;
            return this;
        }

        /**
         * Set the buffer allocator. Default {@link ByteBufAllocator#DEFAULT}, Netty's pooled allocator.
         *
         * @param allocator the allocator
         * @return this builder
         */
        @NonNull
        public Builder allocator(@NonNull final ByteBufAllocator allocator) {
            this.allocator = requireNonNull(allocator, "allocator");
            return this;
        }

        /**
         * Build the server.
         *
         * @return the server, not yet started
         * @throws IllegalStateException if there are no listeners
         * @throws IllegalArgumentException if two listeners have the same name
         */
        @NonNull
        public PbjNettyServer build() {
            if (listeners.isEmpty()) {
                throw new IllegalStateException("server has no listeners");
            }
            final Set<String> names = new HashSet<>();
            for (final PbjListener listener : listeners) {
                if (!names.add(listener.name())) {
                    throw new IllegalArgumentException("duplicate listener name '" + listener.name() + "'");
                }
            }
            return new PbjNettyServer(this);
        }
    }
}
