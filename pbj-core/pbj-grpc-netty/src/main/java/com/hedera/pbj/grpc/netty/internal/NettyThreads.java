// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import io.netty.util.internal.ThreadExecutorMap;

/**
 * Tells whether the calling thread is a Netty event loop, which must never block. A copy of the Netty client's helper,
 * which is internal to the client module.
 */
final class NettyThreads {
    private NettyThreads() {}

    /**
     * Check whether the calling thread runs any Netty event loop: the stream's own, another connection's, or one
     * belonging to other code, such as a Netty client sharing the server's event loop group.
     *
     * @return true on a Netty event loop thread
     */
    static boolean isEventLoop() {
        // Every Netty event executor registers itself for its thread while it runs.
        return ThreadExecutorMap.currentExecutor() != null;
    }
}
