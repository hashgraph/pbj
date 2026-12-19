// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.WARNING;
import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http2.AbstractHttp2ConnectionHandlerBuilder;
import io.netty.handler.codec.http2.Http2CodecUtil;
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
import io.netty.util.collection.IntObjectHashMap;
import io.netty.util.collection.IntObjectMap;
import io.netty.util.concurrent.EventExecutor;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/**
 * The HTTP/2 side of one client connection. Opens a stream per call, writes its frames, and hands each stream's
 * response frames and closing to its {@link NettyClientStream}.
 *
 * <p>All Netty state is touched only on the connection's event loop. Streams beyond the server's
 * {@code MAX_CONCURRENT_STREAMS} wait in Netty's stream-buffering encoder until a stream closes. Writes made during a
 * read batch are flushed when it completes; other writes are flushed by one flush task per event loop batch.
 *
 * <p>Inbound flow control follows the application: response bytes are returned to the server's window only once the
 * call has handled them.
 *
 * <p>Once the server sends {@code GOAWAY}, no new stream is opened here, and the connection is closed as soon as it has
 * no streams left. If configured, a connection with open calls is pinged when quiet and closed if the ping goes
 * unanswered ({@link KeepAliveManager}).
 */
final class ClientHttp2Handler extends Http2ConnectionHandler implements Http2FrameListener {
    private static final System.Logger LOGGER = System.getLogger(ClientHttp2Handler.class.getName());

    /** The payload of keepalive pings. */
    private static final long KEEPALIVE_PING_DATA = 0x7062_6A6B_6100_0001L;

    private final int connectionWindowSize;
    private final ByteBufInput input = new ByteBufInput();
    private final Runnable flushTask = this::flushScheduled;
    private final Runnable closeIfDrainedTask = this::closeIfDrained;

    /** How long the connection may be quiet before a keepalive ping, or 0 for no pings. */
    private final long keepAliveIntervalNanos;

    /** How long to wait for anything to be read after a keepalive ping. */
    private final long keepAliveTimeoutNanos;

    @Nullable
    private KeepAliveManager keepAlive;

    /** Open streams by id, including those waiting for the server to allow more. Event loop only. */
    private final IntObjectMap<NettyClientStream> streams = new IntObjectHashMap<>();

    private ChannelHandlerContext ctx;
    private EventExecutor eventLoop;

    /** Whether the event loop is in a read batch, which is flushed when it completes. Event loop only. */
    private boolean inRead;

    /** Whether a flush task is scheduled. Event loop only. */
    private boolean flushScheduled;

    /** Called when the server's first SETTINGS arrive, then cleared. Event loop only. */
    @Nullable
    private Consumer<ClientHttp2Handler> onReady;

    /** Whether the connection is active and set up: window raised and keepalive started. Event loop only. */
    private boolean started;

    /** Set once no new stream can be opened on this connection: GOAWAY received or stream ids used up. */
    private volatile boolean exhausted;

    private ClientHttp2Handler(
            @NonNull final Http2ConnectionDecoder decoder,
            @NonNull final Http2ConnectionEncoder encoder,
            @NonNull final Http2Settings initialSettings,
            @NonNull final ClientSettings settings) {
        super(decoder, encoder, initialSettings);
        this.connectionWindowSize = settings.initialWindowSize();
        this.keepAliveIntervalNanos = settings.keepAliveInterval() == null
                ? 0
                : settings.keepAliveInterval().toNanos();
        this.keepAliveTimeoutNanos = settings.keepAliveTimeout() == null
                ? 0
                : settings.keepAliveTimeout().toNanos();
        connection().addListener(new Http2ConnectionAdapter() {
            @Override
            public void onStreamClosed(final Http2Stream stream) {
                final NettyClientStream clientStream = streams.remove(stream.id());
                if (clientStream != null) {
                    clientStream.onClosed();
                }
                if (exhausted) {
                    scheduleCloseIfDrained();
                }
            }
        });
    }

    /**
     * Create the handler for a new connection.
     *
     * @param settings the client settings
     * @param onReady called with the handler, on the event loop, when the server's first {@code SETTINGS} arrive
     * @return a new handler
     */
    @NonNull
    static ClientHttp2Handler create(
            @NonNull final ClientSettings settings, @NonNull final Consumer<ClientHttp2Handler> onReady) {
        final ClientHttp2Handler handler = new Builder(settings).build();
        handler.onReady = requireNonNull(onReady);
        return handler;
    }

    /**
     * Whether new calls may use this connection: it has not closed, the server has not sent GOAWAY, and stream ids
     * remain. May be called from any thread.
     *
     * @return true if usable
     */
    boolean isUsable() {
        return !exhausted;
    }

    /**
     * Whether a new stream may be opened now: usable, no {@code GOAWAY} received and the channel open. Event loop only.
     */
    private boolean canOpenStream() {
        return !exhausted && !connection().goAwayReceived() && ctx.channel().isActive();
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Channel events

    @Override
    public void handlerAdded(final ChannelHandlerContext context) throws Exception {
        this.ctx = context;
        this.eventLoop = context.executor();
        // Sends the preface if the channel is already active, as after TLS or an h2c upgrade.
        super.handlerAdded(context);
        if (context.channel().isActive()) {
            start(context);
        }
    }

    @Override
    public void channelActive(final ChannelHandlerContext context) throws Exception {
        // Sends the preface.
        super.channelActive(context);
        start(context);
    }

    @Override
    public void handlerRemoved0(final ChannelHandlerContext context) throws Exception {
        stopKeepAlive();
        super.handlerRemoved0(context);
    }

    /** Set up the connection once it is active and the preface was sent. */
    private void start(final ChannelHandlerContext context) throws Http2Exception {
        if (started) {
            return;
        }
        started = true;
        // The connection window starts at the HTTP/2 default; raise it to the configured size. Only once the preface
        // is sent, or the WINDOW_UPDATE never reaches the server and replies stall after the default window.
        final int increment = connectionWindowSize - Http2CodecUtil.DEFAULT_WINDOW_SIZE;
        if (increment > 0) {
            final Http2Stream connectionStream = connection().connectionStream();
            connection().local().flowController().incrementWindowSize(connectionStream, increment);
        }
        if (keepAliveIntervalNanos > 0) {
            keepAlive = new KeepAliveManager(
                    context.executor(), new Pinger(), keepAliveIntervalNanos, keepAliveTimeoutNanos);
            keepAlive.start();
        }
        flush(context);
    }

    private void stopKeepAlive() {
        if (keepAlive != null) {
            keepAlive.stop();
            keepAlive = null;
        }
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
    public void channelInactive(final ChannelHandlerContext context) throws Exception {
        exhausted = true;
        stopKeepAlive();
        // Closes every stream, which fails their calls with UNAVAILABLE.
        super.channelInactive(context);
    }

    @Override
    public void exceptionCaught(final ChannelHandlerContext context, final Throwable cause) throws Exception {
        if (Http2CodecUtil.getEmbeddedHttp2Exception(cause) != null) {
            super.exceptionCaught(context, cause);
        } else if (cause instanceof IOException) {
            // The server went away, for example with a TCP reset. Closing fails every open call.
            LOGGER.log(DEBUG, "Closing gRPC client connection after I/O error", cause);
            context.close();
        } else {
            LOGGER.log(WARNING, "Closing gRPC client connection after unexpected error", cause);
            onError(context, false, cause);
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Used by streams, on the event loop

    /**
     * Open a stream for a call by writing its request headers. The stream is told its id with
     * {@link NettyClientStream#opened}, then {@link NettyClientStream#headersWritten} once the headers are written to
     * the socket. If the stream cannot be opened here, or its headers are never written, it is told with
     * {@link NettyClientStream#onStartFailed}: the server never saw it.
     *
     * @param stream the call's stream
     * @param headers the request headers
     */
    void createStream(@NonNull final NettyClientStream stream, @NonNull final Http2Headers headers) {
        if (!canOpenStream()) {
            stream.onStartFailed(new IOException("The connection is closing"));
            return;
        }
        final int streamId = connection().local().incrementAndGetNextStreamId();
        if (streamId <= 0) {
            exhausted = true;
            stream.onStartFailed(new IOException("No stream ids left on the connection"));
            return;
        }
        streams.put(streamId, stream);
        stream.opened(streamId);
        final ChannelPromise promise = ctx.newPromise();
        promise.addListener((ChannelFutureListener) future -> {
            if (future.isSuccess()) {
                stream.headersWritten(streamId);
            } else if (streams.remove(streamId) != null) {
                // Buffered for a free stream and failed by GOAWAY or the connection closing, or not written.
                stream.onStartFailed(future.cause());
            }
        });
        encoder().writeHeaders(ctx, streamId, headers, 0, false, promise);
    }

    /**
     * Write a DATA frame, which takes ownership of the buffer.
     *
     * @param streamId the stream
     * @param data the bytes
     * @param endOfStream whether this ends the request stream
     * @param onDone run once the frame is written or has failed
     */
    void writeData(final int streamId, @NonNull final ByteBuf data, final boolean endOfStream, final Runnable onDone) {
        final ChannelPromise promise = ctx.newPromise();
        promise.addListener((ChannelFutureListener) _ -> onDone.run());
        encoder().writeData(ctx, streamId, data, 0, endOfStream, promise);
    }

    /**
     * Reset a stream with CANCEL. A stream still waiting to open is dropped instead.
     *
     * @param stream the call's stream
     * @param streamId its id
     */
    void resetStream(@NonNull final NettyClientStream stream, final int streamId) {
        final Http2Stream http2Stream = connection().stream(streamId);
        if (http2Stream != null) {
            // Closing the stream tells the call stream.
            resetStream(ctx, streamId, Http2Error.CANCEL.code(), ctx.newPromise());
        } else {
            if (streamId > connection().local().lastStreamCreated()) {
                // Waiting in the stream-buffering encoder: this drops it and its frames.
                encoder().writeRstStream(ctx, streamId, Http2Error.CANCEL.code(), ctx.newPromise());
            }
            streams.remove(streamId);
            stream.onClosed();
        }
    }

    /**
     * Return inbound flow-control credit for a stream. Credit for a closed stream is ignored: closing returned it.
     *
     * @param streamId the stream
     * @param bytes the bytes the call has handled
     */
    void consumeBytes(final int streamId, final int bytes) {
        final Http2Stream stream = connection().stream(streamId);
        if (stream == null) {
            return;
        }
        try {
            connection().local().flowController().consumeBytes(stream, bytes);
        } catch (final Http2Exception e) {
            onError(ctx, false, e);
        }
        requestFlush();
    }

    /** Make sure writes made outside a read batch are flushed, once per event loop task batch. */
    void requestFlush() {
        if (!inRead && !flushScheduled) {
            flushScheduled = true;
            eventLoop.execute(flushTask);
        }
    }

    private void flushScheduled() {
        flushScheduled = false;
        // Through this handler, so the flow controller writes what it holds, then the channel.
        flush(ctx);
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
        final NettyClientStream stream = streams.get(streamId);
        if (stream != null) {
            stream.onHeaders(headers, endOfStream);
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
        final NettyClientStream stream = streams.get(streamId);
        if (stream == null) {
            return data.readableBytes() + padding;
        }
        try {
            stream.onData(input.reset(data), endOfStream);
        } finally {
            input.clear();
        }
        // Data bytes are returned to the window once the call has handled them; padding is returned now.
        return padding;
    }

    @Override
    public void onRstStreamRead(final ChannelHandlerContext context, final int streamId, final long errorCode) {
        final NettyClientStream stream = streams.get(streamId);
        if (stream != null) {
            // The stream closes next, which fails the call with a status for this code.
            stream.onReset(errorCode);
        }
    }

    @Override
    public void onGoAwayRead(
            final ChannelHandlerContext context,
            final int lastStreamId,
            final long errorCode,
            final ByteBuf debugData) {
        // New calls go to a new connection. Streams the server did not take are closed or failed, which moves them
        // to a new connection if they never reached the server.
        exhausted = true;
        moveWaitingStreams();
        scheduleCloseIfDrained();
    }

    /**
     * Move every stream still waiting for the server's {@code MAX_CONCURRENT_STREAMS}, never sent, to a new connection,
     * rather than send it later to a server that is going away and may not take it. Called before Netty handles the
     * {@code GOAWAY}.
     */
    private void moveWaitingStreams() {
        final int lastCreated = connection().local().lastStreamCreated();
        final List<Integer> waiting = new ArrayList<>();
        for (final IntObjectMap.PrimitiveEntry<NettyClientStream> entry : streams.entries()) {
            if (entry.key() > lastCreated) {
                waiting.add(entry.key());
            }
        }
        for (final int streamId : waiting) {
            final NettyClientStream stream = streams.remove(streamId);
            // First, so the stream no longer has this id when dropping it below reports its frames as written.
            stream.onStartFailed(new IOException("The server sent GOAWAY before the stream could start"));
            // Drops the waiting stream and its frames; nothing is sent.
            encoder().writeRstStream(ctx, streamId, Http2Error.CANCEL.code(), ctx.newPromise());
        }
    }

    /** Check, after the current event, whether a connection that takes no new streams has none left to finish. */
    private void scheduleCloseIfDrained() {
        try {
            eventLoop.execute(closeIfDrainedTask);
        } catch (final RejectedExecutionException e) {
            // The event loop is stopping, which closes the connection anyway.
        }
    }

    private void closeIfDrained() {
        if (exhausted && streams.isEmpty() && ctx.channel().isActive()) {
            LOGGER.log(DEBUG, "Closing drained gRPC client connection after GOAWAY");
            ctx.close();
        }
    }

    @Override
    public void onPriorityRead(
            final ChannelHandlerContext context,
            final int streamId,
            final int streamDependency,
            final short weight,
            final boolean exclusive) {}

    @Override
    public void onSettingsAckRead(final ChannelHandlerContext context) {}

    @Override
    public void onSettingsRead(final ChannelHandlerContext context, final Http2Settings settings) {
        final Consumer<ClientHttp2Handler> ready = onReady;
        if (ready != null) {
            // The server's limits, such as MAX_CONCURRENT_STREAMS, are now known: calls may start.
            onReady = null;
            ready.accept(this);
        }
    }

    @Override
    public void onPingRead(final ChannelHandlerContext context, final long data) {
        // Netty answers pings itself.
    }

    @Override
    public void onPingAckRead(final ChannelHandlerContext context, final long data) {}

    @Override
    public void onPushPromiseRead(
            final ChannelHandlerContext context,
            final int streamId,
            final int promisedStreamId,
            final Http2Headers headers,
            final int padding) {}

    @Override
    public void onWindowUpdateRead(final ChannelHandlerContext context, final int streamId, final int windowSize) {}

    @Override
    public void onUnknownFrame(
            final ChannelHandlerContext context,
            final byte frameType,
            final int streamId,
            final Http2Flags flags,
            final ByteBuf payload) {}

    /** Sends keepalive pings, and closes the connection when one goes unanswered. */
    private final class Pinger implements KeepAliveManager.Pinger {
        @Override
        public boolean hasOpenCalls() {
            return !streams.isEmpty();
        }

        @Override
        public void ping() {
            encoder().writePing(ctx, false, KEEPALIVE_PING_DATA, ctx.newPromise());
            requestFlush();
        }

        @Override
        public void onPingTimeout() {
            LOGGER.log(DEBUG, "Closing gRPC client connection: keepalive ping not answered");
            exhausted = true;
            // Closing fails every open call with UNAVAILABLE.
            ctx.channel().close();
        }
    }

    /** Builds a {@link ClientHttp2Handler} with a client's HTTP/2 settings. */
    private static final class Builder extends AbstractHttp2ConnectionHandlerBuilder<ClientHttp2Handler, Builder> {
        private final ClientSettings settings;

        Builder(@NonNull final ClientSettings settings) {
            this.settings = settings;
            initialSettings(new Http2Settings()
                    .pushEnabled(false)
                    .initialWindowSize(settings.initialWindowSize())
                    .maxFrameSize(settings.maxFrameSize())
                    .maxHeaderListSize(settings.maxHeaderListSize()));
            server(false);
            // Calls beyond the server's stream limit wait for a free stream rather than fail.
            encoderEnforceMaxConcurrentStreams(true);
            // Closing the client resets every call first, so there is nothing to wait for.
            gracefulShutdownTimeoutMillis(0);
        }

        @Override
        public ClientHttp2Handler build() {
            return super.build();
        }

        @Override
        protected ClientHttp2Handler build(
                final Http2ConnectionDecoder decoder,
                final Http2ConnectionEncoder encoder,
                final Http2Settings initialSettings) {
            final ClientHttp2Handler handler = new ClientHttp2Handler(decoder, encoder, initialSettings, settings);
            frameListener(handler);
            return handler;
        }
    }
}
