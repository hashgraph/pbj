// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.helidon;

import static com.hedera.pbj.grpc.helidon.GrpcHeaders.APPLICATION_GRPC_PROTO_TYPE;
import static com.hedera.pbj.grpc.helidon.GrpcHeaders.GRPC_ACCEPT_ENCODING;
import static com.hedera.pbj.grpc.helidon.GrpcHeaders.GRPC_ENCODING;
import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.INFO;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.GrpcFramer;
import com.hedera.pbj.grpc.common.server.GrpcServerCall;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.common.server.ServerStreamTransport;
import com.hedera.pbj.grpc.helidon.config.PbjConfig;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.socket.PeerInfo;
import io.helidon.common.uri.UriEncoding;
import io.helidon.http.HeaderNames;
import io.helidon.http.Status;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.FlowControl;
import io.helidon.http.http2.Http2ErrorCode;
import io.helidon.http.http2.Http2Flag;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2FrameHeader;
import io.helidon.http.http2.Http2FrameTypes;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2RstStream;
import io.helidon.http.http2.Http2Settings;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.http.http2.Http2StreamWriter;
import io.helidon.http.http2.Http2WindowUpdate;
import io.helidon.webserver.ConnectionContext;
import io.helidon.webserver.http2.spi.Http2SubProtocolSelector;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Native gRPC on Helidon: adapts one Helidon HTTP/2 stream to the shared server call core, {@link GrpcServerCall}.
 * Helidon creates one instance per stream, after {@link PbjProtocolSelector} has routed the request to a method.
 *
 * <p>Helidon gives each stream its own virtual thread, so application callbacks run directly on it
 * ({@link GrpcServiceOptions#DIRECT_EXECUTOR}), and Helidon manages the inbound flow-control window itself.
 *
 * <p>Unlike the Netty transport, Helidon has no event loop: its {@link Http2StreamWriter} writes on the calling thread
 * and blocks there until the peer's flow-control window allows the write. That blocking write is Helidon's existing
 * backpressure, so {@link #awaitWritable()} does nothing and {@link #sendMessage} may block in Helidon's writer.
 */
final class PbjProtocolHandler implements Http2SubProtocolSelector.SubProtocolHandler, ServerStreamTransport {
    private static final System.Logger LOGGER = System.getLogger(PbjProtocolHandler.class.getName());

    /** The protocol name reported to metrics. */
    private static final String TRANSPORT = "grpc";

    // Helidon-specific fields related to the connection itself
    private final Http2Headers headers;
    private final Http2StreamWriter streamWriter;
    private final int streamId;
    private final FlowControl.Outbound flowControl;
    private final AtomicReference<Http2StreamState> currentStreamState;
    private final ConnectionContext connectionContext;

    /** The service method this stream was routed to. */
    private final PbjMethodRoute route;

    private final PbjConfig config;

    /** Schedules the call deadline, if the client set one. */
    private final DeadlineDetector deadlineDetector;

    /** Feeds the route's Helidon counters. */
    private final HelidonGrpcMetrics metrics;

    /** Adapts the Helidon {@link BufferData} of each data frame for the call. Only used by {@link #data}. */
    private final BufferDataInput bufferDataInput = new BufferDataInput();

    /**
     * The call, published by {@link #init()} once it has started; null before that, or if it could not be created.
     * Helidon reports a reset on the connection's reader thread, while {@link #init()} and {@link #data} run on the
     * stream's own thread.
     */
    @Nullable
    private volatile GrpcServerCall call;

    /**
     * Set by {@link #rstStream} before it reads {@link #call}. {@link #init()} publishes {@link #call} before it reads
     * this, so a reset that arrives while the call starts is seen by at least one of them.
     */
    private volatile boolean reset;

    /** Create a new instance */
    PbjProtocolHandler(
            @NonNull final Http2Headers headers,
            @NonNull final Http2StreamWriter streamWriter,
            final int streamId,
            @NonNull final FlowControl.Outbound flowControl,
            @NonNull final Http2StreamState currentStreamState,
            @NonNull final PbjConfig config,
            @NonNull final PbjMethodRoute route,
            @NonNull final DeadlineDetector deadlineDetector,
            @NonNull final ConnectionContext ctx) {
        this.headers = requireNonNull(headers);
        this.streamWriter = requireNonNull(streamWriter);
        this.streamId = streamId;
        this.flowControl = requireNonNull(flowControl);
        this.currentStreamState = new AtomicReference<>(requireNonNull(currentStreamState));
        this.config = requireNonNull(config);
        this.route = requireNonNull(route);
        this.deadlineDetector = requireNonNull(deadlineDetector);
        this.connectionContext = requireNonNull(ctx);
        this.metrics = new HelidonGrpcMetrics(route);
    }

    /**
     * Called at the very beginning of the request, before any data has arrived. Starts the call, which validates the
     * request headers, sends the response headers and opens the call on the service.
     */
    @Override
    public void init() {
        final GrpcServerCall created;
        try {
            final PeerInfo remotePeer = connectionContext.remotePeer();
            created = new GrpcServerCall(
                    route.grpcRoute(config.maxMessageSizeBytes()),
                    new HelidonRequestHeaders(headers.httpHeaders()),
                    TRANSPORT,
                    headers.authority(),
                    remotePeer.address(),
                    remotePeer.tlsCertificates(),
                    this,
                    deadlineDetector,
                    metrics);
        } catch (final RuntimeException e) {
            LOGGER.log(INFO, "Failed to initialize grpc protocol handler", e);
            route.requestCounter().increment();
            metrics.requestFailedBeforeStart();
            try {
                sendTrailers(GrpcStatus.UNKNOWN, null, true, Status.OK_200.code());
            } catch (final RuntimeException ignored) {
                // The connection may already be closed.
                currentStreamState.set(Http2StreamState.CLOSED);
            }
            return;
        }
        // Start before publishing, so a reset never cancels a call that has not started.
        created.start();
        call = created;
        if (reset) {
            // The client reset the stream while the call was starting. Cancelling again is harmless.
            created.onCancel(GrpcStatus.CANCELLED);
        }
    }

    @Override
    @NonNull
    public Http2StreamState streamState() {
        return currentStreamState.get();
    }

    /**
     * The client reset the stream: cancel the call. Nothing more is sent on the stream. Called on the connection's
     * reader thread, possibly while {@link #init()} or {@link #data} runs on the stream's thread.
     */
    @Override
    public void rstStream(@NonNull final Http2RstStream rstStream) {
        currentStreamState.set(Http2StreamState.CLOSED);
        reset = true;
        final GrpcServerCall current = call;
        if (current != null) {
            current.onCancel(GrpcStatus.CANCELLED);
        }
    }

    @Override
    public void windowUpdate(@NonNull final Http2WindowUpdate update) {
        // Nothing to do
    }

    /**
     * Called by the webserver whenever some additional data is available on the stream. The data comes in chunks; a
     * chunk may hold whole messages or parts of one.
     */
    @Override
    public void data(@NonNull final Http2FrameHeader header, @NonNull final BufferData data) {
        requireNonNull(header);
        requireNonNull(data);
        final boolean endOfStream = header.flags(Http2FrameTypes.DATA).endOfStream();
        final GrpcServerCall current = call;
        if (current != null) {
            bufferDataInput.data = data;
            try {
                current.onData(bufferDataInput, endOfStream);
            } finally {
                bufferDataInput.data = null;
            }
        }
        if (endOfStream) {
            // HALF_CLOSED_REMOTE prevents the Helidon server from closing the stream. So we mark the stream as CLOSED
            // as this is the only state under which the server HTTP2 stream will be properly released by Helidon.
            currentStreamState.set(Http2StreamState.CLOSED);
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // ServerStreamTransport

    /**
     * According to the specification, the "Response-Headers" are:
     *
     * <pre>HTTP-Status [Message-Encoding] [Message-Accept-Encoding] Content-Type *Custom-Metadata
     * </pre>
     *
     * <p>Where "Status" is <strong>always</strong> 200 OK.
     */
    @Override
    public void sendHeaders(
            @NonNull final String contentType, @NonNull final String encoding, @NonNull final String acceptEncoding) {
        final WritableHeaders<?> grpcHeaders = WritableHeaders.create();
        grpcHeaders.set(HeaderNames.TRAILER, "grpc-status, grpc-message");
        grpcHeaders.set(Http2Headers.STATUS_NAME, Status.OK_200.code());
        grpcHeaders.set(HeaderNames.CONTENT_TYPE, contentType);
        grpcHeaders.set(GRPC_ENCODING, encoding);
        grpcHeaders.set(GRPC_ACCEPT_ENCODING, acceptEncoding);
        try {
            streamWriter.writeHeaders(
                    Http2Headers.create(grpcHeaders),
                    streamId,
                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS),
                    flowControl);
        } catch (final RuntimeException e) {
            metrics.requestFailedBeforeStart();
            throw e;
        }
    }

    /** Helidon's stream writer applies backpressure by blocking in {@link #sendMessage}, so there is nothing to do. */
    @Override
    public void awaitWritable() {
        // Nothing to do
    }

    /** Write one framed message. Blocks in Helidon's writer while the peer's flow-control window is exhausted. */
    @Override
    public boolean sendMessage(@NonNull final Bytes payload, final boolean compressed) {
        try {
            final BufferData bufferData = BufferData.create(
                    GrpcFramer.frame(compressed ? GrpcFramer.COMPRESSED_FLAG : GrpcFramer.UNCOMPRESSED_FLAG, payload));
            final Http2FrameHeader header = Http2FrameHeader.create(
                    bufferData.available(), Http2FrameTypes.DATA, Http2Flag.DataFlags.create(0), streamId);
            streamWriter.writeData(new Http2FrameData(header, bufferData), flowControl);
            return true;
        } catch (final RuntimeException e) {
            LOGGER.log(DEBUG, "Failed to respond to grpc request: " + route.method(), e);
            metrics.responseFailed();
            throw e;
        }
    }

    /**
     * Send the trailers. In the specification:
     *
     * <pre>
     *     Trailers → Status [Status-Message] *Custom-Metadata
     *     Status → "grpc-status" 1*DIGIT ; 0-9
     *     Status-Message → "grpc-message" Percent-Encoded
     * </pre>
     *
     * A Trailers-Only response, for a call that fails before the response headers were sent, also carries the HTTP
     * status and content type.
     */
    @Override
    public void sendTrailers(
            @NonNull final GrpcStatus status,
            @Nullable final String message,
            final boolean trailersOnly,
            final int httpStatus) {
        final WritableHeaders<?> httpHeaders = WritableHeaders.create();
        final Http2Headers http2Headers = Http2Headers.create(httpHeaders);
        if (trailersOnly) {
            http2Headers.status(Status.create(httpStatus));
            httpHeaders.contentType(APPLICATION_GRPC_PROTO_TYPE);
        }
        httpHeaders.set(GrpcHeaders.header(status));
        httpHeaders.set(GRPC_ACCEPT_ENCODING, GrpcCompression.IDENTITY);
        if (message != null) {
            httpHeaders.set(GrpcHeaders.GRPC_MESSAGE, UriEncoding.encodeUri(message));
        }
        try {
            streamWriter.writeHeaders(
                    http2Headers,
                    streamId,
                    Http2Flag.HeaderFlags.create(Http2Flag.END_OF_HEADERS | Http2Flag.END_OF_STREAM),
                    flowControl);
        } finally {
            // Nothing more happens on this stream. Mark it closed, so that the Helidon Http2ServerStream updates its
            // status to CLOSED and the Http2Connection releases the stream.
            currentStreamState.set(Http2StreamState.CLOSED);
        }
    }

    @Override
    public void reset() {
        try {
            streamWriter.write(new Http2RstStream(Http2ErrorCode.CANCEL)
                    .toFrameData(Http2Settings.create(), streamId, Http2Flag.NoFlags.create()));
        } finally {
            currentStreamState.set(Http2StreamState.CLOSED);
        }
    }

    @Override
    public void closeConnection() {
        connectionContext.serverSocket().close();
    }

    /** Helidon manages the inbound flow-control window itself. */
    @Override
    public void messageConsumed(final int wireBytes) {
        // Nothing to do
    }

    /** Helidon runs each stream on its own virtual thread, so application callbacks run directly on it. */
    @Override
    @NonNull
    public Executor callbackExecutor() {
        return GrpcServiceOptions.DIRECT_EXECUTOR;
    }

    /** A reusable {@link GrpcDeframer.Input} over the {@link BufferData} of the current data frame. */
    private static final class BufferDataInput implements GrpcDeframer.Input {
        private BufferData data;

        @Override
        public int available() {
            return data.available();
        }

        @Override
        public int read() {
            return data.read();
        }

        @Override
        public void read(@NonNull final byte[] dst, final int offset, final int length) {
            data.read(dst, offset, length);
        }
    }
}
