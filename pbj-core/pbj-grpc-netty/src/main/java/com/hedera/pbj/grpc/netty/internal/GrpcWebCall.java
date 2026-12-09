// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.lang.System.Logger.Level.DEBUG;
import static java.lang.System.Logger.Level.INFO;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.GrpcHeaderNames;
import com.hedera.pbj.grpc.common.metrics.GrpcMetrics;
import com.hedera.pbj.grpc.common.metrics.GrpcMetrics.RejectReason;
import com.hedera.pbj.grpc.common.server.DeadlineScheduler;
import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import com.hedera.pbj.grpc.common.server.GrpcRequestOptions;
import com.hedera.pbj.grpc.common.server.GrpcRouter;
import com.hedera.pbj.grpc.common.server.GrpcServerHeaders;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.common.server.SerializedRequestPipeline;
import com.hedera.pbj.grpc.common.server.ServerStreamTransport;
import com.hedera.pbj.grpc.common.web.GrpcWebCodec;
import com.hedera.pbj.grpc.common.web.GrpcWebLimits;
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
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The event-driven lifecycle of one gRPC-Web call, on HTTP/1.1 or HTTP/2. It has the shape of
 * {@link com.hedera.pbj.grpc.common.server.GrpcServerCall} and drives the same {@link ServerStreamTransport}, but
 * follows the gRPC-Web semantics of Helidon's {@code PbjGrpcWebService}:
 * <ul>
 *   <li>Calls are admitted through the listener's {@link GrpcWebLimits.Admission}; excess calls fail with
 *       {@code RESOURCE_EXHAUSTED}. A call keeps its admission until its last application callback has returned.
 *   <li>Unsupported content types ({@code 415}) and {@code accept} headers ({@code 406}), and client-streaming
 *       methods ({@code UNIMPLEMENTED}), are rejected before the service is opened.
 *   <li>The request body is decoded with {@link GrpcWebCodec.Decoder} (binary or base64 text) and must hold exactly
 *       one message. It is handed to the service only once the whole body has been validated.
 *   <li>The deadline is the client's {@code grpc-timeout}, or the configured default, clamped to the maximum. When
 *       it passes, the request pipeline gets {@code onError(GrpcException(DEADLINE_EXCEEDED))}, even after the
 *       request ended, and an application thread running one of this call's callbacks is interrupted.
 *   <li>Response headers are sent with the first message, so a call that fails before replying is answered
 *       Trailers-Only. Otherwise the status goes in the final trailer frame.
 *   <li>Metadata excludes transport headers, and cookies unless forwarding is enabled.
 * </ul>
 *
 * <p>Threading is as for {@code GrpcServerCall}: {@link #start()} and {@link #onData} run on the transport thread,
 * the deadline on the {@link DeadlineScheduler}'s, and application callbacks on
 * {@link ServerStreamTransport#callbackExecutor()}, which runs one at a time per call. The response pipeline may be
 * called from any thread. Exactly one terminal outcome wins; later responses are ignored.
 *
 * <p>Once the response has ended, the transport reports the stream gone through {@link #claimCancel}. Until then the
 * deadline stays armed: if the response is still being written when it passes, the stream is reset, so a client that
 * stops reading cannot hold the call past its lifetime.
 */
final class GrpcWebCall implements Pipeline<Bytes>, StreamCall {
    private static final System.Logger LOGGER = System.getLogger(GrpcWebCall.class.getName());

    /** The protocol name reported to metrics. */
    static final String TRANSPORT = "grpc-web";

    /** How long trailers may take to reach the client after the deadline before the stream is reset. */
    private static final long FINISH_GRACE_NANOS = TimeUnit.SECONDS.toNanos(1);

    private static final int HTTP_OK = 200;

    /** Marks the subscription slot once the response subscription has been cancelled. */
    private static final Flow.Subscription CANCELLED = new Flow.Subscription() {
        @Override
        public void request(final long n) {}

        @Override
        public void cancel() {}
    };

    private final GrpcRouter.Route route;
    private final GrpcRequestHeaders headers;
    private final GrpcWebFormat format;
    private final GrpcWebContext web;

    @Nullable
    private final String authority;

    @Nullable
    private final SocketAddress remote;

    private final Optional<Certificate[]> peerCerts;
    private final ServerStreamTransport transport;
    private final DeadlineScheduler scheduler;
    private final GrpcMetrics metrics;
    private final Executor executor;
    private final boolean direct;
    private final int maxMessageSizeBytes;

    /** {@link System#nanoTime()} when the request headers were received; the deadline is measured from here. */
    private final long receivedNanos;

    /** Set once by the first terminal outcome. */
    private final AtomicBoolean completed = new AtomicBoolean();

    /** Orders response headers, messages and trailers. */
    private final ReentrantLock writeLock = new ReentrantLock();

    /** Whether response headers were sent, so the status goes in a trailer frame rather than Trailers-Only. */
    private volatile boolean headersSent;

    /** The {@code grpc-encoding} of response messages. Set before open. */
    private volatile String encoding = GrpcCompression.IDENTITY;

    /** The compressor for response messages, or null for identity. Set before open. */
    @Nullable
    private volatile GrpcCompression.Compressor compressor;

    /** The deadline, which once the call completed guards the end of the response. */
    @Nullable
    private volatile DeadlineScheduler.Cancellable deadline;

    /** Whether the call holds an admission. Set by the transport thread before any callback runs. */
    private volatile boolean admitted;

    private final AtomicBoolean admissionReleased = new AtomicBoolean();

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

    /** Guards {@link #appThread} and {@link #interrupted}. */
    private final Object appThreadLock = new Object();

    /** The thread running one of this call's application callbacks, in offload modes. */
    @Nullable
    private Thread appThread;

    /** Whether {@link #appThread} was interrupted by this call; cleared when its callback returns. */
    private boolean interrupted;

    // Accessed only by the transport thread.
    private GrpcWebCodec.Decoder decoder;
    private Bytes message;

    /**
     * Create a call. The request headers must stay valid for the lifetime of the call.
     *
     * @param route the route of the request, with the options for gRPC-Web calls
     * @param headers the request headers
     * @param format how the call is answered
     * @param web the listener's gRPC-Web state
     * @param authority the request authority, if any
     * @param remote the address of the client, if known
     * @param peerCerts the client's TLS certificate chain, if any
     * @param transport the transport side of the stream
     * @param scheduler the scheduler for the call deadline
     * @param metrics the metrics listener
     */
    GrpcWebCall(
            @NonNull final GrpcRouter.Route route,
            @NonNull final GrpcRequestHeaders headers,
            @NonNull final GrpcWebFormat format,
            @NonNull final GrpcWebContext web,
            @Nullable final String authority,
            @Nullable final SocketAddress remote,
            @NonNull final Optional<Certificate[]> peerCerts,
            @NonNull final ServerStreamTransport transport,
            @NonNull final DeadlineScheduler scheduler,
            @NonNull final GrpcMetrics metrics) {
        this.receivedNanos = System.nanoTime();
        this.route = requireNonNull(route);
        this.headers = requireNonNull(headers);
        this.format = requireNonNull(format);
        this.web = requireNonNull(web);
        this.authority = authority;
        this.remote = remote;
        this.peerCerts = requireNonNull(peerCerts);
        this.transport = requireNonNull(transport);
        this.scheduler = requireNonNull(scheduler);
        this.metrics = requireNonNull(metrics);
        this.executor = requireNonNull(transport.callbackExecutor());
        this.direct = executor == GrpcServiceOptions.DIRECT_EXECUTOR;
        this.maxMessageSizeBytes = route.options().maxMessageSizeBytesFor(route.methodName());
    }

    /**
     * Admit and validate the call, schedule its deadline and open it on the service. A rejected call is answered
     * Trailers-Only. Called on the transport thread.
     */
    @Override
    public void start() {
        metrics.callStarted(TRANSPORT, route.serviceName(), route.methodName());
        if (!web.admission().tryAcquire()) {
            complete(
                    GrpcStatus.RESOURCE_EXHAUSTED,
                    "Too many concurrent gRPC-Web calls",
                    HTTP_OK,
                    RejectReason.OVERLOADED);
            return;
        }
        admitted = true;
        try {
            doStart();
        } catch (final RejectedExecutionException e) {
            end(complete(GrpcStatus.UNAVAILABLE, null, HTTP_OK, RejectReason.OVERLOADED));
        } catch (final RuntimeException e) {
            LOGGER.log(INFO, "Failed to start gRPC-Web call " + path(), e);
            end(complete(GrpcStatus.UNKNOWN, null, HTTP_OK, null));
        }
    }

    private void doStart() {
        if (format.rejectHttpStatus() != 0) {
            end(complete(
                    GrpcStatus.INVALID_ARGUMENT,
                    format.rejectMessage(),
                    format.rejectHttpStatus(),
                    RejectReason.BAD_CONTENT_TYPE));
            return;
        }
        final ServiceInterface.MethodType type = route.method().type();
        if (type == ServiceInterface.MethodType.CLIENT_STREAMING
                || type == ServiceInterface.MethodType.BIDI_STREAMING) {
            end(complete(
                    GrpcStatus.UNIMPLEMENTED,
                    "gRPC-Web does not support client streaming method " + route.methodName(),
                    HTTP_OK,
                    RejectReason.BAD_REQUEST));
            return;
        }
        final GrpcCompression.Decompressor decompressor;
        try {
            decompressor = GrpcServerHeaders.requestDecompressor(headers);
        } catch (final GrpcException e) {
            end(complete(e.status(), e.getMessage(), HTTP_OK, RejectReason.UNSUPPORTED_ENCODING));
            return;
        }
        final GrpcServiceOptions options = route.options();
        encoding = GrpcServerHeaders.responseEncoding(headers, options.encoding());
        if (!GrpcCompression.IDENTITY.equals(encoding)) {
            compressor = requireNonNull(GrpcCompression.getCompressor(encoding));
        }
        decoder = new GrpcWebCodec.Decoder(format.textRequest(), maxMessageSizeBytes, decompressor, this::onMessage);
        final long timeoutNanos = web.limits().effectiveTimeoutNanos(headers.get(GrpcHeaderNames.GRPC_TIMEOUT));
        deadline = scheduler.schedule(
                Math.max(0, timeoutNanos - (System.nanoTime() - receivedNanos)), this::deadlineExceeded);
        final GrpcRequestOptions requestOptions = new GrpcRequestOptions(
                Optional.ofNullable(authority),
                format.requestContentType(),
                maxMessageSizeBytes,
                GrpcWebLimits.filterMetadata(headers, web.limits().forwardCookies()),
                remote,
                peerCerts);
        executor.execute(() -> runApp(() -> open(requestOptions)));
    }

    private void open(@NonNull final GrpcRequestOptions options) {
        final Pipeline<? super Bytes> app;
        try {
            app = route.service().open(route.method(), options, this);
        } catch (final GrpcException e) {
            end(complete(e.status(), e.getMessage(), HTTP_OK, RejectReason.OPEN_FAILED));
            return;
        } catch (final VirtualMachineError e) {
            end(complete(GrpcStatus.INTERNAL, null, HTTP_OK, RejectReason.OPEN_FAILED));
            throw e;
        } catch (final RuntimeException | Error e) {
            // Helidon answers any failure to open, including an Error such as an AssertionError, with UNKNOWN.
            LOGGER.log(INFO, "Service failed to open gRPC-Web call " + path(), e);
            end(complete(GrpcStatus.UNKNOWN, null, HTTP_OK, RejectReason.OPEN_FAILED));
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

    // -----------------------------------------------------------------------------------------------------------------
    // Transport events

    /**
     * Handle request body bytes. Their flow-control credit is returned at once: the body is bounded by the single
     * message it may hold. Called on the transport thread.
     *
     * @param data the bytes
     * @param endOfStream whether the client has finished sending
     */
    @Override
    public void onData(@NonNull final GrpcDeframer.Input data, final boolean endOfStream) {
        final int available = data.available();
        if (available > 0) {
            transport.messageConsumed(available);
        }
        if (completed.get() || decoder == null) {
            return;
        }
        try {
            if (available > 0) {
                final byte[] chunk = new byte[available];
                data.read(chunk, 0, available);
                decoder.add(chunk, 0, available);
            }
            if (endOfStream) {
                decoder.finish();
                final Bytes request = message;
                if (request == null) {
                    throw new GrpcException(GrpcStatus.INVALID_ARGUMENT, "Missing or truncated request message");
                }
                message = null;
                executor.execute(() -> runApp(() -> deliverRequest(request)));
            }
        } catch (final RuntimeException e) {
            decoder.abort();
            failRequest(e);
        }
    }

    /** Receives each complete request message from the decoder, on the transport thread. */
    private void onMessage(@NonNull final Bytes payload) {
        if (message != null) {
            throw new GrpcException(GrpcStatus.INVALID_ARGUMENT, "Expected exactly one request message");
        }
        message = payload;
        metrics.messageReceived(
                TRANSPORT,
                route.serviceName(),
                route.methodName(),
                GrpcDeframer.PREFIX_LENGTH + (int) payload.length());
    }

    /** Hand the validated request message to the application, then end its request stream. */
    private void deliverRequest(@NonNull final Bytes request) {
        final Pipeline<? super Bytes> app = requests;
        if (app == null || completed.get()) {
            return;
        }
        try {
            app.onNext(request);
            if (!completed.get()) {
                app.clientEndStreamReceived();
            }
        } catch (final RuntimeException e) {
            failRequest(e);
        }
    }

    /**
     * The stream is gone: reset by the client, its connection closed, or its response finished. Ends the call as
     * cancelled if it has not completed, and disarms the deadline. Any thread.
     *
     * @param status the status to report, normally {@link GrpcStatus#CANCELLED}
     * @return the application notification: cancel the response subscription, give the request pipeline
     *     {@code onError(GrpcException(status))}, then release the admission; or null if the call had completed
     */
    @Nullable
    @Override
    public Runnable claimCancel(@NonNull final GrpcStatus status) {
        requireNonNull(status);
        cancelDeadline();
        if (!completed.compareAndSet(false, true)) {
            return null;
        }
        metrics.callCompleted(
                TRANSPORT, route.serviceName(), route.methodName(), status, System.nanoTime() - receivedNanos);
        interruptApp();
        return () -> {
            cancelSubscription();
            notifyRequests(new GrpcException(status));
            end(true);
        };
    }

    private void deadlineExceeded() {
        if (!complete(GrpcStatus.DEADLINE_EXCEEDED, null, HTTP_OK, null)) {
            // The call completed, but its response is still being written at the end of its lifetime.
            transport.reset();
            return;
        }
        metrics.deadlineExceeded(TRANSPORT, route.serviceName(), route.methodName());
        interruptApp();
        cancelSubscription();
        notifyRequests(new GrpcException(GrpcStatus.DEADLINE_EXCEEDED));
        end(true);
        // A client that does not read may never receive the trailers; give up on them after a grace period.
        deadline = scheduler.schedule(FINISH_GRACE_NANOS, transport::reset);
    }

    private void cancelDeadline() {
        final DeadlineScheduler.Cancellable scheduled = deadline;
        if (scheduled != null) {
            scheduled.cancel();
        }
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
        final GrpcCompression.Compressor responseCompressor = compressor;
        final Bytes payload = responseCompressor == null ? response : responseCompressor.compress(response);
        // Backpressure may block here, never while holding the lock that terminal paths need.
        transport.awaitWritable();
        writeLock.lock();
        try {
            if (completed.get()) {
                return;
            }
            if (!headersSent) {
                transport.sendHeaders(
                        format.contentType(), encoding, route.options().acceptEncodingHeader());
                headersSent = true;
            }
            if (!transport.sendMessage(payload, responseCompressor != null)) {
                return;
            }
        } finally {
            writeLock.unlock();
        }
        metrics.messageSent(
                TRANSPORT,
                route.serviceName(),
                route.methodName(),
                GrpcDeframer.PREFIX_LENGTH + (int) payload.length());
    }

    @Override
    public void onError(@NonNull final Throwable throwable) {
        if (throwable instanceof final GrpcException grpcException) {
            end(complete(grpcException.status(), grpcException.getMessage(), HTTP_OK, null));
        } else {
            LOGGER.log(DEBUG, "Service failed gRPC-Web call " + path(), throwable);
            end(complete(GrpcStatus.INTERNAL, null, HTTP_OK, null));
        }
    }

    @Override
    public void onComplete() {
        end(complete(GrpcStatus.OK, null, HTTP_OK, null));
    }

    @Override
    public void closeConnection() {
        transport.closeConnection();
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Terminal state

    /**
     * Send the status if no other terminal outcome has won: in a trailer frame after messages, otherwise as a
     * Trailers-Only response with {@code httpStatus}.
     *
     * @return true if this call won
     */
    private boolean complete(
            @NonNull final GrpcStatus status,
            @Nullable final String statusMessage,
            final int httpStatus,
            @Nullable final RejectReason rejectReason) {
        if (!completed.compareAndSet(false, true)) {
            return false;
        }
        writeLock.lock();
        try {
            final boolean trailersOnly = !headersSent;
            transport.sendTrailers(status, statusMessage, trailersOnly, trailersOnly ? httpStatus : HTTP_OK);
        } catch (final RuntimeException e) {
            // The stream may already be gone. The call is complete regardless.
            LOGGER.log(DEBUG, "Failed to send status of gRPC-Web call " + path(), e);
        } finally {
            writeLock.unlock();
        }
        if (rejectReason != null) {
            metrics.callRejected(TRANSPORT, route.serviceName(), route.methodName(), rejectReason);
        }
        metrics.callCompleted(
                TRANSPORT, route.serviceName(), route.methodName(), status, System.nanoTime() - receivedNanos);
        return true;
    }

    /** The request or the request pipeline failed: end the response and tell the request pipeline. */
    private void failRequest(@NonNull final RuntimeException e) {
        final boolean won;
        if (e instanceof final GrpcException grpcException) {
            won = complete(grpcException.status(), grpcException.getMessage(), HTTP_OK, null);
        } else {
            LOGGER.log(DEBUG, "Failed to handle gRPC-Web request " + path(), e);
            won = complete(GrpcStatus.INTERNAL, null, HTTP_OK, null);
        }
        if (won) {
            notifyRequests(e);
            end(true);
        }
    }

    /**
     * After a terminal outcome this call won, release the admission once every application callback queued so far
     * has returned.
     *
     * @param won whether this call won the terminal outcome
     */
    private void end(final boolean won) {
        if (!won || !admitted) {
            return;
        }
        final Runnable release = () -> {
            if (admissionReleased.compareAndSet(false, true)) {
                web.admission().release();
            }
        };
        if (direct) {
            release.run();
        } else {
            executor.execute(release);
        }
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
        executor.execute(() -> runApp(() -> deliverError(app, error)));
    }

    private void deliverError(@NonNull final Pipeline<? super Bytes> app, @NonNull final Throwable error) {
        try {
            app.onError(error);
        } catch (final RuntimeException e) {
            LOGGER.log(DEBUG, "Service failed to handle an error for gRPC-Web call " + path(), e);
        }
    }

    private void cancelSubscription() {
        final Flow.Subscription previous = subscription.getAndSet(CANCELLED);
        if (previous != null && previous != CANCELLED) {
            try {
                previous.cancel();
            } catch (final RuntimeException e) {
                LOGGER.log(DEBUG, "Response subscription failed to cancel for gRPC-Web call " + path(), e);
            }
        }
    }

    /**
     * Run an application callback. In offload modes the running thread is recorded, so the deadline or a
     * cancellation can interrupt it, and an interrupt this call caused is cleared before the thread runs other work.
     */
    private void runApp(@NonNull final Runnable callback) {
        if (direct) {
            callback.run();
            return;
        }
        synchronized (appThreadLock) {
            appThread = Thread.currentThread();
        }
        try {
            callback.run();
        } finally {
            synchronized (appThreadLock) {
                appThread = null;
                if (interrupted) {
                    interrupted = false;
                    // Do not leak this call's interrupt into the next task of a pooled thread.
                    Thread.interrupted();
                }
            }
        }
    }

    /** Interrupt the application thread running one of this call's callbacks, if any. Never an event loop. */
    private void interruptApp() {
        synchronized (appThreadLock) {
            if (appThread != null && !interrupted) {
                interrupted = true;
                appThread.interrupt();
            }
        }
    }

    @NonNull
    private String path() {
        return "/" + route.serviceName() + "/" + route.methodName();
    }
}
