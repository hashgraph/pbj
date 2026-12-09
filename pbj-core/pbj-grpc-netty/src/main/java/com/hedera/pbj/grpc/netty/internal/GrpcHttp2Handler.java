// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.WARNING;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.metrics.GrpcMetrics;
import com.hedera.pbj.grpc.common.server.DeadlineScheduler;
import com.hedera.pbj.grpc.common.server.GrpcRouter;
import com.hedera.pbj.grpc.common.server.GrpcServerCall;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.common.server.GrpcWebServerCall;
import com.hedera.pbj.grpc.netty.ConnectionSettings;
import com.hedera.pbj.grpc.netty.HttpRouteRequest;
import com.hedera.pbj.grpc.netty.HttpRouteResponse;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpScheme;
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.codec.http2.AbstractHttp2ConnectionHandlerBuilder;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.codec.http2.Http2Connection;
import io.netty.handler.codec.http2.Http2ConnectionAdapter;
import io.netty.handler.codec.http2.Http2ConnectionDecoder;
import io.netty.handler.codec.http2.Http2ConnectionEncoder;
import io.netty.handler.codec.http2.Http2ConnectionHandler;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Exception;
import io.netty.handler.codec.http2.Http2Flags;
import io.netty.handler.codec.http2.Http2FrameListener;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.codec.http2.Http2Stream;
import io.netty.handler.codec.http2.HttpConversionUtil;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.AsciiString;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.IOException;
import java.net.SocketAddress;
import java.security.cert.Certificate;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLPeerUnverifiedException;

/**
 * Serves native gRPC, gRPC-Web and plain HTTP routes on one HTTP/2 connection. Each request stream is classified
 * ({@link RequestClassifier}). A gRPC request goes to a {@link GrpcServerCall} backed by a {@link NettyServerStream},
 * which gets request data and cancellation, and writes its responses; a gRPC-Web request likewise goes to a
 * {@link GrpcWebServerCall}, and a gRPC-Web CORS preflight is answered at once. A plain HTTP request is answered by its route
 * ({@link HttpRouteTable}) once its body has ended; the body is only counted, and one over the listener's
 * {@code maxMessageSizeBytes} is answered {@code 413}.
 *
 * <p>All Netty state is touched only on the connection's event loop. Writes from other threads go on a queue that
 * one event loop task drains in order, with one flush per drain. Writes on the event loop run at once, unless writes
 * are queued, and are flushed at the end of the read batch or by one flush task.
 *
 * <p>Inbound flow control follows the application: request bytes are not returned to the client's window when read,
 * only when the call reports them consumed.
 *
 * <p>Connection management: client pings are checked against the ping policy ({@link KeepAliveEnforcer}); if
 * configured, quiet connections are pinged and closed when the ping goes unanswered ({@link KeepAliveManager}), and
 * connections are drained when too old or idle too long ({@link MaxConnectionAgeHandler}).
 */
final class GrpcHttp2Handler extends Http2ConnectionHandler
        implements Http2FrameListener, MaxConnectionAgeHandler.Connection {
    private static final System.Logger LOGGER = System.getLogger(GrpcHttp2Handler.class.getName());

    /** The protocol name reported to metrics. */
    static final String TRANSPORT = "grpc";

    /** The protocol version route handlers see. */
    private static final String HTTP2_VERSION = "HTTP/2.0";

    private static final AsciiString HEAD = AsciiString.cached("HEAD");

    private static final String ORIGIN = "origin";

    /** The payload of server keepalive pings. */
    static final long KEEPALIVE_PING_DATA = 0xDEADL;

    private final ListenerContext listener;
    private final Http2Connection.PropertyKey streamKey;
    private final Http2Connection.PropertyKey routeKey;
    private final long maxRouteBodyBytes;
    private final ByteBufInput input = new ByteBufInput();
    private final int connectionWindowSize;
    private final long maxPendingOutboundBytes;
    private final long writeTimeoutNanos;
    private final Runnable onSaturated;
    private final Runnable onWebSaturated;
    private final ConnectionSettings connectionSettings;
    private final KeepAliveEnforcer keepAliveEnforcer;

    /** Server keepalive, if configured; created when the handler is added. Event loop only. */
    private KeepAliveManager keepAlive;

    /** Connection age and idle limits, if configured; created when the handler is added. Event loop only. */
    private MaxConnectionAgeHandler ageLimits;

    /** A write for the event loop that can be dropped, releasing what it holds, if the event loop has stopped. */
    interface Write extends Runnable {
        /** Drop the write without running it. Called on any thread. */
        void abort();
    }

    /** Writes from other threads, drained in order on the event loop. */
    private final Queue<Write> writes = new ConcurrentLinkedQueue<>();

    private final AtomicBoolean drainScheduled = new AtomicBoolean();
    private final Runnable drainTask = this::drainScheduledWrites;
    private final Runnable flushTask = this::flushScheduled;

    private ChannelHandlerContext ctx;
    private EventExecutor eventLoop;
    private SocketAddress remoteAddress;
    private DeadlineScheduler deadlines;

    /** The client's verified TLS certificate chain, if it gave one. Set when the handler is added. */
    private Optional<Certificate[]> peerCertificates = Optional.empty();

    /**
     * The stream of the HTTP/1.1 request that upgraded this connection (h2c), or 0. Its request body arrived outside
     * HTTP/2 flow control, so no window credit is returned for it.
     */
    private int upgradeStreamId;

    /** Whether the event loop is in a read batch, which is flushed when it completes. Event loop only. */
    private boolean inRead;

    /** Whether a flush task is scheduled. Event loop only. */
    private boolean flushScheduled;

    private GrpcHttp2Handler(
            @NonNull final Http2ConnectionDecoder decoder,
            @NonNull final Http2ConnectionEncoder encoder,
            @NonNull final Http2Settings initialSettings,
            @NonNull final ListenerContext context) {
        super(decoder, encoder, initialSettings);
        this.listener = context;
        this.streamKey = connection().newKey();
        this.routeKey = connection().newKey();
        this.maxRouteBodyBytes = context.listener().maxMessageSizeBytes();
        this.connectionWindowSize = context.listener().http2().connectionWindowSize();
        final ConnectionSettings connectionSettings = context.listener().connection();
        this.connectionSettings = connectionSettings;
        this.keepAliveEnforcer = new KeepAliveEnforcer(
                connectionSettings.permitKeepAliveWithoutCalls(),
                connectionSettings.permitKeepAliveTime().toNanos(),
                System::nanoTime);
        this.maxPendingOutboundBytes = connectionSettings.maxPendingOutboundBytesPerStream();
        this.writeTimeoutNanos = connectionSettings.writeTimeout().toNanos();
        final GrpcMetrics metrics = context.metrics();
        this.onSaturated = () -> metrics.executorSaturated(TRANSPORT);
        this.onWebSaturated = () -> metrics.executorSaturated(GrpcWebServerCall.TRANSPORT);
        connection().addListener(new Http2ConnectionAdapter() {
            @Override
            public void onStreamClosed(final Http2Stream stream) {
                final NettyServerStream serverStream = stream.getProperty(streamKey);
                if (serverStream != null) {
                    serverStream.onClosed();
                }
                if (ageLimits != null) {
                    ageLimits.onStreamClosed(connection().numActiveStreams());
                }
            }
        });
    }

    /**
     * Create the handler for a new connection on a listener.
     *
     * @param context the listener
     * @return a new handler
     */
    @NonNull
    static GrpcHttp2Handler create(@NonNull final ListenerContext context) {
        return new Builder(requireNonNull(context)).build();
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Channel events

    @Override
    public void handlerAdded(final ChannelHandlerContext context) throws Exception {
        this.ctx = context;
        this.eventLoop = context.executor();
        this.remoteAddress = context.channel().remoteAddress();
        this.peerCertificates = peerCertificates(context);
        this.deadlines = deadlineScheduler(eventLoop);
        super.handlerAdded(context);
        // The connection window starts at the HTTP/2 default; raise it to the configured size.
        final int increment = connectionWindowSize - Http2CodecUtil.DEFAULT_WINDOW_SIZE;
        if (increment > 0) {
            final Http2Stream connectionStream = connection().connectionStream();
            connection().local().flowController().incrementWindowSize(connectionStream, increment);
        }
        flush(context);
        startConnectionManagement();
    }

    /**
     * Create a scheduler for call deadlines that runs them on an event loop.
     *
     * @param eventLoop the connection's event loop
     * @return the scheduler
     */
    @NonNull
    static DeadlineScheduler deadlineScheduler(@NonNull final EventExecutor eventLoop) {
        requireNonNull(eventLoop);
        return (delayNanos, task) -> {
            final ScheduledFuture<?> future = eventLoop.schedule(task, delayNanos, TimeUnit.NANOSECONDS);
            return () -> future.cancel(false);
        };
    }

    /**
     * Get the client's TLS certificate chain.
     *
     * @param context a handler context of the connection
     * @return the chain, if the connection is TLS and the client gave a verified chain
     */
    @NonNull
    static Optional<Certificate[]> peerCertificates(@NonNull final ChannelHandlerContext context) {
        final SslHandler ssl = context.pipeline().get(SslHandler.class);
        if (ssl == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(ssl.engine().getSession().getPeerCertificates());
        } catch (final SSLPeerUnverifiedException e) {
            return Optional.empty();
        }
    }

    /** Start keepalive and the connection age and idle limits, as configured. */
    private void startConnectionManagement() {
        final ConnectionSettings settings = connectionSettings;
        if (settings.keepAliveTime() != null) {
            keepAlive = new KeepAliveManager(
                    eventLoop,
                    new KeepAliveManager.Pinger() {
                        @Override
                        public void ping() {
                            sendPing(KEEPALIVE_PING_DATA);
                        }

                        @Override
                        public void onPingTimeout() {
                            LOGGER.log(DEBUG, "Closing gRPC connection: keepalive ping not answered");
                            // Close the socket itself; there is no point in a graceful close with a silent peer.
                            ctx.close();
                        }
                    },
                    settings.keepAliveTime().toNanos(),
                    settings.keepAliveTimeout().toNanos());
            keepAlive.start();
        }
        if (MaxConnectionAgeHandler.enabled(settings.maxConnectionAge(), settings.maxConnectionIdle())) {
            ageLimits = new MaxConnectionAgeHandler(
                    this,
                    eventLoop,
                    settings.maxConnectionAge(),
                    settings.maxConnectionAgeGrace(),
                    settings.maxConnectionIdle());
            ageLimits.start();
        }
    }

    @Override
    public void channelInactive(final ChannelHandlerContext context) throws Exception {
        if (keepAlive != null) {
            keepAlive.stop();
        }
        if (ageLimits != null) {
            ageLimits.stop();
        }
        super.channelInactive(context);
    }

    @Override
    public void channelRead(final ChannelHandlerContext context, final Object msg) throws Exception {
        inRead = true;
        if (keepAlive != null) {
            keepAlive.onDataReceived();
        }
        super.channelRead(context, msg);
    }

    @Override
    public void channelReadComplete(final ChannelHandlerContext context) throws Exception {
        inRead = false;
        // Flushes everything written during the read batch.
        super.channelReadComplete(context);
    }

    @Override
    public void userEventTriggered(final ChannelHandlerContext context, final Object event) throws Exception {
        if (event instanceof final HttpServerUpgradeHandler.UpgradeEvent upgrade) {
            try {
                onUpgradeRequest(context, upgrade.upgradeRequest());
            } finally {
                upgrade.release();
            }
        } else {
            super.userEventTriggered(context, event);
        }
    }

    /**
     * Serve the HTTP/1.1 request that upgraded this connection to HTTP/2 (h2c). It is stream 1, which the upgrade has
     * already created, half-closed by the client.
     */
    private void onUpgradeRequest(
            @NonNull final ChannelHandlerContext context, @NonNull final FullHttpRequest request) {
        final int streamId = Http2CodecUtil.HTTP_UPGRADE_STREAM_ID;
        upgradeStreamId = streamId;
        try {
            // An HTTP/1.1 request does not carry its scheme; h2c is always plaintext.
            request.headers().set(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), HttpScheme.HTTP.name());
            final Http2Headers headers = HttpConversionUtil.toHttp2Headers(request, true);
            final ByteBuf body = request.content();
            final boolean hasBody = body.isReadable();
            onHeadersRead(context, streamId, headers, 0, !hasBody);
            if (hasBody) {
                onDataRead(context, streamId, body, 0, true);
            }
        } catch (final RuntimeException e) {
            LOGGER.log(DEBUG, "Rejecting invalid h2c upgrade request", e);
            resetStream(streamId, Http2Error.PROTOCOL_ERROR);
        }
        flushNow();
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext context, final Throwable cause) throws Exception {
        if (Http2CodecUtil.getEmbeddedHttp2Exception(cause) != null) {
            super.exceptionCaught(context, cause);
        } else if (cause instanceof IOException) {
            // The peer went away, for example with a TCP reset. Closing cancels every open call.
            LOGGER.log(DEBUG, "Closing gRPC connection after I/O error", cause);
            context.close();
        } else {
            LOGGER.log(WARNING, "Closing gRPC connection after unexpected error", cause);
            onError(context, false, cause);
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Inbound frames

    @Override
    public void onHeadersRead(
            final ChannelHandlerContext context,
            final int streamId,
            final Http2Headers headers,
            final int padding,
            final boolean endOfStream) {
        final Http2Stream stream = connection().stream(streamId);
        if (stream == null) {
            return;
        }
        final NettyServerStream existing = stream.getProperty(streamKey);
        if (existing != null) {
            // Request trailers. gRPC clients do not send them, but they may end the request.
            if (endOfStream) {
                existing.onData(input.reset(Unpooled.EMPTY_BUFFER), true);
            }
            return;
        }
        final RouteExchange exchange = stream.getProperty(routeKey);
        if (exchange != null) {
            // Request trailers, which end a plain HTTP request.
            onRouteData(streamId, exchange, 0, endOfStream);
            return;
        }
        switch (RequestClassifier.classify(
                headers.method(),
                headers.path(),
                headers.get(NettyHeaders.CONTENT_TYPE),
                listener.router(),
                listener.grpcWeb() != null,
                true)) {
            case GRPC -> startCall(stream, headers, endOfStream);
            case GRPC_WEB -> startWebCall(stream, headers, endOfStream);
            case HTTP_ROUTE -> startRoute(stream, headers, endOfStream);
        }
    }

    /** Answer a gRPC-Web CORS preflight, or start a gRPC-Web call on a new stream. */
    private void startWebCall(
            @NonNull final Http2Stream stream, @NonNull final Http2Headers headers, final boolean endOfStream) {
        final GrpcWebContext web = requireNonNull(listener.grpcWeb());
        final int streamId = stream.id();
        final NettyHeaders requestHeaders = new NettyHeaders(headers);
        if (!NettyHeaders.POST.contentEquals(headers.method())) {
            final Http2Headers response = new DefaultHttp2Headers(false, 8);
            final int status = web.cors().preflight(requestHeaders.get(ORIGIN), response::add);
            response.status(AsciiString.of(Integer.toString(status)));
            writeHeaders(streamId, response, true);
            return;
        }
        final GrpcWebFormat format = GrpcWebFormat.negotiate(web.cors(), requestHeaders);
        // The classifier sends only requests for a gRPC method here, so the route exists.
        final CharSequence path = requireNonNull(headers.path());
        final GrpcRouter.Route route =
                web.webRoute(requireNonNull(listener.router().lookup(path)));
        try {
            final Executor executor = listener.executorFor(route);
            final NettyServerStream serverStream = new NettyServerStream(
                    this,
                    stream,
                    executor == GrpcServiceOptions.DIRECT_EXECUTOR
                            ? executor
                            : new SerialExecutor(executor, eventLoop, onWebSaturated),
                    maxPendingOutboundBytes,
                    writeTimeoutNanos,
                    format);
            final CharSequence authority = headers.authority();
            final GrpcWebServerCall call = new GrpcWebServerCall(
                    route,
                    requestHeaders,
                    format.negotiation(),
                    web.limits(),
                    web.admission(),
                    authority == null ? null : authority.toString(),
                    remoteAddress,
                    peerCertificates.map(Certificate[]::clone),
                    serverStream,
                    deadlines,
                    listener.metrics());
            stream.setProperty(streamKey, serverStream);
            serverStream.start(call);
            if (endOfStream) {
                serverStream.onData(input.reset(Unpooled.EMPTY_BUFFER), true);
            }
        } catch (final RuntimeException e) {
            LOGGER.log(WARNING, "Failed to start gRPC-Web call " + path, e);
            resetStream(streamId, Http2Error.INTERNAL_ERROR);
        } finally {
            input.clear();
        }
    }

    /** Start a gRPC call on a new stream. */
    private void startCall(
            @NonNull final Http2Stream stream, @NonNull final Http2Headers headers, final boolean endOfStream) {
        final int streamId = stream.id();
        final CharSequence path = headers.path();
        final GrpcRouter.Route route = path == null ? null : listener.router().lookup(path);
        if (route == null) {
            writeHeaders(
                    streamId,
                    NettyHeaders.trailers(GrpcStatus.UNIMPLEMENTED, "Method not found: " + path, true, 200),
                    true);
            return;
        }
        try {
            final NettyServerStream serverStream = new NettyServerStream(
                    this, stream, callbackExecutor(route), maxPendingOutboundBytes, writeTimeoutNanos);
            final CharSequence authority = headers.authority();
            final GrpcServerCall call = new GrpcServerCall(
                    route,
                    new NettyHeaders(headers),
                    TRANSPORT,
                    authority == null ? null : authority.toString(),
                    remoteAddress,
                    // A copy per call, so no service can change the chain later calls see.
                    peerCertificates.map(Certificate[]::clone),
                    serverStream,
                    deadlines,
                    listener.metrics());
            stream.setProperty(streamKey, serverStream);
            serverStream.start(call);
            if (endOfStream) {
                serverStream.onData(input.reset(Unpooled.EMPTY_BUFFER), true);
            }
        } catch (final RuntimeException e) {
            LOGGER.log(WARNING, "Failed to start gRPC call " + path, e);
            resetStream(streamId, Http2Error.INTERNAL_ERROR);
        } finally {
            input.clear();
        }
    }

    /** Start a plain HTTP request on a new stream; it is answered once its body ends. */
    private void startRoute(
            @NonNull final Http2Stream stream, @NonNull final Http2Headers headers, final boolean endOfStream) {
        final CharSequence method = headers.method();
        final CharSequence path = headers.path();
        final RouteExchange exchange = new RouteExchange(
                new HttpRouteRequest(
                        method == null ? "" : method.toString(),
                        path == null ? "" : HttpRouteTable.pathOf(path),
                        HTTP2_VERSION,
                        new NettyHeaders(headers)),
                HEAD.contentEquals(method));
        if (endOfStream) {
            answerRoute(stream.id(), exchange);
        } else {
            stream.setProperty(routeKey, exchange);
        }
    }

    /** Count a plain HTTP request's body bytes, and answer it when the body ends, or as soon as it is too large. */
    private void onRouteData(
            final int streamId, @NonNull final RouteExchange exchange, final int bytes, final boolean endOfStream) {
        if (exchange.answered) {
            return;
        }
        exchange.bodyBytes += bytes;
        if (exchange.bodyBytes > maxRouteBodyBytes) {
            exchange.answered = true;
            writeRouteResponse(streamId, exchange.head, HttpRouteTable.PAYLOAD_TOO_LARGE);
            requestFlush();
        } else if (endOfStream) {
            answerRoute(streamId, exchange);
        }
    }

    /** Run a plain HTTP request's route handler off the event loop, then write its response on the event loop. */
    private void answerRoute(final int streamId, @NonNull final RouteExchange exchange) {
        exchange.answered = true;
        listener.httpRoutes()
                .dispatch(
                        exchange.request,
                        listener.routeExecutor(),
                        response -> write(new Write() {
                            @Override
                            public void run() {
                                final Http2Stream stream = connection().stream(streamId);
                                // The client may have reset the stream, or the connection closed, meanwhile.
                                if (stream != null
                                        && (stream.state() == Http2Stream.State.OPEN
                                                || stream.state() == Http2Stream.State.HALF_CLOSED_REMOTE)) {
                                    writeRouteResponse(streamId, exchange.head, response);
                                }
                            }

                            @Override
                            public void abort() {
                                // Nothing to release: the response body is a byte array.
                            }
                        }));
    }

    /** Write a plain HTTP response, ending the stream. Connection headers do not exist in HTTP/2. Event loop only. */
    private void writeRouteResponse(final int streamId, final boolean head, @NonNull final HttpRouteResponse response) {
        final boolean bodyless = HttpRouteTable.isBodyless(response.status());
        final byte[] body = response.body();
        final Http2Headers headers =
                new DefaultHttp2Headers(false, 3).status(AsciiString.of(Integer.toString(response.status())));
        if (!bodyless) {
            headers.setInt(NettyHeaders.CONTENT_LENGTH, body.length);
        }
        if (response.contentType() != null) {
            headers.set(NettyHeaders.CONTENT_TYPE, response.contentType());
        }
        final boolean noBody = head || bodyless || body.length == 0;
        writeHeaders(streamId, headers, noBody);
        if (!noBody) {
            encoder().writeData(ctx, streamId, Unpooled.wrappedBuffer(body), 0, true, ctx.newPromise());
        }
    }

    @Override
    public void onHeadersRead(
            final ChannelHandlerContext context,
            final int streamId,
            final Http2Headers headers,
            final int streamDependency,
            final short weight,
            final boolean exclusive,
            final int padding,
            final boolean endOfStream) {
        onHeadersRead(context, streamId, headers, padding, endOfStream);
    }

    @Override
    public int onDataRead(
            final ChannelHandlerContext context,
            final int streamId,
            final ByteBuf data,
            final int padding,
            final boolean endOfStream) {
        final Http2Stream stream = connection().stream(streamId);
        final NettyServerStream serverStream = stream == null ? null : stream.getProperty(streamKey);
        if (serverStream == null) {
            final RouteExchange exchange = stream == null ? null : stream.getProperty(routeKey);
            if (exchange != null) {
                onRouteData(streamId, exchange, data.readableBytes(), endOfStream);
            }
            return data.readableBytes() + padding;
        }
        try {
            serverStream.onData(input.reset(data), endOfStream);
        } finally {
            input.clear();
        }
        // Data bytes are returned to the window once the call has consumed them; padding is returned now.
        return padding;
    }

    @Override
    public void onPriorityRead(
            final ChannelHandlerContext context,
            final int streamId,
            final int streamDependency,
            final short weight,
            final boolean exclusive) {}

    @Override
    public void onRstStreamRead(final ChannelHandlerContext context, final int streamId, final long errorCode) {
        // The stream closes, which cancels its call.
    }

    @Override
    public void onSettingsAckRead(final ChannelHandlerContext context) {}

    @Override
    public void onSettingsRead(final ChannelHandlerContext context, final Http2Settings settings) {}

    @Override
    public void onPingRead(final ChannelHandlerContext context, final long data) {
        // Netty has already queued the ack.
        if (!keepAliveEnforcer.pingAcceptable(connection().numActiveStreams() > 0)) {
            LOGGER.log(DEBUG, "Closing gRPC connection: client sent too many pings");
            goAway(
                            context,
                            connection().remote().lastStreamCreated(),
                            Http2Error.ENHANCE_YOUR_CALM.code(),
                            ByteBufUtil.writeAscii(context.alloc(), "too_many_pings"),
                            context.newPromise())
                    // Netty closes after a GOAWAY with an error, but not if a GOAWAY for this stream id was sent.
                    .addListener(_ -> context.close());
            context.flush();
        }
    }

    @Override
    public void onPingAckRead(final ChannelHandlerContext context, final long data) {
        if (ageLimits != null) {
            ageLimits.onPingAck(data);
        }
    }

    @Override
    public void onPushPromiseRead(
            final ChannelHandlerContext context,
            final int streamId,
            final int promisedStreamId,
            final Http2Headers headers,
            final int padding) {}

    @Override
    public void onGoAwayRead(
            final ChannelHandlerContext context,
            final int lastStreamId,
            final long errorCode,
            final ByteBuf debugData) {
        // Streams the GOAWAY covers are closed by the connection, which cancels their calls.
    }

    @Override
    public void onWindowUpdateRead(final ChannelHandlerContext context, final int streamId, final int windowSize) {}

    @Override
    public void onUnknownFrame(
            final ChannelHandlerContext context,
            final byte frameType,
            final int streamId,
            final Http2Flags flags,
            final ByteBuf payload) {}

    // -----------------------------------------------------------------------------------------------------------------
    // Used by streams

    /** The connection's event loop. */
    @NonNull
    EventExecutor eventLoop() {
        return eventLoop;
    }

    /** The connection's buffer allocator. */
    @NonNull
    ByteBufAllocator alloc() {
        return ctx.alloc();
    }

    /** A new promise for a write. Event loop only. */
    @NonNull
    ChannelPromise newPromise() {
        return ctx.newPromise();
    }

    /**
     * Run a write on the event loop, after any writes already queued. Runs it at once when called on the event loop
     * with nothing queued. May be called from any thread.
     *
     * @param write the write
     */
    void write(@NonNull final Write write) {
        if (eventLoop.inEventLoop()) {
            if (!writes.isEmpty()) {
                // Keep order with writes queued from other threads.
                writes.add(write);
                drainWrites();
            } else {
                write.run();
            }
            requestFlush();
        } else {
            writes.add(write);
            if (drainScheduled.compareAndSet(false, true)) {
                try {
                    eventLoop.execute(drainTask);
                } catch (final RejectedExecutionException e) {
                    // The event loop has stopped, so the connection is gone: drop what is queued.
                    abortWrites();
                }
            }
        }
    }

    /** Drop every queued write. Used when the event loop can no longer run them. */
    private void abortWrites() {
        do {
            Write write;
            while ((write = writes.poll()) != null) {
                try {
                    write.abort();
                } catch (final RuntimeException e) {
                    LOGGER.log(DEBUG, "Failed to drop a gRPC write", e);
                }
            }
            drainScheduled.set(false);
        } while (!writes.isEmpty() && drainScheduled.compareAndSet(false, true));
    }

    private void drainScheduledWrites() {
        drainScheduled.set(false);
        drainWrites();
        flushNow();
    }

    private void drainWrites() {
        Write write;
        while ((write = writes.poll()) != null) {
            try {
                write.run();
            } catch (final RuntimeException e) {
                LOGGER.log(WARNING, "gRPC write failed", e);
            }
        }
    }

    /** Make sure writes made outside a read batch are flushed, once per event loop task batch. */
    private void requestFlush() {
        if (!inRead && !flushScheduled) {
            flushScheduled = true;
            eventLoop.execute(flushTask);
        }
    }

    private void flushScheduled() {
        flushScheduled = false;
        flushNow();
    }

    /** Flush through this handler, so the flow controller writes what it holds, then the channel. */
    private void flushNow() {
        flush(ctx);
    }

    /** Write headers or trailers. Event loop only. */
    void writeHeaders(final int streamId, @NonNull final Http2Headers headers, final boolean endOfStream) {
        keepAliveEnforcer.resetCounters();
        encoder().writeHeaders(ctx, streamId, headers, 0, endOfStream, ctx.newPromise());
    }

    /** Write a DATA frame, which takes ownership of the buffer. Event loop only. */
    void writeData(final int streamId, @NonNull final ByteBuf data, @NonNull final ChannelPromise promise) {
        writeData(streamId, data, false, promise);
    }

    /** Write a DATA frame, which takes ownership of the buffer, possibly ending the stream. Event loop only. */
    void writeData(
            final int streamId,
            @NonNull final ByteBuf data,
            final boolean endOfStream,
            @NonNull final ChannelPromise promise) {
        keepAliveEnforcer.resetCounters();
        encoder().writeData(ctx, streamId, data, 0, endOfStream, promise);
    }

    /** Reset a stream with CANCEL. Event loop only. */
    void resetStream(final int streamId) {
        resetStream(streamId, Http2Error.CANCEL);
    }

    private void resetStream(final int streamId, @NonNull final Http2Error error) {
        resetStream(ctx, streamId, error.code(), ctx.newPromise());
        requestFlush();
    }

    /**
     * Return inbound flow-control credit for a stream, and flush any WINDOW_UPDATE. Event loop only. Credit for a
     * closed stream is ignored: closing returned it.
     */
    void consumeBytes(@NonNull final Http2Stream stream, final int bytes) {
        if (stream.id() == upgradeStreamId) {
            // The h2c upgrade request's body was not flow controlled.
            return;
        }
        try {
            connection().local().flowController().consumeBytes(stream, bytes);
        } catch (final Http2Exception e) {
            onError(ctx, false, e);
        }
        requestFlush();
    }

    /**
     * Close the connection now, ending every open stream, as {@code Pipeline.closeConnection()} promises: the socket is
     * closed without the graceful HTTP/2 close, which would let open streams, the caller's own included, finish. Writes
     * queued before this are flushed first; any queued after it fail. May be called from any thread.
     */
    void closeConnection() {
        write(new Write() {
            @Override
            public void run() {
                flushNow();
                final ChannelHandlerContext first = ctx.pipeline().firstContext();
                (first != null ? first : ctx).close();
            }

            @Override
            public void abort() {
                // The event loop has stopped, so the connection is already gone.
            }
        });
    }

    /**
     * Close the connection gracefully: send GOAWAY, let open streams finish, then close, forcing it after
     * {@code graceMillis}. May be called from any thread.
     *
     * @param graceMillis how long open streams may continue
     */
    void shutdownGracefully(final long graceMillis) {
        try {
            eventLoop.execute(() -> {
                gracefulShutdownTimeoutMillis(graceMillis);
                ctx.channel().close();
            });
        } catch (final RejectedExecutionException e) {
            ctx.channel().close();
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Used by connection management, on the event loop

    @Override
    public int openStreams() {
        return connection().numActiveStreams();
    }

    @Override
    public int lastStreamCreated() {
        return connection().remote().lastStreamCreated();
    }

    @Override
    public boolean isOpenForDrain() {
        return ctx.channel().isActive() && !connection().goAwaySent();
    }

    @Override
    public void sendGoAway(final int lastStreamId, @NonNull final String debugData) {
        goAway(
                ctx,
                lastStreamId,
                Http2Error.NO_ERROR.code(),
                ByteBufUtil.writeAscii(ctx.alloc(), debugData),
                ctx.newPromise());
        flushNow();
    }

    @Override
    public void sendPing(final long data) {
        encoder().writePing(ctx, false, data, ctx.newPromise());
        flushNow();
    }

    /**
     * Close gracefully once open streams finish, forcing it after {@code graceMillis}. A {@code GOAWAY} must already
     * have been sent.
     *
     * @param graceMillis how long open streams may continue, or -1 for no limit
     */
    @Override
    public void closeGracefully(final long graceMillis) {
        gracefulShutdownTimeoutMillis(graceMillis);
        ctx.channel().close();
    }

    // -----------------------------------------------------------------------------------------------------------------

    /** The executor for a call's application callbacks: direct, or serialized per stream onto the route's executor. */
    @NonNull
    private Executor callbackExecutor(@NonNull final GrpcRouter.Route route) {
        final Executor executor = listener.executorFor(route);
        return executor == GrpcServiceOptions.DIRECT_EXECUTOR
                ? executor
                : new SerialExecutor(executor, eventLoop, onSaturated);
    }

    /** A plain HTTP request on a stream. Event loop only. */
    private static final class RouteExchange {
        private final HttpRouteRequest request;
        private final boolean head;

        /** The request body bytes received so far. */
        private long bodyBytes;

        /** Whether the request has been handed to its route, or answered. */
        private boolean answered;

        RouteExchange(@NonNull final HttpRouteRequest request, final boolean head) {
            this.request = request;
            this.head = head;
        }
    }

    /** Builds a {@link GrpcHttp2Handler} with a listener's HTTP/2 settings. */
    private static final class Builder extends AbstractHttp2ConnectionHandlerBuilder<GrpcHttp2Handler, Builder> {
        private final ListenerContext listener;

        Builder(@NonNull final ListenerContext context) {
            this.listener = context;
            final com.hedera.pbj.grpc.netty.Http2Settings settings =
                    context.listener().http2();
            final Http2Settings initial = new Http2Settings()
                    .initialWindowSize(settings.initialWindowSize())
                    .maxFrameSize(settings.maxFrameSize())
                    .maxHeaderListSize(settings.maxHeaderListSize());
            if (settings.maxConcurrentStreams() != Integer.MAX_VALUE) {
                initial.maxConcurrentStreams(settings.maxConcurrentStreams());
            }
            initialSettings(initial);
            server(true);
            decoderEnforceMaxRstFramesPerWindow(
                    settings.maxRstFramesPerWindow(), (int) settings.rstWindow().toSeconds());
            decoderEnforceMaxConsecutiveEmptyDataFrames(settings.maxConsecutiveEmptyDataFrames());
        }

        @Override
        public GrpcHttp2Handler build() {
            return super.build();
        }

        @Override
        protected GrpcHttp2Handler build(
                final Http2ConnectionDecoder decoder,
                final Http2ConnectionEncoder encoder,
                final Http2Settings initialSettings) {
            final GrpcHttp2Handler handler = new GrpcHttp2Handler(decoder, encoder, initialSettings, listener);
            frameListener(handler);
            return handler;
        }
    }
}
