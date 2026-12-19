// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.helidon;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.metrics.GrpcMetrics;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * Maps the {@link GrpcMetrics} events of one native gRPC call onto the Helidon counters of its {@link PbjMethodRoute},
 * keeping the metric names and tags Helidon has always reported. One instance is created per call, because a failed
 * open is counted by its status, which is only known when the call completes.
 */
final class HelidonGrpcMetrics implements GrpcMetrics {
    private final PbjMethodRoute route;

    /** Set when the service failed to open the call; the failure is counted when the call completes. */
    private volatile boolean openFailed;

    HelidonGrpcMetrics(@NonNull final PbjMethodRoute route) {
        this.route = requireNonNull(route);
    }

    @Override
    public void callStarted(final String transport, final String service, final String method) {
        route.requestCounter().increment();
    }

    @Override
    public void callRejected(
            final String transport, final String service, final String method, final RejectReason reason) {
        switch (reason) {
            case BAD_CONTENT_TYPE, BAD_REQUEST ->
                route.failedHttpRequestCounter().increment();
            case OPEN_FAILED -> openFailed = true;
            default -> route.failedGrpcRequestCounter().increment();
        }
    }

    @Override
    public void callCompleted(
            final String transport, final String service, final String method, final GrpcStatus status, long nanos) {
        if (openFailed) {
            // A GrpcException thrown by open carries its status; anything else is reported as UNKNOWN.
            if (status == GrpcStatus.UNKNOWN) {
                route.failedUnknownRequestCounter().increment();
            } else {
                route.failedGrpcRequestCounter().increment();
            }
        }
    }

    @Override
    public void deadlineExceeded(final String transport, final String service, final String method) {
        route.deadlineExceededCounter().increment();
    }

    /** Count a call that failed before it was handled, for example because its response headers could not be sent. */
    void requestFailedBeforeStart() {
        route.failedUnknownRequestCounter().increment();
    }

    /** Count a response message that could not be written. */
    void responseFailed() {
        route.failedResponseCounter().increment();
    }
}
