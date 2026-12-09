// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.metrics;

import com.hedera.pbj.runtime.grpc.GrpcStatus;

/**
 * Listener for gRPC transport events, for example to feed a metrics registry. Every method has an empty default, so
 * implementations override only what they need. Methods are called on transport, application and scheduler threads,
 * so implementations must be thread-safe and must not block.
 *
 * <p>The {@code transport} argument is the protocol name, such as {@code "grpc"} for native gRPC or
 * {@code "grpc-web"}, not the name of the network stack. {@code service} is the full service name, such as
 * {@code "example.HelloService"}, and {@code method} the method name.
 *
 * <p>For each call that starts, {@link #callStarted} is followed by exactly one {@link #callCompleted}. A rejected
 * call additionally reports {@link #callRejected} before it completes.
 */
public interface GrpcMetrics {
    /** A listener that ignores every event. */
    GrpcMetrics NOOP = new GrpcMetrics() {};

    /** A call has been routed to a service method and is starting. */
    default void callStarted(String transport, String service, String method) {}

    /** A call was rejected before the application handled it. */
    default void callRejected(String transport, String service, String method, RejectReason reason) {}

    /** A call has ended with the given status, {@code nanos} after its request headers were received. */
    default void callCompleted(String transport, String service, String method, GrpcStatus status, long nanos) {}

    /** A request message of {@code bytes} wire bytes, including the 5-byte prefix, was received. */
    default void messageReceived(String transport, String service, String method, int bytes) {}

    /** A response message of {@code bytes} wire bytes, including the 5-byte prefix, was sent. */
    default void messageSent(String transport, String service, String method, int bytes) {}

    /** A call's deadline expired before it completed. */
    default void deadlineExceeded(String transport, String service, String method) {}

    /** A connection was opened. */
    default void connectionOpened(String transport) {}

    /** A connection was closed. */
    default void connectionClosed(String transport) {}

    /** The executor running application callbacks is at its limit, so callbacks are queuing. */
    default void executorSaturated(String transport) {}

    /** Why a call was rejected. */
    enum RejectReason {
        /** The request content type was not a gRPC content type. */
        BAD_CONTENT_TYPE,
        /** The request message encoding is not supported. */
        UNSUPPORTED_ENCODING,
        /** No service method matches the request path. */
        NOT_FOUND,
        /** The request was malformed. */
        BAD_REQUEST,
        /** The service failed to open the call. */
        OPEN_FAILED,
        /** The server is overloaded. */
        OVERLOADED
    }
}
