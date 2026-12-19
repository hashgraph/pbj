// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.runtime.grpc.ServiceInterface;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Maps gRPC request paths, such as {@code "/example.HelloService/SayHello"}, to service methods. Immutable and
 * thread-safe once built.
 *
 * <p>{@link #lookup} accepts any {@link CharSequence}, such as a Netty {@code AsciiString}, and does not allocate. It
 * uses an open-addressing table keyed by the full path, hashed with the {@link String#hashCode()} algorithm over the
 * characters of the sequence.
 */
public final class GrpcRouter {
    /**
     * A service method that requests can be routed to.
     *
     * @param service the service
     * @param method the method
     * @param options the options of the service
     * @param serviceName the full name of the service, such as "example.HelloService"
     * @param methodName the name of the method, such as "SayHello"
     */
    public record Route(
            @NonNull ServiceInterface service,
            @NonNull ServiceInterface.Method method,
            @NonNull GrpcServiceOptions options,
            @NonNull String serviceName,
            @NonNull String methodName) {
        /** Validates the arguments. */
        public Route {
            requireNonNull(service, "service");
            requireNonNull(method, "method");
            requireNonNull(options, "options");
            requireNonNull(serviceName, "serviceName");
            requireNonNull(methodName, "methodName");
        }
    }

    /** Full paths, indexed by hash slot. Null marks an empty slot. */
    private final String[] keys;

    /** Routes, at the same index as their path in {@link #keys}. */
    private final Route[] routes;

    /** {@code keys.length - 1}; the table length is a power of two. */
    private final int mask;

    private GrpcRouter(@NonNull final Map<String, Route> byPath) {
        // Keep the load factor at or below one half so probe sequences stay short.
        final int capacity = Integer.highestOneBit(Math.max(1, byPath.size()) * 2) << 1;
        this.keys = new String[capacity];
        this.routes = new Route[capacity];
        this.mask = capacity - 1;
        for (final Map.Entry<String, Route> entry : byPath.entrySet()) {
            int slot = spread(entry.getKey().hashCode()) & mask;
            while (keys[slot] != null) {
                slot = (slot + 1) & mask;
            }
            keys[slot] = entry.getKey();
            routes[slot] = entry.getValue();
        }
    }

    /**
     * Create a builder.
     *
     * @return a new builder
     */
    @NonNull
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Find the route for a request path.
     *
     * @param path the {@code :path} of the request, such as {@code "/example.HelloService/SayHello"}
     * @return the route, or null if no service method matches the path exactly
     */
    @Nullable
    public Route lookup(@NonNull final CharSequence path) {
        final int hash = path instanceof final String s ? s.hashCode() : stringHash(path);
        int slot = spread(hash) & mask;
        String key;
        while ((key = keys[slot]) != null) {
            if (key.hashCode() == hash && key.contentEquals(path)) {
                return routes[slot];
            }
            slot = (slot + 1) & mask;
        }
        return null;
    }

    /** Compute {@link String#hashCode()} of the characters of a sequence, without converting it to a String. */
    private static int stringHash(@NonNull final CharSequence chars) {
        int hash = 0;
        final int length = chars.length();
        for (int i = 0; i < length; i++) {
            hash = 31 * hash + chars.charAt(i);
        }
        return hash;
    }

    /** Mix the high bits of a hash into the low bits used to pick a slot. */
    private static int spread(final int hash) {
        return hash ^ (hash >>> 16);
    }

    /** Builds a {@link GrpcRouter}. */
    public static final class Builder {
        private final Map<String, Route> byPath = new LinkedHashMap<>();

        private Builder() {}

        /**
         * Add every method of a service, with {@link GrpcServiceOptions#DEFAULT} options.
         *
         * @param service the service
         * @return this builder
         * @throws IllegalArgumentException if a method's path is already registered
         */
        @NonNull
        public Builder service(@NonNull final ServiceInterface service) {
            return service(service, GrpcServiceOptions.DEFAULT);
        }

        /**
         * Add every method of a service.
         *
         * @param service the service
         * @param options the options for the service
         * @return this builder
         * @throws IllegalArgumentException if a method's path is already registered
         */
        @NonNull
        public Builder service(@NonNull final ServiceInterface service, @NonNull final GrpcServiceOptions options) {
            requireNonNull(service, "service");
            requireNonNull(options, "options");
            final String serviceName = service.fullName();
            for (final ServiceInterface.Method method : service.methods()) {
                final String methodName = method.name();
                final String path = "/" + serviceName + "/" + methodName;
                if (byPath.containsKey(path)) {
                    throw new IllegalArgumentException("Duplicate gRPC route: " + path);
                }
                byPath.put(path, new Route(service, method, options, serviceName, methodName));
            }
            return this;
        }

        /**
         * Build the router.
         *
         * @return a new router with the services added so far
         */
        @NonNull
        public GrpcRouter build() {
            return new GrpcRouter(byPath);
        }
    }
}
