// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * A {@link ServerStreamTransport} that records every call. Callbacks run directly on the calling thread unless an
 * executor is given.
 */
final class FakeServerStreamTransport implements ServerStreamTransport {
    /** The arguments of a {@link #sendTrailers} call. */
    record Trailers(GrpcStatus status, String message, boolean trailersOnly, int httpStatus) {}

    /** Every call, in order, as a short description. */
    final List<String> events = new CopyOnWriteArrayList<>();

    final List<Bytes> messages = new CopyOnWriteArrayList<>();
    final List<Trailers> trailers = new CopyOnWriteArrayList<>();
    final List<Integer> consumed = new CopyOnWriteArrayList<>();
    final List<String> consumedThreads = new CopyOnWriteArrayList<>();
    final List<Boolean> compressedFlags = new CopyOnWriteArrayList<>();

    /** Signalled when a thread enters {@link #awaitWritable()}. */
    final CountDownLatch awaitingWritable = new CountDownLatch(1);

    /** If set, {@link #awaitWritable()} parks until it is released, simulating a slow client. */
    volatile CountDownLatch writableGate;

    private final Executor executor;

    FakeServerStreamTransport() {
        this(GrpcServiceOptions.DIRECT_EXECUTOR);
    }

    FakeServerStreamTransport(final Executor executor) {
        this.executor = executor;
    }

    @Override
    public void sendHeaders(final String contentType, final String encoding, final String acceptEncoding) {
        events.add("headers:" + contentType + "," + encoding + "," + acceptEncoding);
    }

    @Override
    public void awaitWritable() {
        final CountDownLatch gate = writableGate;
        if (gate != null) {
            awaitingWritable.countDown();
            try {
                if (!gate.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("writable gate never released");
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean sendMessage(final Bytes payload, final boolean compressed) {
        messages.add(payload);
        compressedFlags.add(compressed);
        events.add("message:" + payload.length());
        return true;
    }

    @Override
    public void sendTrailers(
            final GrpcStatus status, final String message, final boolean trailersOnly, final int httpStatus) {
        trailers.add(new Trailers(status, message, trailersOnly, httpStatus));
        events.add("trailers:" + status);
    }

    @Override
    public void reset() {
        events.add("reset");
    }

    @Override
    public void closeConnection() {
        events.add("closeConnection");
    }

    @Override
    public void messageConsumed(final int wireBytes) {
        consumed.add(wireBytes);
        consumedThreads.add(Thread.currentThread().getName());
    }

    int totalConsumed() {
        return consumed.stream().mapToInt(Integer::intValue).sum();
    }

    @Override
    public Executor callbackExecutor() {
        return executor;
    }
}
