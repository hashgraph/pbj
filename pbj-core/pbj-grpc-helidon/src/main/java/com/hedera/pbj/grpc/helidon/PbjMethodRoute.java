// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.helidon;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.server.GrpcRouter;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import io.helidon.http.HttpPrologue;
import io.helidon.http.PathMatcher;
import io.helidon.http.PathMatchers;
import io.helidon.metrics.api.Counter;
import io.helidon.metrics.api.MeterRegistry;
import io.helidon.metrics.api.Metrics;
import io.helidon.metrics.api.Tag;
import java.util.Map;
import java.util.Set;

/**
 * Represents a route in a {@link PbjRouting} that corresponds to a specific gRPC service method. An
 * instance of this class is created for each gRPC method on a {@link ServiceInterface} registered
 * with a {@link PbjRouting}.
 */
final class PbjMethodRoute extends PbjRoute {
    private static final String SEP = "/";

    @NonNull
    private final ServiceInterface service;

    @NonNull
    private final PbjGrpcServiceConfig serviceConfig;

    @NonNull
    private final ServiceInterface.Method method;

    @NonNull
    private final String fullPath;

    @NonNull
    private final PathMatcher pathMatcher;

    // Metrics related fields. These can safely be reused across threads and invocations
    private static final String SCOPE = "vendor";
    private static final String SERVICE_TAG = "service";
    private static final String METHOD_TAG = "method";
    private static final String FAILURE_TAG = "failure";
    private static final String TRANSPORT_TAG = "transport";

    @NonNull
    private final Counter requestCounter;

    @NonNull
    private final Counter failedGrpcRequestCounter;

    @NonNull
    private final Counter failedHttpRequestCounter;

    @NonNull
    private final Counter failedUnknownRequestCounter;

    @NonNull
    private final Counter failedResponseCounter;

    @NonNull
    private final Counter deadlineExceededCounter;

    /** The route for the shared server call core, for the last maximum message size requested. */
    @Nullable
    private volatile GrpcRouter.Route grpcRoute;

    /**
     * Constructor
     *
     * @param service The service that the method belongs to
     * @param method The method that this route represents
     */
    PbjMethodRoute(
            @NonNull final ServiceInterface service,
            @NonNull final PbjGrpcServiceConfig serviceConfig,
            @NonNull final ServiceInterface.Method method) {
        this(service, serviceConfig, method, "grpc");
    }

    /** Creates a route whose counters are distinguished by their wire transport. */
    PbjMethodRoute(
            @NonNull final ServiceInterface service,
            @NonNull final PbjGrpcServiceConfig serviceConfig,
            @NonNull final ServiceInterface.Method method,
            @NonNull final String transport) {
        this.service = requireNonNull(service);
        this.serviceConfig = requireNonNull(serviceConfig);
        this.method = requireNonNull(method);
        requireNonNull(transport);

        final String serviceName = service.fullName();
        final String methodName = method.name();
        this.fullPath = SEP + serviceName + SEP + methodName;
        this.pathMatcher = PathMatchers.exact(fullPath);

        final MeterRegistry metricRegistry = Metrics.globalRegistry();
        this.requestCounter = metricRegistry.getOrCreate(Counter.builder("pbj.grpc.requests")
                .scope(SCOPE)
                .addTag(Tag.create(SERVICE_TAG, serviceName))
                .addTag(Tag.create(METHOD_TAG, methodName))
                .addTag(Tag.create(TRANSPORT_TAG, transport))
                .description("The number of gRPC requests"));
        this.failedGrpcRequestCounter = metricRegistry.getOrCreate(Counter.builder("pbj.grpc.failed.requests")
                .scope(SCOPE)
                .addTag(Tag.create(SERVICE_TAG, serviceName))
                .addTag(Tag.create(METHOD_TAG, methodName))
                .addTag(Tag.create(TRANSPORT_TAG, transport))
                .addTag(Tag.create(FAILURE_TAG, "grpc-exception"))
                .description("The number of failed gRPC requests"));
        this.failedHttpRequestCounter = metricRegistry.getOrCreate(Counter.builder("pbj.grpc.failed.requests")
                .scope(SCOPE)
                .addTag(Tag.create(SERVICE_TAG, serviceName))
                .addTag(Tag.create(METHOD_TAG, methodName))
                .addTag(Tag.create(TRANSPORT_TAG, transport))
                .addTag(Tag.create(FAILURE_TAG, "http-exception"))
                .description("The number of failed HTTP requests"));
        this.failedUnknownRequestCounter = metricRegistry.getOrCreate(Counter.builder("pbj.grpc.failed.requests")
                .scope(SCOPE)
                .addTag(Tag.create(SERVICE_TAG, serviceName))
                .addTag(Tag.create(METHOD_TAG, methodName))
                .addTag(Tag.create(TRANSPORT_TAG, transport))
                .addTag(Tag.create(FAILURE_TAG, "unknown-exception"))
                .description("The number of failed unknown requests"));
        this.failedResponseCounter = metricRegistry.getOrCreate(Counter.builder("pbj.grpc.failed.responses")
                .scope(SCOPE)
                .addTag(Tag.create(SERVICE_TAG, serviceName))
                .addTag(Tag.create(METHOD_TAG, methodName))
                .addTag(Tag.create(TRANSPORT_TAG, transport))
                .addTag(Tag.create(FAILURE_TAG, "response"))
                .description("The number of failed responses"));
        this.deadlineExceededCounter = metricRegistry.getOrCreate(Counter.builder("pbj.grpc.deadline.exceeded")
                .scope(SCOPE)
                .addTag(Tag.create(SERVICE_TAG, serviceName))
                .addTag(Tag.create(METHOD_TAG, methodName))
                .addTag(Tag.create(TRANSPORT_TAG, transport))
                .description("The number of gRPC requests that exceeded their" + " deadline"));
    }

    @Override
    @NonNull
    PbjMethodRoute toPbjMethodRoute(@NonNull final HttpPrologue grpcPrologue) {
        return this;
    }

    @Override
    @NonNull
    PathMatchers.MatchResult accepts(@NonNull final HttpPrologue prologue) {
        return pathMatcher.match(prologue.uriPath());
    }

    /** The {@link ServiceInterface.Method} that this route represents. */
    @NonNull
    ServiceInterface.Method method() {
        return method;
    }

    /** The {@link ServiceInterface} that this route represents. */
    @NonNull
    ServiceInterface service() {
        return service;
    }

    /**
     * Get the route of this method for the shared server call core ({@code GrpcServerCall}), with options taken from
     * the {@link PbjGrpcServiceConfig} and the server's maximum message size.
     *
     * @param maxMessageSizeBytes the maximum size of a request message
     * @return the route, cached across calls
     */
    @NonNull
    GrpcRouter.Route grpcRoute(final int maxMessageSizeBytes) {
        GrpcRouter.Route route = grpcRoute;
        if (route == null || route.options().maxMessageSizeBytes() != maxMessageSizeBytes) {
            // The default config's accept encodings are a live view of the registered decompressors. Keep them live.
            final Set<String> acceptEncodings =
                    serviceConfig.acceptEncodings() == PbjGrpcServiceConfig.DEFAULT.acceptEncodings()
                            ? GrpcServiceOptions.DEFAULT.acceptEncodings()
                            : serviceConfig.acceptEncodings();
            final GrpcServiceOptions options = new GrpcServiceOptions(
                    serviceConfig.encoding(), acceptEncodings, maxMessageSizeBytes, Map.of(), null);
            // A race creates an equal route twice, which is harmless.
            route = new GrpcRouter.Route(service, method, options, service.fullName(), method.name());
            grpcRoute = route;
        }
        return route;
    }

    /** The full path, such as `/example.HelloService/SayHello`. */
    @NonNull
    String fullPath() {
        return fullPath;
    }

    @NonNull
    public Counter requestCounter() {
        return requestCounter;
    }

    @NonNull
    public Counter failedGrpcRequestCounter() {
        return failedGrpcRequestCounter;
    }

    @NonNull
    public Counter failedHttpRequestCounter() {
        return failedHttpRequestCounter;
    }

    @NonNull
    public Counter failedUnknownRequestCounter() {
        return failedUnknownRequestCounter;
    }

    @NonNull
    public Counter failedResponseCounter() {
        return failedResponseCounter;
    }

    @NonNull
    public Counter deadlineExceededCounter() {
        return deadlineExceededCounter;
    }
}
