// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty;

import com.hedera.pbj.grpc.common.metrics.GrpcMetrics;
import java.util.concurrent.atomic.AtomicLong;

/** Server metrics that total the wire bytes of request and reply messages. */
final class RecordingMetrics implements GrpcMetrics {
    final AtomicLong receivedBytes = new AtomicLong();
    final AtomicLong sentBytes = new AtomicLong();

    @Override
    public void messageReceived(final String transport, final String service, final String method, final int bytes) {
        receivedBytes.addAndGet(bytes);
    }

    @Override
    public void messageSent(final String transport, final String service, final String method, final int bytes) {
        sentBytes.addAndGet(bytes);
    }
}
