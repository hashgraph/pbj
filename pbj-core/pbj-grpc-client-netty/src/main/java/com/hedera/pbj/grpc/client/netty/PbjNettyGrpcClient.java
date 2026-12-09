// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.client.netty.internal.ClientConnection;
import com.hedera.pbj.grpc.client.netty.internal.ClientSettings;
import com.hedera.pbj.grpc.client.netty.internal.NettyThreads;
import com.hedera.pbj.grpc.client.netty.internal.OffloadExecutor;
import com.hedera.pbj.grpc.client.netty.internal.Transports;
import com.hedera.pbj.grpc.common.client.GrpcClientCallConfig;
import com.hedera.pbj.grpc.common.compression.GrpcCompressionRegistry;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.grpc.GrpcCall;
import com.hedera.pbj.runtime.grpc.GrpcClient;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.Pipeline;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.ssl.SslContext;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLException;

/**
 * A gRPC client for PBJ services built directly on Netty, with no {@code io.grpc} or Helidon dependency.
 *
 * <p>All calls share one HTTP/2 connection, opened by the first call and opened again by the next call after it fails
 * or closes. The client is safe to use from any number of threads: Netty's event loop owns the connection's state.
 * {@link #createCall} blocks until the connection is open, at most the connect timeout, except on any Netty event
 * loop, where it never blocks; if connecting fails, the call's reply pipeline gets
 * {@code onError(GrpcException(UNAVAILABLE))}.
 *
 * <p>A call whose request never reached the server, because the connection received {@code GOAWAY} or closed before
 * the call's request headers were written, moves to a new connection instead of failing. A call that may have reached
 * the server is never sent again: if its connection is lost it fails with {@code UNAVAILABLE}.
 *
 * <p>Replies are delivered on the client's own pool of platform threads by default, one call's callbacks at a time
 * and in order. With {@link Builder#callbackExecutor} set to {@link #DIRECT_CALLBACKS}, every reply callback,
 * including the error after {@link GrpcCall#cancel()} from another thread, runs on the event loop and must never
 * block.
 *
 * <p>{@link #close()} cancels every open call, so each reply pipeline gets {@code onError(GrpcException(CANCELLED))},
 * then closes the connection. Event loops given with {@link Builder#eventLoopGroup} are not shut down.
 */
public final class PbjNettyGrpcClient implements GrpcClient {
    static {
        GrpcCompressionRegistry.initialize();
    }

    /**
     * Pass to {@link Builder#callbackExecutor} to run reply callbacks directly on the event loop, where they must never
     * block. The same executor as {@link GrpcServiceOptions#DIRECT_EXECUTOR}.
     */
    public static final Executor DIRECT_CALLBACKS = GrpcServiceOptions.DIRECT_EXECUTOR;

    /** The most threads of the client's own callback pool. */
    private static final int OFFLOAD_POOL_MAX_THREADS = 4096;

    /** How long {@link #close()} waits for an owned event loop to stop. */
    private static final long OWNED_LOOP_SHUTDOWN_MILLIS = 5_000;

    private final EventLoopGroup group;
    private final boolean ownsGroup;
    private final ClientConnection connection;

    /** The client's own callback pool, if the builder gave no executor. */
    @Nullable
    private final OffloadExecutor ownedPool;

    private final AtomicBoolean closed = new AtomicBoolean();

    private PbjNettyGrpcClient(@NonNull final Builder builder) {
        final SslContext sslContext;
        try {
            sslContext = builder.tls.toNettyContext(builder.hostnameVerification);
        } catch (final SSLException e) {
            throw new IllegalArgumentException("Invalid TLS configuration: " + e.getMessage(), e);
        }
        final String authority = builder.authority != null ? builder.authority : authority(builder.host, builder.port);
        final ClientSettings settings = new ClientSettings(
                builder.host,
                builder.port,
                authority,
                hostOf(authority),
                sslContext,
                builder.tls.verifiesHostname(builder.hostnameVerification),
                builder.priorKnowledge || builder.tls.isEnabled(),
                builder.connectTimeout,
                builder.initialWindowSize,
                builder.maxFrameSize,
                builder.maxHeaderListSize,
                builder.keepAliveInterval,
                builder.keepAliveTimeout,
                builder.idleTimeout,
                builder.writeTimeout,
                builder.maxPendingOutboundBytesPerStream,
                builder.allocator);
        final GrpcClientCallConfig callConfig = new GrpcClientCallConfig(
                authority,
                builder.contentType,
                builder.encoding,
                builder.acceptEncodings,
                builder.maxIncomingMessageSize,
                builder.maxFieldSize);
        final Class<? extends Channel> channelClass;
        if (builder.eventLoopGroup != null) {
            this.group = builder.eventLoopGroup;
            channelClass = requireNonNull(builder.channelClass);
            this.ownsGroup = false;
        } else {
            final Transports.EventLoops loops = Transports.create(builder.transport);
            this.group = loops.group();
            channelClass = loops.channelClass();
            this.ownsGroup = true;
        }
        // Reply callbacks run directly, on the caller's executor, or on the client's own pool.
        final Executor callbackExecutor;
        if (builder.callbackExecutor == null) {
            this.ownedPool = new OffloadExecutor(OFFLOAD_POOL_MAX_THREADS);
            callbackExecutor = ownedPool;
        } else {
            this.ownedPool = null;
            callbackExecutor = builder.callbackExecutor;
        }
        this.connection = new ClientConnection(settings, callConfig, callbackExecutor, group, channelClass);
    }

    /**
     * Start building a client.
     *
     * @return a new builder
     */
    @NonNull
    public static Builder builder() {
        return new Builder();
    }

    @Override
    public <RequestT, ReplyT> GrpcCall<RequestT, ReplyT> createCall(
            @NonNull final String fullMethodName,
            @NonNull final Codec<RequestT> requestCodec,
            @NonNull final Codec<ReplyT> replyCodec,
            @NonNull final Pipeline<ReplyT> pipeline,
            @Nullable final Map<String, String> metadata) {
        return createCall(fullMethodName, requestCodec, replyCodec, pipeline, metadata, null);
    }

    /**
     * Create a call with an optional deadline. The deadline is sent to the server in {@code grpc-timeout}; when it
     * expires the stream is reset and the reply pipeline gets {@code onError(GrpcException(DEADLINE_EXCEEDED))}.
     *
     * @param fullMethodName the service and method name, such as {@code "pkg.Service/Method"}
     * @param requestCodec the codec for requests
     * @param replyCodec the codec for replies
     * @param pipeline the pipeline that receives replies
     * @param metadata the request metadata; names must not start with {@code "grpc-"}
     * @param deadline the deadline from now, or null for none
     * @return the call
     * @throws IllegalStateException if the client is closed
     */
    @Override
    public <RequestT, ReplyT> GrpcCall<RequestT, ReplyT> createCall(
            @NonNull final String fullMethodName,
            @NonNull final Codec<RequestT> requestCodec,
            @NonNull final Codec<ReplyT> replyCodec,
            @NonNull final Pipeline<ReplyT> pipeline,
            @Nullable final Map<String, String> metadata,
            @Nullable final Duration deadline) {
        requireNonNull(fullMethodName, "fullMethodName");
        requireNonNull(requestCodec, "requestCodec");
        requireNonNull(replyCodec, "replyCodec");
        requireNonNull(pipeline, "pipeline");
        return connection.createCall(fullMethodName, requestCodec, replyCodec, pipeline, metadata, deadline);
    }

    /**
     * Close the client: cancel every open call, so its reply pipeline gets {@code onError(GrpcException(CANCELLED))},
     * then close the connection. An owned event loop and callback pool are shut down; shared event loops are not.
     * Calls created afterwards throw {@link IllegalStateException}.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        // Cancels every open call, then closes the connection.
        connection.close();
        if (ownedPool != null) {
            ownedPool.shutdown();
        }
        if (ownsGroup) {
            final var terminated = group.shutdownGracefully(0, OWNED_LOOP_SHUTDOWN_MILLIS, TimeUnit.MILLISECONDS);
            if (!NettyThreads.isEventLoop()) {
                terminated.awaitUninterruptibly(OWNED_LOOP_SHUTDOWN_MILLIS);
            }
        }
    }

    /** The number of open connections, for tests. */
    int connectionCount() {
        return connection.openChannels();
    }

    @NonNull
    private static String authority(@NonNull final String host, final int port) {
        return (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port;
    }

    /** The host part of an authority, without any port or IPv6 brackets. */
    @NonNull
    private static String hostOf(@NonNull final String authority) {
        if (authority.startsWith("[")) {
            final int end = authority.indexOf(']');
            return end > 0 ? authority.substring(1, end) : authority;
        }
        final int colon = authority.lastIndexOf(':');
        return colon >= 0 && authority.indexOf(':') == colon ? authority.substring(0, colon) : authority;
    }

    /** Builds a {@link PbjNettyGrpcClient}. */
    public static final class Builder {
        private String host;
        private int port;
        private PbjClientTls tls = PbjClientTls.disabled();
        private boolean hostnameVerification = true;
        private boolean priorKnowledge = true;

        @Nullable
        private String authority;

        private String contentType = "application/grpc";
        private String encoding = GrpcCompression.IDENTITY;
        private Set<String> acceptEncodings = GrpcCompression.getDecompressorNames();
        private Duration connectTimeout = Duration.ofSeconds(10);

        @Nullable
        private Duration idleTimeout;

        private int initialWindowSize = 1024 * 1024;
        private int maxFrameSize = 16_384;
        private int maxHeaderListSize = 8192;

        @Nullable
        private Duration keepAliveInterval;

        @Nullable
        private Duration keepAliveTimeout;

        private int maxIncomingMessageSize = 4 * 1024 * 1024;
        private int maxFieldSize = Codec.DEFAULT_MAX_SIZE;
        private Duration writeTimeout = Duration.ofSeconds(10);
        private int maxPendingOutboundBytesPerStream = 4 * 1024 * 1024;

        @Nullable
        private Executor callbackExecutor;

        @Nullable
        private EventLoopGroup eventLoopGroup;

        @Nullable
        private Class<? extends Channel> channelClass;

        private ClientTransport transport = ClientTransport.AUTO;
        private ByteBufAllocator allocator = ByteBufAllocator.DEFAULT;

        private Builder() {}

        /**
         * Set the server to connect to. Required.
         *
         * @param host the host name or address
         * @param port the port
         * @return this builder
         */
        @NonNull
        public Builder target(@NonNull final String host, final int port) {
            requireNonNull(host, "host");
            if (host.isBlank()) {
                throw new IllegalArgumentException("host must not be blank");
            }
            if (port <= 0 || port > 65535) {
                throw new IllegalArgumentException("port must be 1 to 65535");
            }
            this.host = host;
            this.port = port;
            return this;
        }

        /**
         * Set how the connection is secured. Default {@link PbjClientTls#disabled()}, plaintext.
         *
         * @param tls the TLS mode
         * @return this builder
         */
        @NonNull
        public Builder tls(@NonNull final PbjClientTls tls) {
            this.tls = requireNonNull(tls, "tls");
            return this;
        }

        /**
         * Set whether the server certificate must match the host of the authority. Default true. Never checked with
         * {@link PbjClientTls#insecureTrustAll()}.
         *
         * @param verify whether to check the host name
         * @return this builder
         */
        @NonNull
        public Builder hostnameVerification(final boolean verify) {
            this.hostnameVerification = verify;
            return this;
        }

        /**
         * Set whether a plaintext connection starts HTTP/2 at once (prior knowledge), or upgrades from HTTP/1.1 with
         * {@code Upgrade: h2c}: the client then sends {@code OPTIONS *} with the upgrade headers when it connects, and
         * the connection fails if the server does not switch to HTTP/2. Default true. TLS connections always use
         * ALPN.
         *
         * @param priorKnowledge true for prior knowledge, false to upgrade
         * @return this builder
         */
        @NonNull
        public Builder priorKnowledge(final boolean priorKnowledge) {
            this.priorKnowledge = priorKnowledge;
            return this;
        }

        /**
         * Set the {@code :authority} of requests, also the name checked against a TLS server certificate. Default
         * {@code host:port} of the target.
         *
         * @param authority the authority
         * @return this builder
         */
        @NonNull
        public Builder authority(@NonNull final String authority) {
            this.authority = requireNonNull(authority, "authority");
            return this;
        }

        /**
         * Set the request {@code content-type}. Default {@code application/grpc}.
         *
         * @param contentType the content type, such as {@code application/grpc+proto}
         * @return this builder
         */
        @NonNull
        public Builder contentType(@NonNull final String contentType) {
            this.contentType = requireNonNull(contentType, "contentType");
            return this;
        }

        /**
         * Set the compression of request messages, such as {@code gzip} or {@code zstd}. Default {@code identity}.
         * A name with no registered compressor sends uncompressed.
         *
         * @param encoding the compression name
         * @return this builder
         */
        @NonNull
        public Builder encoding(@NonNull final String encoding) {
            this.encoding = requireNonNull(encoding, "encoding");
            return this;
        }

        /**
         * Set the compressions accepted for reply messages. Default every registered decompressor.
         *
         * @param acceptEncodings the compression names
         * @return this builder
         */
        @NonNull
        public Builder acceptEncodings(@NonNull final Set<String> acceptEncodings) {
            this.acceptEncodings = Set.copyOf(requireNonNull(acceptEncodings, "acceptEncodings"));
            return this;
        }

        /**
         * Set the longest time to open the connection, including the TLS handshake. Default 10 seconds.
         *
         * @param timeout the connect timeout
         * @return this builder
         */
        @NonNull
        public Builder connectTimeout(@NonNull final Duration timeout) {
            this.connectTimeout = positive(timeout, "connectTimeout");
            return this;
        }

        /**
         * Set how long a call may receive nothing from the server before it fails with {@code UNAVAILABLE} and its
         * stream is reset. Default null, off, so quiet long-lived streams stay open; liveness is checked with
         * {@link #keepAlive} instead.
         *
         * @param timeout the idle timeout, or null for none
         * @return this builder
         */
        @NonNull
        public Builder idleTimeout(@Nullable final Duration timeout) {
            this.idleTimeout = timeout == null ? null : positive(timeout, "idleTimeout");
            return this;
        }

        /**
         * Set the HTTP/2 flow-control window of each stream and of the connection. Default 1 MiB.
         *
         * @param bytes the window size
         * @return this builder
         */
        @NonNull
        public Builder initialWindowSize(final int bytes) {
            if (bytes <= 0) {
                throw new IllegalArgumentException("initialWindowSize must be positive");
            }
            this.initialWindowSize = bytes;
            return this;
        }

        /**
         * Set the largest HTTP/2 frame the client accepts, 16384 to 16777215. Default 16384.
         *
         * @param bytes the maximum frame size
         * @return this builder
         */
        @NonNull
        public Builder maxFrameSize(final int bytes) {
            if (bytes < 16_384 || bytes > 16_777_215) {
                throw new IllegalArgumentException("maxFrameSize must be 16384 to 16777215");
            }
            this.maxFrameSize = bytes;
            return this;
        }

        /**
         * Set the largest response header list the client accepts. Default 8192.
         *
         * @param bytes the maximum header list size
         * @return this builder
         */
        @NonNull
        public Builder maxHeaderListSize(final int bytes) {
            if (bytes <= 0) {
                throw new IllegalArgumentException("maxHeaderListSize must be positive");
            }
            this.maxHeaderListSize = bytes;
            return this;
        }

        /**
         * Ping the server when the connection has been quiet for {@code interval} while calls are open, and fail the
         * connection and its calls with {@code UNAVAILABLE} if nothing is received within {@code timeout}. Default
         * off. The server must allow pings this often, or it may close the connection.
         *
         * @param interval how long the connection may be quiet before a ping
         * @param timeout how long to wait for an answer
         * @return this builder
         */
        @NonNull
        public Builder keepAlive(@NonNull final Duration interval, @NonNull final Duration timeout) {
            this.keepAliveInterval = positive(interval, "interval");
            this.keepAliveTimeout = positive(timeout, "timeout");
            return this;
        }

        /**
         * Set the largest reply message, compressed or not; a larger reply fails the call with
         * {@code RESOURCE_EXHAUSTED}. Default 4 MiB.
         *
         * @param bytes the maximum message size
         * @return this builder
         */
        @NonNull
        public Builder maxIncomingMessageSize(final int bytes) {
            if (bytes <= 0) {
                throw new IllegalArgumentException("maxIncomingMessageSize must be positive");
            }
            this.maxIncomingMessageSize = bytes;
            return this;
        }

        /**
         * Set the largest length-delimited field (string, bytes, embedded message or packed repeated field) of a reply,
         * passed to the reply codec as its maximum size; a reply with a larger field fails the call with
         * {@code INTERNAL}. The same setting as the Helidon client's {@code maxSize}. Default
         * {@link Codec#DEFAULT_MAX_SIZE}.
         *
         * @param bytes the maximum field size
         * @return this builder
         */
        @NonNull
        public Builder maxFieldSize(final int bytes) {
            if (bytes <= 0) {
                throw new IllegalArgumentException("maxFieldSize must be positive");
            }
            this.maxFieldSize = bytes;
            return this;
        }

        /**
         * Set how long {@code sendRequest} may wait while the server is not reading before the call fails with
         * {@code UNAVAILABLE}. Default 10 seconds.
         *
         * @param timeout the write timeout
         * @return this builder
         */
        @NonNull
        public Builder writeTimeout(@NonNull final Duration timeout) {
            this.writeTimeout = positive(timeout, "writeTimeout");
            return this;
        }

        /**
         * Set how many request bytes of one call may wait to be written before {@code sendRequest} waits. Default
         * 4 MiB.
         *
         * @param bytes the limit
         * @return this builder
         */
        @NonNull
        public Builder maxPendingOutboundBytesPerStream(final int bytes) {
            if (bytes <= 0) {
                throw new IllegalArgumentException("maxPendingOutboundBytesPerStream must be positive");
            }
            this.maxPendingOutboundBytesPerStream = bytes;
            return this;
        }

        /**
         * Set where reply callbacks run. Default null: the client's own pool of platform threads (at most 4096,
         * tasks queue past that), one call's callbacks at a time. {@link #DIRECT_CALLBACKS} runs them on the event loop,
         * where they must never block. Any other executor is used one call's callbacks at a time.
         *
         * @param executor the executor, or null for the client's own pool
         * @return this builder
         */
        @NonNull
        public Builder callbackExecutor(@Nullable final Executor executor) {
            this.callbackExecutor = executor;
            return this;
        }

        /**
         * Use a shared event loop group, which {@link #close()} does not shut down. The channel class must match the
         * group's transport.
         *
         * @param group the event loop group
         * @param channelClass the socket channel class, such as {@code NioSocketChannel.class}
         * @return this builder
         */
        @NonNull
        public Builder eventLoopGroup(
                @NonNull final EventLoopGroup group, @NonNull final Class<? extends Channel> channelClass) {
            this.eventLoopGroup = requireNonNull(group, "group");
            this.channelClass = requireNonNull(channelClass, "channelClass");
            return this;
        }

        /**
         * Use an event loop of the client's own, with this transport, shut down by {@link #close()}. Default
         * {@link ClientTransport#AUTO}. Ignored if {@link #eventLoopGroup} is set.
         *
         * @param transport the transport
         * @return this builder
         */
        @NonNull
        public Builder transport(@NonNull final ClientTransport transport) {
            this.transport = requireNonNull(transport, "transport");
            return this;
        }

        /**
         * Set the buffer allocator. Default {@link ByteBufAllocator#DEFAULT}.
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
         * Build the client. Nothing connects until the first call.
         *
         * @return the client
         * @throws IllegalStateException if no target is set, or the transport is not available
         * @throws IllegalArgumentException if the TLS configuration is invalid
         */
        @NonNull
        public PbjNettyGrpcClient build() {
            if (host == null) {
                throw new IllegalStateException("target(host, port) is required");
            }
            return new PbjNettyGrpcClient(this);
        }

        @NonNull
        private static Duration positive(@NonNull final Duration duration, @NonNull final String name) {
            requireNonNull(duration, name);
            if (duration.isNegative() || duration.isZero()) {
                throw new IllegalArgumentException(name + " must be positive");
            }
            return duration;
        }
    }
}
