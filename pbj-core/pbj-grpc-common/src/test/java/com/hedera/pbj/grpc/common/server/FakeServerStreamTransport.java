// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;

/** A {@link ServerStreamTransport} that records every call. Callbacks run directly on the calling thread. */
final class FakeServerStreamTransport implements ServerStreamTransport {
    /** The arguments of a {@link #sendTrailers} call. */
    record Trailers(GrpcStatus status, String message, boolean trailersOnly, int httpStatus) {}

    /** Every call, in order, as a short description. */
    final List<String> events = new CopyOnWriteArrayList<>();

    final List<Bytes> messages = new CopyOnWriteArrayList<>();
    final List<Trailers> trailers = new CopyOnWriteArrayList<>();
    final List<Integer> consumed = new CopyOnWriteArrayList<>();

    @Override
    public void sendHeaders(final String contentType, final String encoding, final String acceptEncoding) {
        events.add("headers:" + contentType + "," + encoding + "," + acceptEncoding);
    }

    @Override
    public void sendMessage(final Bytes framedMessage) {
        messages.add(framedMessage);
        events.add("message:" + framedMessage.length());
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
    }

    @Override
    public Executor callbackExecutor() {
        return GrpcServiceOptions.DIRECT_EXECUTOR;
    }
}
