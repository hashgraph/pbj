// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import com.hedera.pbj.grpc.common.metrics.GrpcMetrics;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/** Records metrics events as strings, and totals the bytes of received messages. */
final class RecordingMetrics implements GrpcMetrics {
    final List<String> events = new CopyOnWriteArrayList<>();
    final AtomicLong receivedBytes = new AtomicLong();

    @Override
    public void callStarted(final String transport, final String service, final String method) {
        events.add("callStarted:" + transport + ":" + service + "/" + method);
    }

    @Override
    public void callRejected(
            final String transport, final String service, final String method, final RejectReason reason) {
        events.add("callRejected:" + transport + ":" + service + "/" + method + ":" + reason);
    }

    @Override
    public void callCompleted(
            final String transport,
            final String service,
            final String method,
            final GrpcStatus status,
            final long nanos) {
        events.add("callCompleted:" + transport + ":" + service + "/" + method + ":" + status);
    }

    @Override
    public void messageReceived(final String transport, final String service, final String method, final int bytes) {
        receivedBytes.addAndGet(bytes);
        events.add("messageReceived:" + transport + ":" + service + "/" + method);
    }

    @Override
    public void messageSent(final String transport, final String service, final String method, final int bytes) {
        events.add("messageSent:" + transport + ":" + service + "/" + method);
    }

    @Override
    public void connectionOpened(final String transport) {
        events.add("connectionOpened:" + transport);
    }

    @Override
    public void connectionClosed(final String transport) {
        events.add("connectionClosed:" + transport);
    }

    long count(final String event) {
        return events.stream().filter(event::equals).count();
    }
}
