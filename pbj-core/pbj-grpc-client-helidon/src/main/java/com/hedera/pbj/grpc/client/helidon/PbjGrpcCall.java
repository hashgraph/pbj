// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.helidon;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.GrpcFramer;
import com.hedera.pbj.grpc.common.client.ClientStreamTransport;
import com.hedera.pbj.grpc.common.client.GrpcClientCall;
import com.hedera.pbj.grpc.common.client.GrpcClientCallConfig;
import com.hedera.pbj.grpc.common.server.DeadlineScheduler;
import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.grpc.GrpcCall;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import io.helidon.common.buffers.BufferData;
import io.helidon.http.Header;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.Headers;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.webclient.http2.Http2ClientStream;
import io.helidon.webclient.http2.StreamTimeoutException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;

/**
 * A blocking, non-buffering wrapper around an HTTP2 stream that serves a single GRPC call.
 * A client can send requests via the sendRequest() method, and receive replies via a pipeline
 * that this call has been created with via the PbjGrpcClient.createCall() method.
 * <p>
 * The protocol logic lives in the shared {@link GrpcClientCall}; this class adapts it to a Helidon
 * {@link Http2ClientStream} and runs a blocking receive loop on the Helidon WebClient executor.
 * <p>
 * The blocking nature of the implementation allows us to delegate the flow control to the underlying
 * HTTP2 layer entirely. Replies are delivered on the receive loop thread, so this assumes that the
 * Pipeline.onNext() method is blocking as well.
 * <p>
 * If the onNext() method is not blocking and instead simply buffers incoming replies, then the pipeline
 * implementation is responsible for the flow control implementation by making the onNext() call block
 * sometimes, and/or delaying sending more requests via the sendRequest() method until buffered replies
 * have been processed. Without a proper flow control, a non-blocking pipeline risks running into OOMs
 * or otherwise causing resources starvation.
 *
 * @param <RequestT> request type
 * @param <ReplyT> reply type
 */
public class PbjGrpcCall<RequestT, ReplyT> implements GrpcCall<RequestT, ReplyT> {

    private static final BufferData EMPTY_BUFFER_DATA = BufferData.empty();
    private static final HeaderName GRPC_STATUS = HeaderNames.createFromLowercase("grpc-status");

    /** Trailers reporting success, used when Helidon never shows the call's status (see the receive loop). */
    private static final GrpcRequestHeaders OK_TRAILERS =
            new HelidonHeaders(WritableHeaders.create().set(GRPC_STATUS, "0"));

    private static final PbjGrpcNetworkBytesInspector NO_OP_NETWORK_BYTES_INSPECTOR =
            new PbjGrpcNetworkBytesInspector() {};

    private static PbjGrpcNetworkBytesInspector networkBytesInspector = NO_OP_NETWORK_BYTES_INSPECTOR;

    /**
     * Install a PbjGrpcNetworkBytesInspector, which may be null to reset it to no-op.
     * This is an internal API that isn't suited for general-purpose applications.
     * See `PbjGrpcNetworkBytesInspector` javadoc for more details.
     * This method is not thread-safe and relies on eventual consistency to take effect. So it's best to invoke it early
     * in the application startup.
     * @param networkBytesInspector a PbjGrpcNetworkBytesInspector instance
     */
    public static void setNetworkBytesInspector(PbjGrpcNetworkBytesInspector networkBytesInspector) {
        PbjGrpcCall.networkBytesInspector =
                networkBytesInspector != null ? networkBytesInspector : NO_OP_NETWORK_BYTES_INSPECTOR;
    }

    private final PbjGrpcClient grpcClient;
    private final Http2ClientStream clientStream;
    private final GrpcClientCall<RequestT, ReplyT> call;

    /**
     * Create a new GRPC call without a deadline. See the other constructor.
     */
    PbjGrpcCall(
            final PbjGrpcClient grpcClient,
            final Http2ClientStream clientStream,
            final ServiceInterface.RequestOptions requestOptions,
            final String fullMethodName,
            final Codec<RequestT> requestCodec,
            final Codec<ReplyT> replyCodec,
            final Pipeline<ReplyT> pipeline) {
        this(grpcClient, clientStream, requestOptions, fullMethodName, requestCodec, replyCodec, pipeline, null);
    }

    /**
     * Create a new GRPC call, send client HTTP2 headers, and start a replies receiving loop in the underlying Helidon
     * WebClient executor.
     * @param grpcClient GRPC client
     * @param clientStream a client stream
     * @param requestOptions options such as the authority, content type, etc.
     * @param fullMethodName a full GRPC method name that includes the fully-qualified service name and the method name
     * @param requestCodec a PBJ codec for requests that MUST correspond to the content type in the requestOptions
     * @param replyCodec a PBJ codec for replies that MUST correspond to the content type in the requestOptions
     * @param pipeline a pipeline for receiving replies
     * @param deadline the call deadline, or null for none
     */
    PbjGrpcCall(
            final PbjGrpcClient grpcClient,
            final Http2ClientStream clientStream,
            final ServiceInterface.RequestOptions requestOptions,
            final String fullMethodName,
            final Codec<RequestT> requestCodec,
            final Codec<ReplyT> replyCodec,
            final Pipeline<ReplyT> pipeline,
            final Duration deadline) {
        this.grpcClient = grpcClient;
        this.clientStream = clientStream;

        final PbjGrpcClientConfig config = grpcClient.getConfig();
        final String authority = requestOptions
                .authority()
                .orElseThrow(() -> new IllegalStateException("gRPC request requires an :authority value."));
        final GrpcClientCallConfig callConfig = new GrpcClientCallConfig(
                authority,
                requestOptions.contentType(),
                config.encoding(),
                config.acceptEncodings(),
                config.maxIncomingBufferSize() - GrpcDeframer.PREFIX_LENGTH,
                config.maxSize());
        this.call = new GrpcClientCall<>(
                fullMethodName,
                requestCodec,
                replyCodec,
                pipeline,
                requestOptions.metadata(),
                callConfig,
                deadline,
                DeadlineTimer.INSTANCE,
                new Transport());

        // send HEADERS frame
        call.start();

        grpcClient.callOpened(this);
        // We must start this loop only AFTER writing headers above because that operation initializes
        // an internal buffer in the clientStream. W/o that, we get NPEs when calling clientStream APIs.
        try {
            grpcClient.getWebClient().executor().submit(this::receiveRepliesLoop);
        } catch (final RuntimeException e) {
            // The caller gets the exception rather than a call; just reset the stream.
            grpcClient.callClosed(this);
            clientStream.cancel();
            clientStream.close();
            throw e;
        }
    }

    /**
     * Send a request to the service.
     * @param request a request object
     * @param endOfStream a flag indicating if this is the last request, useful for unary or server-streaming methods
     */
    @Override
    public void sendRequest(final RequestT request, final boolean endOfStream) {
        call.sendRequest(request, endOfStream);
    }

    @Override
    public void completeRequests() {
        call.completeRequests();
    }

    /**
     * Cancel this call: the stream is reset with RST_STREAM CANCELLED and the replies pipeline receives
     * {@code onError(GrpcException(CANCELLED))}. Does nothing if the call already ended.
     */
    @Override
    public void cancel() {
        call.cancel();
    }

    private boolean isStreamOpen() {
        return clientStream.streamState() != Http2StreamState.HALF_CLOSED_REMOTE
                && clientStream.streamState() != Http2StreamState.CLOSED;
    }

    private void receiveRepliesLoop() {
        try {
            Http2Headers http2Headers = null;
            do {
                try {
                    http2Headers = clientStream.readHeaders();
                } catch (StreamTimeoutException ignored) {
                    // FUTURE WORK: implement an uber timeout to return

                    // Ping the server on every timeout. This seems to create a bit of extra traffic.
                    // However, this seems to be the only way to detect a broken connection. Otherwise, we'd never know
                    // if the server died.
                    // FUTURE WORK: consider a separate KeepAlive timeout for these pings, so that we don't flood the
                    // network.
                    clientStream.sendPing();
                }
            } while (http2Headers == null && isStreamOpen() && !call.isCompleted());
            if (http2Headers == null && !call.isCompleted()) {
                // The stream ended while waiting, for example with a Trailers-Only error status. Read what arrived.
                http2Headers = clientStream.readHeaders();
            }

            if (http2Headers != null && http2Headers.httpHeaders() != null) {
                // Google GRPC server can report an erroneous grpc-status in the headers (Trailers-Only).
                call.onHeaders(new HelidonHeaders(http2Headers.httpHeaders()));
            }

            // read data from stream
            final BufferInput input = new BufferInput();
            while (!call.isCompleted()
                    && isStreamOpen()
                    && !clientStream.trailers().isDone()
                    && clientStream.hasEntity()) {
                final Http2FrameData frameData;
                try {
                    frameData = clientStream.readOne(grpcClient.getConfig().readTimeout());
                } catch (StreamTimeoutException e) {
                    // Check if the connection is alive. See a comment above about the KeepAlive timeout.
                    clientStream.sendPing();
                    // FUTURE WORK: implement an uber timeout to return
                    continue;
                }
                if (frameData != null) {
                    input.data = frameData.data();
                    call.onData(input, false);
                    input.data = null;
                }
            }
            if (call.isCompleted()) {
                return;
            }

            // PBJ GRPC server reports erroneous grpc-status in the trailer headers, because GRPC specification...
            // Google GRPC server can also use trailers to report the status in certain circumstances, such as when it
            // dies.
            // However, when it dies, the connection is often closed before we manage to receive anything, so we end up
            // with no errors and no replies whatsoever. In fact, we may never even receive the headers in a loop above,
            // we'll exit the loop because the stream gets closed though.
            try {
                final Headers trailers = clientStream
                        .trailers()
                        .get(grpcClient.getConfig().readTimeout().toMillis(), TimeUnit.MILLISECONDS);
                if (trailers != null && trailers.contains(GRPC_STATUS)) {
                    call.onTrailers(new HelidonHeaders(trailers));
                    return;
                }
            } catch (InterruptedException ignored) {
                // This is okayish. Reporting this as a replies error doesn't make sense. Re-throwing has no useful
                // effect.
            } catch (ExecutionException e) {
                call.onTransportError(GrpcStatus.UNAVAILABLE, e);
                return;
            } catch (TimeoutException ignored) {
                // This is okay, the server doesn't support trailers or died, or the trailers got lost.
            }
            // Helidon may not show the status at all, for example when the trailers are lost. As this client always
            // has, treat a stream that ended without an error status as a success.
            call.onTrailers(OK_TRAILERS);
        } catch (Throwable t) {
            // This method runs in the Helidon WebClient executor, so there's no need to re-throw the exception
            // as this won't produce any useful effects. We only report it to the replies pipeline here for
            // the application code to handle it:
            call.onTransportError(GrpcStatus.UNAVAILABLE, t);
        } finally {
            clientStream.close();
            grpcClient.callClosed(this);
        }
    }

    /** The Helidon side of the stream, driven by the shared call core. */
    private final class Transport implements ClientStreamTransport {
        @Override
        public void sendHeaders(final Iterable<Map.Entry<String, String>> headers) {
            final WritableHeaders<?> http2Headers = WritableHeaders.create();
            for (final Map.Entry<String, String> header : headers) {
                http2Headers.add(HeaderNames.create(header.getKey()), header.getValue());
            }
            http2Headers.add(Http2Headers.SCHEME_NAME, "http");
            try {
                clientStream.writeHeaders(Http2Headers.create(http2Headers), false);
            } catch (final IllegalStateException e) {
                // Helidon 4.5.6 rejects a new stream on a closed connection with an IllegalStateException, where
                // earlier versions failed the socket write instead. Keep reporting a closed connection as an I/O
                // failure.
                throw new UncheckedIOException(new IOException(e.getMessage(), e));
            }
        }

        /** Helidon's stream writer applies backpressure by blocking in {@link #sendMessage}, so there is nothing. */
        @Override
        public void awaitWritable() {
            // Nothing to do
        }

        /**
         * Write one framed message. Unlike the {@link ClientStreamTransport} contract asks, this blocks in Helidon's
         * writer while the server's flow-control window is full, with the call's send lock held; only other senders of
         * this call wait for it.
         */
        @Override
        public void sendMessage(final Bytes payload, final boolean compressed, final boolean endOfStream) {
            PbjGrpcCall.networkBytesInspector.sent(payload);
            final byte[] frame =
                    GrpcFramer.frame(compressed ? GrpcFramer.COMPRESSED_FLAG : GrpcFramer.UNCOMPRESSED_FLAG, payload);
            clientStream.writeData(BufferData.create(frame), endOfStream);
        }

        @Override
        public void halfClose() {
            clientStream.writeData(EMPTY_BUFFER_DATA, true);
        }

        @Override
        public void cancel() {
            clientStream.cancel();
            // Wake the receive loop if it is waiting for the response headers.
            clientStream.close();
        }

        /** Replies are delivered on the receive loop thread, so the loop blocks while the application handles one. */
        @Override
        public Executor callbackExecutor() {
            return GrpcServiceOptions.DIRECT_EXECUTOR;
        }

        /** Helidon returns flow-control credit itself as it reads DATA frames. */
        @Override
        public void messageConsumed(final int wireBytes) {
            // Nothing to do
        }

        @Override
        public void messageReceived(final Bytes wirePayload) {
            PbjGrpcCall.networkBytesInspector.received(wirePayload);
        }
    }

    /** A read-only view of Helidon headers. */
    private record HelidonHeaders(Headers headers) implements GrpcRequestHeaders {
        @Override
        public String get(final String lowerCaseName) {
            final List<String> values = getAll(lowerCaseName);
            return values.isEmpty() ? null : values.getFirst();
        }

        @Override
        public List<String> getAll(final String lowerCaseName) {
            final HeaderName name = HeaderNames.createFromLowercase(lowerCaseName);
            return headers.contains(name) ? headers.get(name).allValues() : List.of();
        }

        @Override
        public void forEach(final BiConsumer<String, String> action) {
            for (final Header header : headers) {
                for (final String value : header.allValues()) {
                    action.accept(header.name(), value);
                }
            }
        }
    }

    /** Feeds a Helidon buffer to the deframer. */
    private static final class BufferInput implements GrpcDeframer.Input {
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
        public void read(final byte[] destination, final int offset, final int length) {
            data.read(destination, offset, length);
        }
    }

    /**
     * Runs call deadlines on one shared daemon timer thread, created on first use. Expired deadlines are handed to a
     * virtual thread, so the reply pipeline's {@code onError} never runs on the timer thread.
     */
    private static final class DeadlineTimer implements DeadlineScheduler {
        static final DeadlineTimer INSTANCE = new DeadlineTimer();

        @Override
        public Cancellable schedule(final long delayNanos, final Runnable task) {
            final ScheduledFuture<?> future =
                    Holder.TIMER.schedule(() -> Thread.startVirtualThread(task), delayNanos, TimeUnit.NANOSECONDS);
            return () -> future.cancel(false);
        }

        /** Creates the timer thread on first use. */
        private static final class Holder {
            static final ScheduledThreadPoolExecutor TIMER = createTimer();

            private static ScheduledThreadPoolExecutor createTimer() {
                final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, runnable -> {
                    final Thread thread = new Thread(runnable, "pbj-grpc-client-deadlines");
                    thread.setDaemon(true);
                    return thread;
                });
                timer.setRemoveOnCancelPolicy(true);
                return timer;
            }
        }
    }
}
