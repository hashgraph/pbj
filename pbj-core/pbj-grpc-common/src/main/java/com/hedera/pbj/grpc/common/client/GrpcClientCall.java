// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.client;

import static java.lang.System.Logger.Level.DEBUG;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.GrpcFramer;
import com.hedera.pbj.grpc.common.GrpcHeaderNames;
import com.hedera.pbj.grpc.common.compression.GrpcCompressionRegistry;
import com.hedera.pbj.grpc.common.server.DeadlineScheduler;
import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import com.hedera.pbj.grpc.common.server.GrpcTimeout;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.grpc.GrpcCall;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The transport-neutral state machine of one client call. A transport creates one per stream, calls {@link #start()}
 * to send the request headers, then feeds it the response with {@link #onHeaders}, {@link #onData} and
 * {@link #onTrailers}, or {@link #onTransportError} if the stream fails. The application sends requests through the
 * {@link GrpcCall} methods and receives replies through its {@link Pipeline}.
 *
 * <p>Threading:
 * <ul>
 *   <li>{@link #start()}, {@link #onHeaders}, {@link #onData} and {@link #onTrailers} are called by the transport, one
 *       at a time, in order.
 *   <li>{@link #cancel()} and {@link #onTransportError} may be called from any thread, including while the transport
 *       is delivering response data on another thread. The deadline fires on the {@link DeadlineScheduler}'s thread.
 *   <li>{@link #sendRequest} and {@link #completeRequests()} may be called from any thread; they are serialized.
 *   <li>Reply callbacks run on {@link ClientStreamTransport#callbackExecutor()}, one at a time. A cancellation never
 *       waits for a running {@code onNext}: its {@code onError} is delivered once {@code onNext} returns.
 * </ul>
 *
 * <p>Exactly one terminal callback reaches the reply pipeline: {@code onComplete} or {@code onError} after
 * {@code clientEndStreamReceived} when the server ends the call, or {@code onError} alone when the call ends locally
 * by {@link #cancel()}, the deadline, a transport error or a reply that cannot be handled. Replies not yet delivered
 * when a call ends locally are dropped. Errors are always {@link GrpcException}s.
 *
 * @param <Req> the request type
 * @param <Rep> the reply type
 */
public final class GrpcClientCall<Req, Rep> implements GrpcCall<Req, Rep> {
    static {
        GrpcCompressionRegistry.initialize();
    }

    private static final System.Logger LOGGER = System.getLogger(GrpcClientCall.class.getName());

    private final String fullMethodName;
    private final Codec<Req> requestCodec;
    private final Codec<Rep> replyCodec;
    private final Pipeline<Rep> replies;
    private final Map<String, String> metadata;
    private final GrpcClientCallConfig config;

    @Nullable
    private final Duration deadline;

    private final DeadlineScheduler scheduler;
    private final ClientStreamTransport transport;
    private final Executor executor;
    private final String requestEncoding;

    /** The compressor for request messages, or null for identity. */
    @Nullable
    private final GrpcCompression.Compressor requestCompressor;

    /** Set once by the first terminal outcome. */
    private final AtomicBoolean completed = new AtomicBoolean();

    /** Whether the call ended locally rather than by the server; replies not yet delivered are dropped. */
    private volatile boolean aborted;

    /** Whether request messages must no longer be sent, because the stream was reset or never opened. */
    private volatile boolean discardSends;

    @Nullable
    private volatile DeadlineScheduler.Cancellable deadlineTask;

    /** When the deadline started, by {@link System#nanoTime()}, and its length, or -1 for no deadline. */
    private volatile long deadlineStartNanos;

    private volatile long deadlineNanos = -1;

    /** Held while a reply callback runs, so callbacks never overlap. */
    private final ReentrantLock deliveryLock = new ReentrantLock();

    /** The terminal callback, once it may be delivered. */
    @Nullable
    private volatile Runnable terminal;

    private final AtomicBoolean terminalDelivered = new AtomicBoolean();

    /** A reply that failed after the server ended the call; reported instead of the server's outcome. */
    @Nullable
    private volatile GrpcException replyFailure;

    /** Orders request messages and the half-close. */
    private final ReentrantLock sendLock = new ReentrantLock();

    /** Whether the application finished sending. Written under {@link #sendLock}. */
    private volatile boolean requestsCompleted;

    // Accessed only by the transport thread.
    private final GrpcDeframer deframer;
    private GrpcCompression.Decompressor decompressor;

    /** Bytes taken by the deframer that are not yet accounted to a reply. */
    private long uncreditedBytes;

    /**
     * Create a call. Nothing is sent until {@link #start()}.
     *
     * @param fullMethodName the service and method name, such as {@code "pkg.Service/Method"}
     * @param requestCodec the codec for requests
     * @param replyCodec the codec for replies
     * @param replies the application's reply pipeline
     * @param metadata the application metadata sent as request headers; names must not start with {@code "grpc-"}
     * @param config the client settings
     * @param deadline the call deadline measured from {@link #start()}, or null for none
     * @param scheduler the scheduler for the deadline
     * @param transport the transport side of the stream
     */
    public GrpcClientCall(
            @NonNull final String fullMethodName,
            @NonNull final Codec<Req> requestCodec,
            @NonNull final Codec<Rep> replyCodec,
            @NonNull final Pipeline<Rep> replies,
            @Nullable final Map<String, String> metadata,
            @NonNull final GrpcClientCallConfig config,
            @Nullable final Duration deadline,
            @NonNull final DeadlineScheduler scheduler,
            @NonNull final ClientStreamTransport transport) {
        this.fullMethodName = requireNonNull(fullMethodName);
        this.requestCodec = requireNonNull(requestCodec);
        this.replyCodec = requireNonNull(replyCodec);
        this.replies = requireNonNull(replies);
        this.metadata = metadata == null ? Map.of() : metadata;
        this.config = requireNonNull(config);
        this.deadline = deadline;
        this.scheduler = requireNonNull(scheduler);
        this.transport = requireNonNull(transport);
        this.executor = requireNonNull(transport.callbackExecutor());
        final GrpcCompression.Compressor compressor = GrpcCompression.IDENTITY.equals(config.encoding())
                ? null
                : GrpcCompression.getCompressor(config.encoding());
        this.requestCompressor = compressor;
        this.requestEncoding = compressor == null ? GrpcCompression.IDENTITY : config.encoding();
        this.decompressor = GrpcCompression.getDecompressor(GrpcCompression.IDENTITY);
        this.deframer =
                new GrpcDeframer(config.maxMessageSizeBytes(), GrpcStatus.RESOURCE_EXHAUSTED, this::onWireMessage);
    }

    /**
     * Send the request headers and start the deadline. Does nothing if the call was already cancelled.
     *
     * @throws IllegalArgumentException if a metadata name starts with {@code "grpc-"}; nothing is sent
     * @throws RuntimeException if the transport fails to send the headers; the call is then complete and nothing is
     *     delivered to the reply pipeline
     */
    public void start() {
        if (completed.get()) {
            // Cancelled before starting: send nothing.
            return;
        }
        final long startNanos = System.nanoTime();
        final long timeoutNanos = deadline == null ? -1 : saturatedNanos(deadline);
        final List<Map.Entry<String, String>> headers = requestHeaders(timeoutNanos);
        try {
            transport.sendHeaders(headers);
        } catch (final RuntimeException e) {
            completed.set(true);
            discardSends = true;
            throw e;
        }
        if (timeoutNanos >= 0) {
            deadlineStartNanos = startNanos;
            deadlineNanos = timeoutNanos;
            final long remaining = Math.max(0, timeoutNanos - (System.nanoTime() - startNanos));
            deadlineTask = scheduler.schedule(remaining, this::deadlineExceeded);
            if (completed.get()) {
                cancelDeadline();
            }
        }
    }

    @NonNull
    private List<Map.Entry<String, String>> requestHeaders(final long timeoutNanos) {
        final List<Map.Entry<String, String>> headers = new ArrayList<>(8 + metadata.size());
        headers.add(Map.entry(":method", "POST"));
        headers.add(Map.entry(":path", "/" + fullMethodName));
        if (config.authority() != null) {
            headers.add(Map.entry(":authority", config.authority()));
        }
        headers.add(Map.entry(GrpcHeaderNames.TE, "trailers"));
        headers.add(Map.entry(GrpcHeaderNames.CONTENT_TYPE, config.contentType()));
        headers.add(Map.entry(GrpcHeaderNames.GRPC_ENCODING, requestEncoding));
        headers.add(Map.entry(
                GrpcHeaderNames.GRPC_ACCEPT_ENCODING,
                config.acceptEncodings().isEmpty()
                        ? GrpcCompression.IDENTITY
                        : String.join(",", config.acceptEncodings())));
        if (timeoutNanos >= 0) {
            headers.add(Map.entry(GrpcHeaderNames.GRPC_TIMEOUT, GrpcTimeout.toHeaderValue(timeoutNanos)));
        }
        for (final Map.Entry<String, String> entry : metadata.entrySet()) {
            // HTTP/2 header names are lower-case.
            final String name = entry.getKey().toLowerCase(Locale.ROOT);
            if (name.startsWith("grpc-")) {
                throw new IllegalArgumentException(
                        "Custom metadata key names must not start with grpc- prefix, got: " + entry.getKey());
            }
            if (entry.getValue() != null) {
                headers.add(Map.entry(name, entry.getValue()));
            }
        }
        return headers;
    }

    private static long saturatedNanos(@NonNull final Duration duration) {
        try {
            return Math.max(0, duration.toNanos());
        } catch (final ArithmeticException e) {
            return duration.isNegative() ? 0 : Long.MAX_VALUE;
        }
    }

    private void cancelDeadline() {
        final DeadlineScheduler.Cancellable scheduled = deadlineTask;
        if (scheduled != null) {
            scheduled.cancel();
        }
    }

    private void deadlineExceeded() {
        abort(new GrpcException(GrpcStatus.DEADLINE_EXCEEDED), true);
    }

    /**
     * The status to report for one from the server. The server enforces the deadline too, so its cancel may arrive
     * just before the local deadline fires: once the deadline has passed, {@code CANCELLED} is reported as
     * {@code DEADLINE_EXCEEDED}, as grpc-java does.
     */
    @NonNull
    private GrpcStatus statusAfterDeadline(@NonNull final GrpcStatus status) {
        final long timeout = deadlineNanos;
        return status == GrpcStatus.CANCELLED && timeout >= 0 && System.nanoTime() - deadlineStartNanos >= timeout
                ? GrpcStatus.DEADLINE_EXCEEDED
                : status;
    }

    /**
     * Whether the call has reached its terminal state.
     *
     * @return true once the call ended for any reason
     */
    public boolean isCompleted() {
        return completed.get();
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Requests, called by the application

    /**
     * Send a request. Blocks while the transport applies backpressure. Requests sent after the call was cancelled or
     * its deadline expired are dropped.
     *
     * @param request the request
     * @param endOfStream whether this is the last request
     * @throws IllegalStateException if the requests were already completed
     */
    @Override
    public void sendRequest(@NonNull final Req request, final boolean endOfStream) {
        requireNonNull(request);
        if (requestsCompleted) {
            throw new IllegalStateException("Requests were already completed");
        }
        final Bytes bytes = requestCodec.toBytes(request);
        final GrpcCompression.Compressor compressor = requestCompressor;
        final Bytes payload = compressor == null ? bytes : compressor.compress(bytes);
        if (!discardSends) {
            // Backpressure may block here, never while holding a lock.
            transport.awaitWritable();
        }
        sendLock.lock();
        try {
            if (requestsCompleted) {
                throw new IllegalStateException("Requests were already completed");
            }
            requestsCompleted = endOfStream;
            if (!discardSends) {
                transport.sendMessage(payload, compressor != null, endOfStream);
            }
        } finally {
            sendLock.unlock();
        }
    }

    /** Half-close the stream. Does nothing if the requests were already completed. */
    @Override
    public void completeRequests() {
        sendLock.lock();
        try {
            if (requestsCompleted) {
                return;
            }
            requestsCompleted = true;
            if (!discardSends) {
                transport.halfClose();
            }
        } finally {
            sendLock.unlock();
        }
    }

    /**
     * Cancel the call: reset the stream and deliver {@code onError(GrpcException(CANCELLED))} to the reply pipeline.
     * Does nothing if the call already ended. May be called from any thread.
     */
    @Override
    public void cancel() {
        abort(new GrpcException(GrpcStatus.CANCELLED), true);
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Transport events

    /**
     * Handle the response headers. Headers carrying {@code grpc-status} are a Trailers-Only response and are handled
     * as {@link #onTrailers}.
     *
     * @param headers the response headers, without pseudo-headers
     */
    public void onHeaders(@NonNull final GrpcRequestHeaders headers) {
        if (headers.get(GrpcHeaderNames.GRPC_STATUS) != null) {
            onTrailers(headers);
            return;
        }
        if (completed.get()) {
            return;
        }
        try {
            decompressor = GrpcCompression.determineDecompressor(headers.getAll(GrpcHeaderNames.GRPC_ENCODING));
        } catch (final IllegalStateException e) {
            abort(new GrpcException(GrpcStatus.INTERNAL, e.getMessage(), e), true);
        }
    }

    /**
     * Handle response bytes from a DATA frame.
     *
     * @param data the bytes; all available bytes are consumed unless the call fails part way
     * @param endOfStream whether the server ended the stream with this frame, without trailers, which is an error
     */
    public void onData(@NonNull final GrpcDeframer.Input data, final boolean endOfStream) {
        if (completed.get()) {
            // Return credit for ignored data, and for any partial reply left when the call ended.
            final long ignored = data.available() + uncreditedBytes;
            uncreditedBytes = 0;
            creditBytes(ignored);
            return;
        }
        final int available = data.available();
        try {
            deframer.add(data);
        } catch (final RuntimeException e) {
            // Credit everything not handed to the application: the failed reply, a partial one, unread data.
            // Replies completed before the failure were already subtracted and are credited once handled.
            final long discarded = uncreditedBytes + available;
            uncreditedBytes = 0;
            creditBytes(discarded);
            abort(asGrpcException(e), true);
            return;
        }
        uncreditedBytes += available;
        if (endOfStream) {
            creditBytes(uncreditedBytes);
            uncreditedBytes = 0;
            finish(new GrpcException(GrpcStatus.INTERNAL, "Server ended the stream without trailers"));
        }
    }

    /**
     * Handle the trailers that end the response: {@code grpc-status} 0 completes the call, anything else fails it with
     * a {@link GrpcException} carrying the status and the percent-decoded {@code grpc-message}. A missing or invalid
     * status is {@link GrpcStatus#UNKNOWN}.
     *
     * @param trailers the trailers
     */
    public void onTrailers(@NonNull final GrpcRequestHeaders trailers) {
        creditBytes(uncreditedBytes);
        uncreditedBytes = 0;
        if (completed.get()) {
            return;
        }
        final GrpcException error = statusError(trailers);
        if (error != null && statusAfterDeadline(error.status()) != error.status()) {
            finish(new GrpcException(GrpcStatus.DEADLINE_EXCEEDED, error.getMessage()));
        } else {
            finish(error);
        }
    }

    /**
     * The stream or its connection failed. The reply pipeline gets {@code onError(GrpcException(status, cause))}.
     * Nothing is sent. May be called from any thread; does nothing if the call already ended.
     *
     * @param status the status to report, such as {@link GrpcStatus#UNAVAILABLE}
     * @param cause the failure, if any
     */
    public void onTransportError(@NonNull final GrpcStatus status, @Nullable final Throwable cause) {
        abort(new GrpcException(statusAfterDeadline(requireNonNull(status)), cause), false);
    }

    /** Receives each complete reply from the deframer, on the transport thread. */
    private void onWireMessage(final int compressionFlag, @NonNull final Bytes payload) {
        final int wireBytes = GrpcDeframer.PREFIX_LENGTH + (int) payload.length();
        // From here the reply's credit is returned once it has been handled.
        uncreditedBytes -= wireBytes;
        if (completed.get()) {
            transport.messageConsumed(wireBytes);
            return;
        }
        transport.messageReceived(payload);
        final GrpcCompression.Decompressor messageDecompressor = decompressor;
        execute(() -> deliverReply(compressionFlag, payload, messageDecompressor, wireBytes));
    }

    private void creditBytes(long bytes) {
        while (bytes > 0) {
            final int chunk = (int) Math.min(bytes, Integer.MAX_VALUE);
            transport.messageConsumed(chunk);
            bytes -= chunk;
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Reply delivery, on the callback executor

    private void deliverReply(
            final int compressionFlag,
            @NonNull final Bytes payload,
            @NonNull final GrpcCompression.Decompressor messageDecompressor,
            final int wireBytes) {
        deliveryLock.lock();
        try {
            if (!aborted) {
                parseAndDeliver(compressionFlag, payload, messageDecompressor);
            }
        } finally {
            deliveryLock.unlock();
            transport.messageConsumed(wireBytes);
        }
        drainTerminal();
    }

    private void parseAndDeliver(
            final int compressionFlag,
            @NonNull final Bytes payload,
            @NonNull final GrpcCompression.Decompressor messageDecompressor) {
        final Rep reply;
        try {
            final Bytes message = compressionFlag == GrpcFramer.COMPRESSED_FLAG
                    ? GrpcCompression.decompress(messageDecompressor, payload, config.maxMessageSizeBytes())
                    : payload;
            reply = replyCodec.parse(
                    message.toReadableSequentialData(),
                    false,
                    false,
                    Codec.DEFAULT_MAX_DEPTH,
                    config.maxFieldSizeBytes());
        } catch (final ParseException e) {
            failReply(new GrpcException(GrpcStatus.INTERNAL, "Failed to parse reply", e));
            return;
        } catch (final RuntimeException e) {
            failReply(asGrpcException(e));
            return;
        }
        try {
            replies.onNext(reply);
        } catch (final RuntimeException e) {
            failReply(new GrpcException(GrpcStatus.CANCELLED, "Reply pipeline failed", e));
        }
    }

    /**
     * A reply could not be handled. Called with {@link #deliveryLock} held. If the server already ended the call,
     * which happens when replies are still queued on an offloading executor as the trailers arrive, its outcome is
     * not yet delivered: the failure replaces it, still after {@code clientEndStreamReceived}, and later replies are
     * dropped.
     */
    private void failReply(@NonNull final GrpcException error) {
        if (!abort(error, true) && !aborted) {
            replyFailure = error;
            aborted = true;
        }
    }

    /** The server ended the call: deliver the end of stream and the outcome after any queued replies. */
    private void finish(@Nullable final GrpcException error) {
        if (!completed.compareAndSet(false, true)) {
            return;
        }
        cancelDeadline();
        final Runnable callback = () -> {
            try {
                replies.clientEndStreamReceived();
            } catch (final RuntimeException e) {
                LOGGER.log(DEBUG, "Reply pipeline failed to handle the end of stream of " + fullMethodName, e);
            }
            final GrpcException failure = replyFailure != null ? replyFailure : error;
            if (failure == null) {
                replies.onComplete();
            } else {
                replies.onError(failure);
            }
        };
        execute(() -> {
            terminal = callback;
            drainTerminal();
        });
    }

    /**
     * The call ended locally: drop queued replies and deliver the error as soon as no callback is running.
     *
     * @return true if this ended the call, false if it had already ended
     */
    private boolean abort(@NonNull final GrpcException error, final boolean resetStream) {
        if (!completed.compareAndSet(false, true)) {
            return false;
        }
        aborted = true;
        cancelDeadline();
        if (resetStream) {
            discardSends = true;
            try {
                transport.cancel();
            } catch (final RuntimeException e) {
                LOGGER.log(DEBUG, "Failed to reset the stream of " + fullMethodName, e);
            }
        }
        terminal = () -> replies.onError(error);
        execute(this::drainTerminal);
        return true;
    }

    /**
     * Deliver the terminal callback if it is ready and no other callback is running. Whoever finishes a callback
     * calls this again, so a terminal callback set meanwhile is never lost.
     */
    private void drainTerminal() {
        if (terminal == null || deliveryLock.isHeldByCurrentThread() || !deliveryLock.tryLock()) {
            return;
        }
        try {
            final Runnable callback = terminal;
            if (callback != null && terminalDelivered.compareAndSet(false, true)) {
                callback.run();
            }
        } catch (final RuntimeException e) {
            LOGGER.log(DEBUG, "Reply pipeline failed to handle the end of " + fullMethodName, e);
        } finally {
            deliveryLock.unlock();
        }
    }

    private void execute(@NonNull final Runnable task) {
        try {
            executor.execute(task);
        } catch (final RejectedExecutionException e) {
            // The executor is shutting down; run the task here rather than lose a callback or its credit.
            task.run();
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Status

    @Nullable
    private static GrpcException statusError(@NonNull final GrpcRequestHeaders trailers) {
        final String statusValue = trailers.get(GrpcHeaderNames.GRPC_STATUS);
        final String message = percentDecode(trailers.get(GrpcHeaderNames.GRPC_MESSAGE));
        if (statusValue == null) {
            return new GrpcException(GrpcStatus.UNKNOWN, message == null ? "Missing grpc-status" : message);
        }
        final int code;
        try {
            code = Integer.parseInt(statusValue.trim());
        } catch (final NumberFormatException e) {
            return new GrpcException(GrpcStatus.UNKNOWN, "Invalid grpc-status: " + statusValue);
        }
        if (code == 0) {
            return null;
        }
        final GrpcStatus[] statuses = GrpcStatus.values();
        final GrpcStatus status = code > 0 && code < statuses.length ? statuses[code] : GrpcStatus.UNKNOWN;
        return new GrpcException(status, message);
    }

    @NonNull
    private static GrpcException asGrpcException(@NonNull final RuntimeException e) {
        return e instanceof final GrpcException grpcException
                ? grpcException
                : new GrpcException(GrpcStatus.INTERNAL, e.getMessage(), e);
    }

    /**
     * Decode a percent-encoded {@code grpc-message}. Malformed escapes are kept as they are.
     *
     * @param value the header value, or null
     * @return the decoded message, or null
     */
    @Nullable
    static String percentDecode(@Nullable final String value) {
        if (value == null || value.indexOf('%') < 0) {
            return value;
        }
        final ByteArrayOutputStream out = new ByteArrayOutputStream(value.length());
        int i = 0;
        while (i < value.length()) {
            final char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()) {
                final int high = Character.digit(value.charAt(i + 1), 16);
                final int low = Character.digit(value.charAt(i + 2), 16);
                if (high >= 0 && low >= 0) {
                    out.write((high << 4) | low);
                    i += 3;
                    continue;
                }
            }
            final int codePoint = value.codePointAt(i);
            out.writeBytes(Character.toString(codePoint).getBytes(StandardCharsets.UTF_8));
            i += Character.charCount(codePoint);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
