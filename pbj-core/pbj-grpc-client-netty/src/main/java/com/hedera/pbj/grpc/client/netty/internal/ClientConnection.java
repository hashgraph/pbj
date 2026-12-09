// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.client.GrpcClientCall;
import com.hedera.pbj.grpc.common.client.GrpcClientCallConfig;
import com.hedera.pbj.grpc.common.server.DeadlineScheduler;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.grpc.GrpcCall;
import com.hedera.pbj.runtime.grpc.Pipeline;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;

/**
 * The one HTTP/2 connection of a client, and its calls. Opened lazily by the first call, and opened again by the next
 * call after it fails, closes, or the server sends {@code GOAWAY}. Each call is a stream on it, opened on the event
 * loop by writing the request headers. A call whose stream never reached the server, because its connection got
 * {@code GOAWAY} or closed first, moves to the next connection. Thread-safe.
 *
 * <p>Every connection of the client uses the same event loop, picked from the group once, so a call keeps its event
 * loop, callback executor and deadline when it moves to a new connection.
 *
 * <p>Connecting never blocks the caller or an event loop: the host name is resolved on a common pool thread, and the
 * TCP connect, TLS handshake or h2c upgrade, and HTTP/2 setup run on the event loop. Calls created off the event loop
 * wait for it.
 */
public final class ClientConnection {
    private static final System.Logger LOGGER = System.getLogger(ClientConnection.class.getName());

    private final ClientSettings settings;
    private final GrpcClientCallConfig callConfig;
    private final Executor callbackExecutor;
    private final EventLoop eventLoop;
    private final Class<? extends Channel> channelClass;

    /** The executor for direct callbacks, shared by every call, or null if callbacks are offloaded. */
    @Nullable
    private final Executor streamCallbacks;

    private final DeadlineScheduler deadlines;

    /** Streams of calls that have not finished, so {@link #close()} can cancel them. */
    private final Set<NettyClientStream> openStreams = ConcurrentHashMap.newKeySet();

    /** Every open channel, so {@link #close()} can close them all. */
    private final Set<Channel> channels = ConcurrentHashMap.newKeySet();

    private final Object lock = new Object();

    /** The current connection, or the attempt to open it. Guarded by {@link #lock}. */
    private Attempt current;

    /** Set under {@link #lock}. */
    private volatile boolean closed;

    /**
     * Create a connection; nothing connects until the first call.
     *
     * @param settings the client settings
     * @param callConfig the settings of each call
     * @param callbackExecutor where reply callbacks run: {@link GrpcServiceOptions#DIRECT_EXECUTOR} for the event
     *     loop, otherwise an executor used one call's callbacks at a time
     * @param group the event loop group; one of its event loops runs every connection of the client
     * @param channelClass the socket channel class matching the group
     */
    public ClientConnection(
            @NonNull final ClientSettings settings,
            @NonNull final GrpcClientCallConfig callConfig,
            @NonNull final Executor callbackExecutor,
            @NonNull final EventLoopGroup group,
            @NonNull final Class<? extends Channel> channelClass) {
        this.settings = requireNonNull(settings);
        this.callConfig = requireNonNull(callConfig);
        this.callbackExecutor = requireNonNull(callbackExecutor);
        this.eventLoop = requireNonNull(group).next();
        this.channelClass = requireNonNull(channelClass);
        this.streamCallbacks = callbackExecutor == GrpcServiceOptions.DIRECT_EXECUTOR ? directOn(eventLoop) : null;
        this.deadlines = deadlinesOn(eventLoop);
    }

    /**
     * Create and start a call on this connection, opening the connection if needed. Blocks until it is open, at most
     * the connect timeout, unless called on an event loop. If opening fails, the call fails with
     * {@code UNAVAILABLE}.
     *
     * @param fullMethodName the service and method name
     * @param requestCodec the codec for requests
     * @param replyCodec the codec for replies
     * @param pipeline the pipeline that receives replies
     * @param metadata the request metadata, or null
     * @param deadline the call deadline, or null for none
     * @param <RequestT> the request type
     * @param <ReplyT> the reply type
     * @return the call
     * @throws IllegalStateException if the connection was closed
     * @throws IllegalArgumentException if a metadata name starts with {@code "grpc-"}
     */
    @NonNull
    public <RequestT, ReplyT> GrpcCall<RequestT, ReplyT> createCall(
            @NonNull final String fullMethodName,
            @NonNull final Codec<RequestT> requestCodec,
            @NonNull final Codec<ReplyT> replyCodec,
            @NonNull final Pipeline<ReplyT> pipeline,
            @Nullable final Map<String, String> metadata,
            @Nullable final Duration deadline) {
        final Attempt attempt = acquire();
        final NettyClientStream stream =
                new NettyClientStream(eventLoop, callbackExecutor(), settings, openStreams::remove, this::redispatch);
        final GrpcClientCall<RequestT, ReplyT> call = new GrpcClientCall<>(
                fullMethodName, requestCodec, replyCodec, pipeline, metadata, callConfig, deadline, deadlines, stream);
        stream.bind(call);
        openStreams.add(stream);
        try {
            call.start();
        } catch (final RuntimeException e) {
            // Invalid metadata: nothing was sent.
            openStreams.remove(stream);
            throw e;
        }
        attempt.ready.whenComplete(stream::connected);
        if (closed) {
            // Closed while this call was created; close() may have missed it.
            call.cancel();
        }
        if (!attempt.ready.isDone() && !NettyThreads.isEventLoop()) {
            attempt.awaitReady();
        }
        return call;
    }

    /**
     * Find a new connection for a stream that never reached the server, and attach the stream to it. Called on the
     * event loop; never blocks. If the client is closed, the stream fails.
     */
    private void redispatch(@NonNull final NettyClientStream stream) {
        final Attempt attempt;
        try {
            attempt = acquire();
        } catch (final IllegalStateException e) {
            stream.connected(null, new ClosedChannelException());
            return;
        }
        attempt.ready.whenComplete(stream::connected);
    }

    /**
     * The executor for one call's reply callbacks. Direct callbacks always run on the event loop: one submitted from
     * another thread, such as the error after a cancel, is handed to the event loop, so the event loop never waits for
     * application code running elsewhere. Other executors are used one call's callbacks at a time.
     */
    @NonNull
    private Executor callbackExecutor() {
        return streamCallbacks != null ? streamCallbacks : new SerialExecutor(callbackExecutor, eventLoop);
    }

    /** Runs tasks on the event loop, at once when already on it. */
    @NonNull
    private static Executor directOn(@NonNull final EventLoop eventLoop) {
        return task -> {
            if (eventLoop.inEventLoop()) {
                task.run();
            } else {
                eventLoop.execute(task);
            }
        };
    }

    /** Deadlines run on the call's event loop. */
    @NonNull
    private static DeadlineScheduler deadlinesOn(@NonNull final EventLoop eventLoop) {
        return (delayNanos, task) -> {
            try {
                final ScheduledFuture<?> future = eventLoop.schedule(task, delayNanos, TimeUnit.NANOSECONDS);
                return () -> future.cancel(false);
            } catch (final RejectedExecutionException e) {
                // The event loop has stopped; the call fails as it cannot connect.
                return () -> {};
            }
        };
    }

    /**
     * Get the connection for a new call: the current one if it is usable or still connecting, otherwise a new
     * attempt. Never blocks.
     */
    @NonNull
    private Attempt acquire() {
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException("The client is closed");
            }
            if (current == null || !current.isUsable()) {
                current = connect();
            }
            return current;
        }
    }

    /**
     * Get the number of open channels: the current connection plus any older ones still finishing calls.
     *
     * @return the open channel count
     */
    public int openChannels() {
        return channels.size();
    }

    /**
     * Cancel every open call, so its reply pipeline gets {@code onError(GrpcException(CANCELLED))}, then close every
     * channel and fail an attempt still connecting. Later calls throw {@link IllegalStateException}.
     */
    public void close() {
        final Attempt attempt;
        synchronized (lock) {
            closed = true;
            attempt = current;
        }
        for (final NettyClientStream stream : openStreams) {
            stream.cancelCall();
        }
        if (attempt != null) {
            attempt.ready.completeExceptionally(new ClosedChannelException());
        }
        for (final Channel channel : channels) {
            channel.close();
        }
    }

    /** Start a new connection. */
    @NonNull
    private Attempt connect() {
        final Attempt attempt = new Attempt();
        final long connectTimeoutMillis = Math.max(1, settings.connectTimeout().toMillis());
        try {
            // One deadline for name resolution, TCP, TLS or h2c upgrade, and HTTP/2 together.
            final ScheduledFuture<?> timeout = eventLoop.schedule(
                    () -> attempt.ready.completeExceptionally(
                            new ConnectTimeoutException("Connecting timed out after " + settings.connectTimeout())),
                    connectTimeoutMillis,
                    TimeUnit.MILLISECONDS);
            attempt.ready.whenComplete((handler, error) -> timeout.cancel(false));
        } catch (final RejectedExecutionException e) {
            // The event loop group was shut down.
            attempt.ready.completeExceptionally(e);
            return attempt;
        }
        // Resolving a host name may block, and the caller may be an event loop or hold the lock: do it elsewhere.
        CompletableFuture.supplyAsync(this::resolve).whenComplete((address, error) -> {
            if (error != null) {
                attempt.ready.completeExceptionally(error);
            } else {
                connect(attempt, address, connectTimeoutMillis);
            }
        });
        return attempt;
    }

    @NonNull
    private InetSocketAddress resolve() {
        return new InetSocketAddress(settings.host(), settings.port());
    }

    private void connect(
            @NonNull final Attempt attempt, @NonNull final InetSocketAddress address, final long connectTimeoutMillis) {
        if (address.isUnresolved()) {
            attempt.ready.completeExceptionally(new UnknownHostException(settings.host()));
            return;
        }
        if (attempt.ready.isDone()) {
            // Timed out or closed while resolving.
            return;
        }
        // Ready once the server's SETTINGS arrive, so calls never exceed its stream limit before it is known.
        final ClientHttp2Handler handler = ClientHttp2Handler.create(settings, attempt::complete);
        final Bootstrap bootstrap = new Bootstrap()
                .group(eventLoop)
                .channel(channelClass)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) Math.min(Integer.MAX_VALUE, connectTimeoutMillis))
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.ALLOCATOR, settings.allocator())
                .handler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(@NonNull final Channel channel) {
                        if (settings.sslContext() != null) {
                            // HTTP/2 is added once the handshake has agreed on it, so the preface is never sent
                            // before TLS is up.
                            channel.pipeline().addLast(newSslHandler(channel), new HandshakeGuard());
                        } else if (settings.priorKnowledge()) {
                            channel.pipeline().addLast(handler);
                        } else {
                            // Fails the attempt if the server does not switch to HTTP/2.
                            H2cUpgrader.install(channel.pipeline(), handler, settings.authority(), attempt.ready);
                        }
                    }
                });
        final ChannelFuture connected;
        try {
            connected = bootstrap.connect(address);
        } catch (final RuntimeException e) {
            // For example, the event loop group was shut down.
            attempt.ready.completeExceptionally(e);
            return;
        }
        final Channel channel = connected.channel();
        channels.add(channel);
        channel.closeFuture().addListener((ChannelFutureListener) _ -> {
            channels.remove(channel);
            attempt.ready.completeExceptionally(new ClosedChannelException());
        });
        // On failure, including a timeout or the client closing, the channel is closed.
        attempt.ready.whenComplete((ready, error) -> {
            if (error != null) {
                channel.close();
            }
        });
        connected.addListener((ChannelFutureListener) future -> {
            if (!future.isSuccess()) {
                attempt.ready.completeExceptionally(future.cause());
                return;
            }
            if (settings.sslContext() == null) {
                // HTTP/2 starts at once, or after the h2c upgrade.
                return;
            }
            final SslHandler ssl = channel.pipeline().get(SslHandler.class);
            ssl.handshakeFuture().addListener(handshake -> {
                if (!handshake.isSuccess()) {
                    attempt.ready.completeExceptionally(handshake.cause());
                } else if (!ApplicationProtocolNames.HTTP_2.equals(ssl.applicationProtocol())) {
                    attempt.ready.completeExceptionally(
                            new IOException("The server did not agree to HTTP/2 with TLS ALPN"));
                } else if (!attempt.ready.isDone()) {
                    channel.pipeline().replace(HandshakeGuard.class, null, handler);
                }
            });
        });
    }

    /** A TLS handler for the server name, checking the certificate's host name if asked. */
    @NonNull
    private SslHandler newSslHandler(@NonNull final Channel channel) {
        final SslHandler handler = requireNonNull(settings.sslContext())
                .newHandler(channel.alloc(), settings.tlsServerName(), settings.port());
        if (settings.hostnameVerification()) {
            // A context over the application's own SSLContext does not set this itself.
            final SSLEngine engine = handler.engine();
            final SSLParameters parameters = engine.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            engine.setSSLParameters(parameters);
        }
        handler.setHandshakeTimeoutMillis(0); // covered by the connect timeout
        return handler;
    }

    /**
     * Ends the pipeline while the TLS handshake runs, until HTTP/2 replaces it: a failed handshake is reported to the
     * calls waiting for the connection, so its exception needs no other handling here.
     */
    private static final class HandshakeGuard extends ChannelInboundHandlerAdapter {
        @Override
        public void exceptionCaught(final ChannelHandlerContext context, final Throwable cause) {
            LOGGER.log(DEBUG, "gRPC client TLS handshake failed", cause);
            context.close();
        }
    }

    /** One attempt to open the connection, and the connection once open. */
    private static final class Attempt {
        private final CompletableFuture<ClientHttp2Handler> ready = new CompletableFuture<>();

        /**
         * Wait until the connection is open or has failed, which the connect timeout bounds. Must not be called on an
         * event loop. A failure is not thrown: it is reported to each call.
         */
        void awaitReady() {
            try {
                ready.get();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (final ExecutionException e) {
                LOGGER.log(DEBUG, "gRPC client failed to connect", e.getCause());
            }
        }

        private void complete(@NonNull final ClientHttp2Handler handler) {
            ready.complete(handler);
        }

        private boolean isUsable() {
            if (!ready.isDone()) {
                return true;
            }
            if (ready.isCompletedExceptionally()) {
                return false;
            }
            final ClientHttp2Handler handler = ready.getNow(null);
            return handler != null && handler.isUsable();
        }
    }
}
