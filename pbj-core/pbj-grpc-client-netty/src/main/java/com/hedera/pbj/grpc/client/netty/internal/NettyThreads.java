// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import io.netty.util.internal.ThreadExecutorMap;

/** Tells whether the calling thread is a Netty event loop, which must never block. */
public final class NettyThreads {
    private NettyThreads() {}

    /**
     * Check whether the calling thread runs any Netty event loop: the client's own, a shared one, or one belonging to
     * other code, such as a server calling out from its own event loop.
     *
     * @return true on a Netty event loop thread
     */
    public static boolean isEventLoop() {
        // Every Netty event executor registers itself for its thread while it runs.
        return ThreadExecutorMap.currentExecutor() != null;
    }
}
