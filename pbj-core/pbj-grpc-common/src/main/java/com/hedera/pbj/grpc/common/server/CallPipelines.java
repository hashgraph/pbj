// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import static java.lang.System.Logger.Level.DEBUG;
import static java.util.Objects.requireNonNull;

import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The application side of one server call, shared by {@link GrpcServerCall} and {@link GrpcWebServerCall}: the
 * application's response subscription, and its request pipeline once {@code open} has returned it. A request error
 * raised before then is held, and delivered when the pipeline is published. Thread-safe.
 */
final class CallPipelines {
    private static final System.Logger LOGGER = System.getLogger(CallPipelines.class.getName());

    /** Marks the subscription slot once the response subscription has been cancelled. */
    private static final Flow.Subscription CANCELLED = new Flow.Subscription() {
        @Override
        public void request(final long n) {}

        @Override
        public void cancel() {}
    };

    /** The kind of call in log messages, such as {@code "gRPC call"}. */
    private final String kind;

    /** The call's route, for log messages. */
    private final GrpcRouter.Route route;

    /** The application's response subscription, or {@link #CANCELLED}. */
    private final AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();

    /** Publishes {@link #requests} and defers request errors until it is published. */
    private final Object lock = new Object();

    /** The application's request pipeline once open has returned. Written under {@link #lock}. */
    @Nullable
    private volatile Pipeline<? super Bytes> requests;

    /** A request error raised before the pipeline was published. Guarded by {@link #lock}. */
    @Nullable
    private Throwable pendingError;

    /**
     * Create the pipelines of a call. The call's description for log messages is built only when one is logged, so
     * creating the pipelines allocates no text.
     *
     * @param kind the kind of call in log messages, such as {@code "gRPC call"}; a constant
     * @param route the call's route
     */
    CallPipelines(@NonNull final String kind, @NonNull final GrpcRouter.Route route) {
        this.kind = requireNonNull(kind);
        this.route = requireNonNull(route);
    }

    /** Describe the call in a log message, such as {@code "gRPC call /pkg.Service/Method"}. */
    @NonNull
    private String description() {
        return kind + " /" + route.serviceName() + "/" + route.methodName();
    }

    /**
     * Accept the application's response subscription and request every message, or cancel it if the call's
     * subscription was already cancelled or set.
     *
     * @param responseSubscription the subscription
     */
    void subscribe(@NonNull final Flow.Subscription responseSubscription) {
        requireNonNull(responseSubscription);
        if (!subscription.compareAndSet(null, responseSubscription)) {
            // Already cancelled, or a second subscription.
            responseSubscription.cancel();
            return;
        }
        responseSubscription.request(Long.MAX_VALUE);
    }

    /** Cancel the application's response subscription, once. Thread-safe. */
    void cancelSubscription() {
        final Flow.Subscription previous = subscription.getAndSet(CANCELLED);
        if (previous != null && previous != CANCELLED) {
            try {
                previous.cancel();
            } catch (final RuntimeException e) {
                if (LOGGER.isLoggable(DEBUG)) {
                    LOGGER.log(DEBUG, "Response subscription failed to cancel for " + description(), e);
                }
            }
        }
    }

    /**
     * Get the application's request pipeline.
     *
     * @return the pipeline, or null until open has returned it
     */
    @Nullable
    Pipeline<? super Bytes> requests() {
        return requests;
    }

    /**
     * Publish the request pipeline open returned, then deliver any request error held until now, on this thread.
     *
     * @param pipeline the request pipeline
     */
    void publish(@NonNull final Pipeline<? super Bytes> pipeline) {
        requireNonNull(pipeline);
        final Throwable pending;
        synchronized (lock) {
            requests = pipeline;
            pending = pendingError;
            pendingError = null;
        }
        if (pending != null) {
            deliverError(pipeline, pending);
        }
    }

    /**
     * Deliver an error to the request pipeline on {@code executor}, or hold it until the pipeline is published. Only
     * the first error held is kept.
     *
     * @param error the error
     * @param executor runs the delivery
     */
    void notifyError(@NonNull final Throwable error, @NonNull final Executor executor) {
        final Pipeline<? super Bytes> app;
        synchronized (lock) {
            app = requests;
            if (app == null) {
                if (pendingError == null) {
                    pendingError = error;
                }
                return;
            }
        }
        executor.execute(() -> deliverError(app, error));
    }

    /** Give the request pipeline an error; an exception it throws is logged, not propagated. */
    private void deliverError(@NonNull final Pipeline<? super Bytes> app, @NonNull final Throwable error) {
        try {
            app.onError(error);
        } catch (final RuntimeException e) {
            if (LOGGER.isLoggable(DEBUG)) {
                LOGGER.log(DEBUG, "Service failed to handle an error for " + description(), e);
            }
        }
    }
}
