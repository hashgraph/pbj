// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.INFO;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.GrpcFramer;
import com.hedera.pbj.grpc.common.GrpcHeaderNames;
import com.hedera.pbj.grpc.common.compression.GrpcCompressionRegistry;
import com.hedera.pbj.grpc.common.metrics.GrpcMetrics;
import com.hedera.pbj.grpc.common.metrics.GrpcMetrics.RejectReason;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.net.SocketAddress;
import java.security.cert.Certificate;
import java.util.AbstractMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The transport-neutral state machine of one server call. A transport creates one per stream once it has routed the
 * request, calls {@link #start()}, then feeds it request data with {@link #onData} and stream cancellation with
 * {@link #onCancel}. The call is also the response {@link Pipeline} handed to {@link ServiceInterface#open}.
 *
 * <p>Threading:
 * <ul>
 *   <li>{@link #start()} and {@link #onData} are called by the transport, one at a time, in order.
 *   <li>{@link #onCancel} may be called from any thread once {@link #start()} has been called, including while
 *       {@link #start()} or {@link #onData} is running on another thread. Some transports, such as Helidon, report a
 *       stream reset on a different thread from the one that delivers the stream's data.
 *   <li>Response methods ({@link #onNext}, {@link #onComplete}, {@link #onError}) may be called by the application
 *       from any thread.
 *   <li>The deadline fires on the {@link DeadlineScheduler}'s thread.
 *   <li>Every call into the application's request pipeline and {@link ServiceInterface#open} runs on
 *       {@link ServerStreamTransport#callbackExecutor()}. The application's response {@link Flow.Subscription} is
 *       cancelled on the cancelling thread, as {@link Flow.Subscription#cancel()} must be thread-safe.
 * </ul>
 *
 * <p>Exactly one terminal outcome wins: trailers from completion, an error or the deadline, or a cancellation by the
 * transport (which sends nothing). Response messages after that are ignored.
 */
public final class GrpcServerCall implements Pipeline<Bytes> {
    static {
        GrpcCompressionRegistry.initialize();
    }

    private static final System.Logger LOGGER = System.getLogger(GrpcServerCall.class.getName());

    private static final int HTTP_OK = 200;
    private static final int HTTP_UNSUPPORTED_MEDIA_TYPE = 415;

    /** Marks the subscription slot once the response subscription has been cancelled. */
    private static final Flow.Subscription CANCELLED = new Flow.Subscription() {
        @Override
        public void request(final long n) {}

        @Override
        public void cancel() {}
    };

    private final GrpcRouter.Route route;
    private final GrpcRequestHeaders headers;
    private final String transportName;

    @Nullable
    private final String authority;

    @Nullable
    private final SocketAddress remote;

    private final Optional<Certificate[]> peerCerts;
    private final ServerStreamTransport transport;
    private final DeadlineScheduler scheduler;
    private final GrpcMetrics metrics;
    private final Executor executor;
    private final boolean singleRequest;
    private final int maxMessageSizeBytes;

    /** {@link System#nanoTime()} when the request headers were received; the deadline is measured from here. */
    private final long receivedNanos;

    /** Set once by the first terminal outcome. */
    private final AtomicBoolean completed = new AtomicBoolean();

    /** Orders response messages and trailers, so no message follows the trailers. */
    private final ReentrantLock writeLock = new ReentrantLock();

    /** Whether response headers were sent, so a terminal status goes in trailers rather than Trailers-Only. */
    private volatile boolean headersSent;

    /** The compressor for response messages, or null for identity. Set before open. */
    @Nullable
    private volatile GrpcCompression.Compressor responseCompressor;

    @Nullable
    private volatile DeadlineScheduler.Cancellable deadline;

    /** The application's response subscription, or {@link #CANCELLED}. */
    private final AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();

    /** Publishes {@link #requests} and defers request errors until {@link ServiceInterface#open} has returned. */
    private final Object pipelineLock = new Object();

    /** The application's request pipeline once open has returned. Written under {@link #pipelineLock}. */
    @Nullable
    private volatile Pipeline<? super Bytes> requests;

    /** A request error raised before open returned. Guarded by {@link #pipelineLock}. */
    @Nullable
    private Throwable pendingRequestError;

    // Accessed only by the transport thread.
    private GrpcDeframer deframer;
    private GrpcCompression.Decompressor decompressor;
    private int requestMessageCount;

    /** Bytes taken by the deframer that are not yet accounted to a message; credited if the request fails. */
    private long uncreditedBytes;

    /** Whether the client finished sending. Written by the transport thread, read by the deadline. */
    private volatile boolean halfClosed;

    private final Runnable deliverEndOfStream = this::deliverEndOfStream;

    /**
     * Create a call. The request headers must stay valid for the lifetime of the call.
     *
     * @param route the route of the request
     * @param headers the request headers
     * @param transportName the protocol name reported to metrics, such as "grpc"
     * @param authority the request authority, if any
     * @param remote the address of the client, if known
     * @param peerCerts the client's TLS certificate chain, if any
     * @param transport the transport side of the stream
     * @param scheduler the scheduler for the call deadline
     * @param metrics the metrics listener
     */
    public GrpcServerCall(
            @NonNull final GrpcRouter.Route route,
            @NonNull final GrpcRequestHeaders headers,
            @NonNull final String transportName,
            @Nullable final String authority,
            @Nullable final SocketAddress remote,
            @NonNull final Optional<Certificate[]> peerCerts,
            @NonNull final ServerStreamTransport transport,
            @NonNull final DeadlineScheduler scheduler,
            @NonNull final GrpcMetrics metrics) {
        this.receivedNanos = System.nanoTime();
        this.route = requireNonNull(route);
        this.headers = requireNonNull(headers);
        this.transportName = requireNonNull(transportName);
        this.authority = authority;
        this.remote = remote;
        this.peerCerts = requireNonNull(peerCerts);
        this.transport = requireNonNull(transport);
        this.scheduler = requireNonNull(scheduler);
        this.metrics = requireNonNull(metrics);
        this.executor = requireNonNull(transport.callbackExecutor());
        final ServiceInterface.MethodType type = route.method().type();
        this.singleRequest =
                type == ServiceInterface.MethodType.UNARY || type == ServiceInterface.MethodType.SERVER_STREAMING;
        this.maxMessageSizeBytes = route.options().maxMessageSizeBytesFor(route.methodName());
    }

    /**
     * Validate the request headers, send the response headers, schedule the deadline and open the call on the
     * service. An invalid request is answered with Trailers-Only.
     */
    public void start() {
        metrics.callStarted(transportName, route.serviceName(), route.methodName());
        try {
            doStart();
        } catch (final RejectedExecutionException e) {
            complete(GrpcStatus.UNAVAILABLE, null, HTTP_OK, RejectReason.OVERLOADED);
        } catch (final RuntimeException e) {
            LOGGER.log(INFO, "Failed to start gRPC call " + path(), e);
            complete(GrpcStatus.UNKNOWN, null, HTTP_OK, null);
        }
    }

    private void doStart() {
        // If Content-Type does not begin with "application/grpc", gRPC servers SHOULD respond with HTTP status 415, so
        // other HTTP/2 clients do not read a gRPC error, which has HTTP status 200, as success.
        final String contentTypeHeader = headers.get(GrpcHeaderNames.CONTENT_TYPE);
        final String contentType;
        try {
            contentType = GrpcServerHeaders.normalizeContentType(contentTypeHeader);
        } catch (final UnsupportedContentTypeException e) {
            complete(
                    GrpcStatus.INVALID_ARGUMENT,
                    e.getMessage(),
                    HTTP_UNSUPPORTED_MEDIA_TYPE,
                    RejectReason.BAD_CONTENT_TYPE);
            return;
        }
        try {
            decompressor = GrpcServerHeaders.requestDecompressor(headers);
        } catch (final GrpcException e) {
            complete(e.status(), e.getMessage(), HTTP_OK, RejectReason.UNSUPPORTED_ENCODING);
            return;
        }

        final GrpcServiceOptions options = route.options();
        final String encoding = GrpcServerHeaders.responseEncoding(headers, options.encoding());
        if (!GrpcCompression.IDENTITY.equals(encoding)) {
            responseCompressor = requireNonNull(GrpcCompression.getCompressor(encoding));
        }
        deframer = new GrpcDeframer(maxMessageSizeBytes, GrpcStatus.RESOURCE_EXHAUSTED, this::onWireMessage);

        if (completed.get()) {
            // Cancelled while starting: send nothing on the cancelled stream.
            return;
        }
        transport.sendHeaders(contentTypeHeader, encoding, options.acceptEncodingHeader());
        headersSent = true;

        // The deadline can expire while open runs. It completes the response at once, and the request pipeline is
        // told once open has returned it.
        scheduleDeadline();
        if (completed.get()) {
            cancelDeadline();
            return;
        }

        final GrpcRequestOptions requestOptions = new GrpcRequestOptions(
                Optional.ofNullable(authority),
                contentType,
                maxMessageSizeBytes,
                new LazyMetadata(headers),
                remote,
                peerCerts);
        executor.execute(() -> open(requestOptions));
    }

    private void open(@NonNull final GrpcRequestOptions options) {
        final Pipeline<? super Bytes> app;
        try {
            app = route.service().open(route.method(), options, this);
        } catch (final GrpcException e) {
            complete(e.status(), e.getMessage(), HTTP_OK, RejectReason.OPEN_FAILED);
            return;
        } catch (final RuntimeException e) {
            LOGGER.log(INFO, "Service failed to open gRPC call " + path(), e);
            complete(GrpcStatus.UNKNOWN, null, HTTP_OK, RejectReason.OPEN_FAILED);
            return;
        }
        final SerializedRequestPipeline serialized = new SerializedRequestPipeline(app);
        final Throwable pending;
        synchronized (pipelineLock) {
            requests = serialized;
            pending = pendingRequestError;
            pendingRequestError = null;
        }
        if (pending != null) {
            deliverError(serialized, pending);
        }
    }

    private void scheduleDeadline() {
        final String timeout = headers.get(GrpcHeaderNames.GRPC_TIMEOUT);
        if (timeout == null) {
            return;
        }
        // Invalid values are ignored.
        final OptionalLong timeoutNanos = GrpcTimeout.parseNanos(timeout);
        if (timeoutNanos.isPresent()) {
            final long remaining = Math.max(0, timeoutNanos.getAsLong() - (System.nanoTime() - receivedNanos));
            deadline = scheduler.schedule(remaining, this::deadlineExceeded);
        }
    }

    private void cancelDeadline() {
        final DeadlineScheduler.Cancellable scheduled = deadline;
        if (scheduled != null) {
            scheduled.cancel();
        }
    }

    private void deadlineExceeded() {
        if (!complete(GrpcStatus.DEADLINE_EXCEEDED, null, HTTP_OK, null)) {
            return;
        }
        metrics.deadlineExceeded(transportName, route.serviceName(), route.methodName());
        cancelSubscription();
        if (!halfClosed) {
            notifyRequests(new GrpcException(GrpcStatus.DEADLINE_EXCEEDED));
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Transport events

    /**
     * Handle request bytes from a DATA frame. Called by the transport thread.
     *
     * @param data the bytes; all available bytes are consumed unless the call fails part way
     * @param endOfStream whether the client has finished sending
     */
    public void onData(@NonNull final GrpcDeframer.Input data, final boolean endOfStream) {
        if (completed.get() || deframer == null) {
            // Return credit for ignored data, and for any partial message left when the call completed.
            final long ignored = data.available() + uncreditedBytes;
            uncreditedBytes = 0;
            creditBytes(ignored);
            return;
        }
        final int available = data.available();
        boolean added = false;
        try {
            deframer.add(data);
            uncreditedBytes += available;
            added = true;
            if (endOfStream) {
                if (deframer.isMidMessage()) {
                    throw new GrpcException(GrpcStatus.INVALID_ARGUMENT, "Truncated gRPC request message");
                }
                if (singleRequest && requestMessageCount == 0) {
                    throw new GrpcException(GrpcStatus.INVALID_ARGUMENT, "Expected exactly one request message");
                }
                halfClosed = true;
                executor.execute(deliverEndOfStream);
            }
        } catch (final RuntimeException e) {
            // Credit everything not handed to the application: the failed message, a partial one, unread data.
            // If the deframer failed, all of this chunk is discarded: the bytes it read and those left unread.
            final long discarded = uncreditedBytes + (added ? 0 : available);
            uncreditedBytes = 0;
            creditBytes(discarded);
            failRequest(e);
        }
    }

    /**
     * Receives each complete request message from the deframer, on the transport thread. A message that fails here
     * stays in {@link #uncreditedBytes} and is credited by {@link #onData}.
     */
    private void onWireMessage(final int compressionFlag, @NonNull final Bytes payload) {
        final int wireBytes = GrpcDeframer.PREFIX_LENGTH + (int) payload.length();
        if (completed.get()) {
            uncreditedBytes -= wireBytes;
            transport.messageConsumed(wireBytes);
            return;
        }
        if (singleRequest && requestMessageCount != 0) {
            throw new GrpcException(GrpcStatus.INVALID_ARGUMENT, "Expected exactly one request message");
        }
        final Bytes message = compressionFlag == GrpcFramer.COMPRESSED_FLAG
                ? GrpcCompression.decompress(decompressor, payload, maxMessageSizeBytes)
                : payload;
        requestMessageCount++;
        // From here the message's credit is returned after the application has handled it.
        uncreditedBytes -= wireBytes;
        metrics.messageReceived(transportName, route.serviceName(), route.methodName(), wireBytes);
        if (executor == GrpcServiceOptions.DIRECT_EXECUTOR) {
            deliverMessage(message, wireBytes);
        } else {
            executor.execute(() -> deliverMessage(message, wireBytes));
        }
    }

    private void creditBytes(long bytes) {
        while (bytes > 0) {
            final int chunk = (int) Math.min(bytes, Integer.MAX_VALUE);
            transport.messageConsumed(chunk);
            bytes -= chunk;
        }
    }

    private void deliverMessage(@NonNull final Bytes message, final int wireBytes) {
        try {
            final Pipeline<? super Bytes> app = requests;
            if (app != null && !completed.get()) {
                app.onNext(message);
            }
        } catch (final RuntimeException e) {
            failRequest(e);
        } finally {
            transport.messageConsumed(wireBytes);
        }
    }

    private void deliverEndOfStream() {
        try {
            final Pipeline<? super Bytes> app = requests;
            if (app != null) {
                app.clientEndStreamReceived();
            }
        } catch (final RuntimeException e) {
            failRequest(e);
        }
    }

    /**
     * The stream was cancelled by the client (RST_STREAM), the connection closed, or a GOAWAY covered the stream.
     * Nothing more is sent. The application's response subscription is cancelled and, if the client had not finished
     * sending, its request pipeline gets {@code onError(GrpcException(status))}. May be called from any thread once
     * {@link #start()} has been called, concurrently with {@link #start()} and {@link #onData}; only the first
     * terminal outcome has any effect.
     *
     * @param status the status to report, normally {@link GrpcStatus#CANCELLED}
     */
    public void onCancel(@NonNull final GrpcStatus status) {
        final Runnable notifyApp = claimCancel(status);
        if (notifyApp != null) {
            notifyApp.run();
        }
    }

    /**
     * The first half of {@link #onCancel}: end the call as cancelled at once, without running application code, so
     * no later completion by the application can win. Cancels the deadline and records the call as completed with
     * {@code status}. Returns the second half, which tells the application: it cancels the response subscription
     * and, if the client had not finished sending, gives the request pipeline
     * {@code onError(GrpcException(status))}. A transport that must not run application code where it is, such as
     * on an event loop, runs that later on the call's callback executor. Same threading as {@link #onCancel}.
     *
     * @param status the status to report, normally {@link GrpcStatus#CANCELLED}
     * @return the application notification to run once, or null if the call had already ended
     */
    @Nullable
    public Runnable claimCancel(@NonNull final GrpcStatus status) {
        requireNonNull(status);
        if (!completed.compareAndSet(false, true)) {
            // The call already ended; the application has been told.
            return null;
        }
        cancelDeadline();
        metrics.callCompleted(
                transportName, route.serviceName(), route.methodName(), status, System.nanoTime() - receivedNanos);
        final boolean requestOpen = !halfClosed;
        return () -> {
            cancelSubscription();
            if (requestOpen) {
                notifyRequests(new GrpcException(status));
            }
        };
    }

    /**
     * Whether the call has reached its terminal state.
     *
     * @return true once trailers were sent or the call was cancelled
     */
    public boolean isCompleted() {
        return completed.get();
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Response pipeline, called by the application

    @Override
    public void onSubscribe(@NonNull final Flow.Subscription responseSubscription) {
        requireNonNull(responseSubscription);
        if (!subscription.compareAndSet(null, responseSubscription)) {
            // Already cancelled, or a second subscription.
            responseSubscription.cancel();
            return;
        }
        responseSubscription.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(@NonNull final Bytes response) {
        if (completed.get()) {
            return;
        }
        final GrpcCompression.Compressor compressor = responseCompressor;
        final Bytes payload = compressor == null ? response : compressor.compress(response);
        // Backpressure may block here, never while holding the lock that terminal paths need.
        transport.awaitWritable();
        writeLock.lock();
        try {
            if (completed.get() || !transport.sendMessage(payload, compressor != null)) {
                return;
            }
        } finally {
            writeLock.unlock();
        }
        metrics.messageSent(
                transportName,
                route.serviceName(),
                route.methodName(),
                GrpcDeframer.PREFIX_LENGTH + (int) payload.length());
    }

    @Override
    public void onError(@NonNull final Throwable throwable) {
        if (throwable instanceof final GrpcException grpcException) {
            complete(grpcException.status(), grpcException.getMessage(), HTTP_OK, null);
        } else {
            LOGGER.log(DEBUG, "Service failed gRPC call " + path(), throwable);
            complete(GrpcStatus.INTERNAL, null, HTTP_OK, null);
        }
    }

    @Override
    public void onComplete() {
        complete(GrpcStatus.OK, null, HTTP_OK, null);
    }

    @Override
    public void closeConnection() {
        transport.closeConnection();
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Terminal state

    /**
     * Send the trailers if no other terminal outcome has won.
     *
     * @return true if this call won
     */
    private boolean complete(
            @NonNull final GrpcStatus status,
            @Nullable final String message,
            final int httpStatus,
            @Nullable final RejectReason rejectReason) {
        if (!completed.compareAndSet(false, true)) {
            return false;
        }
        cancelDeadline();
        writeLock.lock();
        try {
            final boolean trailersOnly = !headersSent;
            transport.sendTrailers(status, message, trailersOnly, trailersOnly ? httpStatus : HTTP_OK);
        } catch (final RuntimeException e) {
            // The stream may already be gone. The call is complete regardless.
            LOGGER.log(DEBUG, "Failed to send trailers for gRPC call " + path(), e);
        } finally {
            writeLock.unlock();
        }
        if (rejectReason != null) {
            metrics.callRejected(transportName, route.serviceName(), route.methodName(), rejectReason);
        }
        metrics.callCompleted(
                transportName, route.serviceName(), route.methodName(), status, System.nanoTime() - receivedNanos);
        return true;
    }

    /** A request message or the request pipeline failed: end the response and tell the request pipeline. */
    private void failRequest(@NonNull final RuntimeException e) {
        if (e instanceof final GrpcException grpcException) {
            complete(grpcException.status(), grpcException.getMessage(), HTTP_OK, null);
        } else {
            LOGGER.log(DEBUG, "Failed to handle gRPC request " + path(), e);
            complete(GrpcStatus.INTERNAL, null, HTTP_OK, null);
        }
        notifyRequests(e);
    }

    /** Deliver an error to the request pipeline, or hold it until open has returned the pipeline. */
    private void notifyRequests(@NonNull final Throwable error) {
        final Pipeline<? super Bytes> app;
        synchronized (pipelineLock) {
            app = requests;
            if (app == null) {
                if (pendingRequestError == null) {
                    pendingRequestError = error;
                }
                return;
            }
        }
        executor.execute(() -> deliverError(app, error));
    }

    private void deliverError(@NonNull final Pipeline<? super Bytes> app, @NonNull final Throwable error) {
        try {
            app.onError(error);
        } catch (final RuntimeException e) {
            LOGGER.log(DEBUG, "Service failed to handle an error for gRPC call " + path(), e);
        }
    }

    private void cancelSubscription() {
        final Flow.Subscription previous = subscription.getAndSet(CANCELLED);
        if (previous != null && previous != CANCELLED) {
            try {
                previous.cancel();
            } catch (final RuntimeException e) {
                LOGGER.log(DEBUG, "Response subscription failed to cancel for gRPC call " + path(), e);
            }
        }
    }

    @NonNull
    private String path() {
        return "/" + route.serviceName() + "/" + route.methodName();
    }

    /** Application metadata, extracted from the request headers on first access. Unmodifiable. */
    private static final class LazyMetadata extends AbstractMap<String, String> {
        private final GrpcRequestHeaders headers;

        @Nullable
        private volatile Map<String, String> metadata;

        LazyMetadata(@NonNull final GrpcRequestHeaders headers) {
            this.headers = headers;
        }

        @NonNull
        private Map<String, String> metadata() {
            Map<String, String> result = metadata;
            if (result == null) {
                // A race computes the same immutable map twice, which is harmless.
                result = GrpcServerHeaders.metadata(headers);
                metadata = result;
            }
            return result;
        }

        @Override
        @NonNull
        public Set<Entry<String, String>> entrySet() {
            return metadata().entrySet();
        }

        @Override
        public String get(final Object key) {
            return metadata().get(key);
        }

        @Override
        public boolean containsKey(final Object key) {
            return metadata().containsKey(key);
        }

        @Override
        public int size() {
            return metadata().size();
        }
    }
}
