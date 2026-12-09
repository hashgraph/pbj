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
 * most once, last. Response methods may be called from any thread, but never concurrently with each other.
 */
public interface ServerStreamTransport {
    /**
     * Send the response headers: {@code :status 200} plus the gRPC headers.
     *
     * @param contentType the response content type
     * @param encoding the {@code grpc-encoding} of response messages
     * @param acceptEncoding the {@code grpc-accept-encoding} value
     */
    void sendHeaders(String contentType, String encoding, String acceptEncoding);

    /**
     * Send one response message. The message is already framed with its 5-byte prefix. May block per the transport's
     * backpressure rules.
     *
     * @param framedMessage the framed message
     */
    void sendMessage(Bytes framedMessage);

    /**
     * Send the trailers that end the response.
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
     * Return inbound flow-control credit. Called once the application has handled a request message, or for data
     * that arrived after the call completed. Bytes of a message that is never completed are not returned; the
     * transport releases them when the stream closes. May be called from any thread.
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
