// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.concurrent.Executor;

/**
 * The transport side of one server stream, implemented by each transport and driven by {@link GrpcServerCall}.
 *
 * <p>{@link GrpcServerCall} calls {@link #sendHeaders} at most once, before any message, and {@link #sendTrailers} at
 * most once, last. The send methods must not block: they write or enqueue, and the transport keeps their order. They
 * may be called from any thread, but never concurrently with each other. Backpressure is applied separately by
 * {@link #awaitWritable()}, which the call invokes from application threads outside any lock.
 */
public interface ServerStreamTransport {
    /**
     * Send the response headers: {@code :status 200} plus the gRPC headers. Must not block.
     *
     * @param contentType the response content type
     * @param encoding the {@code grpc-encoding} of response messages
     * @param acceptEncoding the {@code grpc-accept-encoding} value
     */
    void sendHeaders(String contentType, String encoding, String acceptEncoding);

    /**
     * Wait until the stream can accept more response data, for backpressure. Called by {@link GrpcServerCall} on the
     * thread of the application's {@code onNext}, before {@link #sendMessage}, holding no lock. May block on other
     * threads, for example until writable or until a write timeout fails the stream. Must return immediately when
     * called on a thread that must never block, such as any Netty event loop, not only the stream's own.
     */
    void awaitWritable();

    /**
     * Send one response message. Must not block. The transport writes the 5-byte gRPC prefix (compression flag and
     * length) followed by the payload into its own buffer, so the payload is copied once.
     *
     * @param payload the message payload, already compressed if {@code compressed} is true
     * @param compressed whether the payload is compressed with the response {@code grpc-encoding}
     * @return true if the message was queued for sending, false if the transport dropped it because the stream is
     *     closed or has failed
     */
    boolean sendMessage(Bytes payload, boolean compressed);

    /**
     * Send the trailers that end the response. Must not block.
     *
     * @param status the gRPC status
     * @param message the status message, not yet percent-encoded, or null
     * @param trailersOnly true if no headers were sent, so the trailers must be sent as a Trailers-Only response
     *     including {@code :status} and {@code content-type}
     * @param httpStatus the HTTP status for a Trailers-Only response, otherwise 200
     */
    void sendTrailers(GrpcStatus status, @Nullable String message, boolean trailersOnly, int httpStatus);

    /** Reset the stream with RST_STREAM CANCELLED. */
    void reset();

    /** Close the connection this stream belongs to. */
    void closeConnection();

    /**
     * Return inbound flow-control credit. Called once the application has handled a request message, for the bytes of
     * a partial message while no whole message waits (see {@link com.hedera.pbj.grpc.common.InboundCredit}), and for
     * bytes the call discards: data arriving after the call completed, and the bytes of a message that failed. Every
     * byte passed to {@link GrpcServerCall#onData} is credited unless the stream is cancelled. May be called from any
     * thread.
     *
     * @param wireBytes the number of bytes handled, including message prefixes
     */
    void messageConsumed(int wireBytes);

    /**
     * The executor that runs this stream's application callbacks, chosen by the transport from the service's
     * {@link GrpcServiceOptions#executor()} and its own configuration. It must run the tasks of one stream one at a
     * time, in order. Return {@link GrpcServiceOptions#DIRECT_EXECUTOR} to run callbacks on the calling transport
     * thread without allocating a task per message.
     *
     * @return the executor for application callbacks
     */
    Executor callbackExecutor();
}
