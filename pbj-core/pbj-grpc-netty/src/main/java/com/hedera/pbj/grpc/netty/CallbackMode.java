// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.concurrent.Executor;

/**
 * Where application callbacks, such as {@code Pipeline.onNext}, run. Set per server and overridable per listener; a
 * service's own {@code GrpcServiceOptions.executor()} overrides both.
 */
public sealed interface CallbackMode permits CallbackMode.Direct, CallbackMode.Offload {
    /**
     * Run callbacks on the connection's event loop. Lowest latency, but the application must never block.
     */
    CallbackMode DIRECT = new Direct();

    /**
     * Run callbacks on the server's own platform thread pool. This is the default. The pool grows on demand up to
     * {@code offloadPoolMaxThreads} (4096 by default), retires idle threads, and queues work past that limit.
     * Blocking is allowed.
     */
    CallbackMode OFFLOAD_DEFAULT = new Offload(null);

    /**
     * Run callbacks on the given executor. Calls for each stream run one at a time and in order. Blocking is allowed
     * if the executor allows it.
     *
     * @param executor the executor for application callbacks
     * @return the callback mode
     */
    @NonNull
    static CallbackMode offload(@NonNull final Executor executor) {
        return new Offload(requireNonNull(executor, "executor"));
    }

    /** Callbacks run on the connection's event loop. Use {@link #DIRECT}. */
    record Direct() implements CallbackMode {}

    /**
     * Callbacks run on an executor, serialized per stream.
     *
     * @param executor the executor, or null for the server's own pool
     */
    record Offload(@Nullable Executor executor) implements CallbackMode {}
}
