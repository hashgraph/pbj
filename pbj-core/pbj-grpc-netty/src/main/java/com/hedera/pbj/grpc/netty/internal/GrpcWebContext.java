// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.server.GrpcRouter;
import com.hedera.pbj.grpc.common.web.GrpcWebCors;
import com.hedera.pbj.grpc.common.web.GrpcWebLimits;
import com.hedera.pbj.grpc.netty.PbjGrpcWebConfig;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;

/**
 * gRPC-Web on one running listener: its configuration, CORS policy and limits, and the admission counter shared by
 * every connection of the listener.
 *
 * @param config the configuration
 * @param cors the CORS policy
 * @param limits the timeouts, call limit and cookie setting
 * @param admission bounds the calls admitted at once on the listener
 */
public record GrpcWebContext(
        @NonNull PbjGrpcWebConfig config,
        @NonNull GrpcWebCors cors,
        @NonNull GrpcWebLimits limits,
        @NonNull GrpcWebLimits.Admission admission) {
    /** Validates the arguments. */
    public GrpcWebContext {
        requireNonNull(config, "config");
        requireNonNull(cors, "cors");
        requireNonNull(limits, "limits");
        requireNonNull(admission, "admission");
    }

    /**
     * Create the runtime state for a listener, with a new admission counter.
     *
     * @param config the listener's gRPC-Web configuration, or null if it does not serve gRPC-Web
     * @return the state, or null if gRPC-Web is not served
     */
    @Nullable
    static GrpcWebContext of(@Nullable final PbjGrpcWebConfig config) {
        if (config == null) {
            return null;
        }
        final GrpcWebLimits limits = config.limits();
        return new GrpcWebContext(config, config.cors(), limits, limits.newAdmission());
    }

    /**
     * Get the route a gRPC-Web call uses: the native route, with the configured gRPC-Web options if there are any.
     *
     * @param route the native route
     * @return the route for gRPC-Web
     */
    @NonNull
    GrpcRouter.Route webRoute(@NonNull final GrpcRouter.Route route) {
        if (config.serviceOptions() == null) {
            return route;
        }
        return new GrpcRouter.Route(
                route.service(), route.method(), config.serviceOptions(), route.serviceName(), route.methodName());
    }
}
