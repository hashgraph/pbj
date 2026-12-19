// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty;

/**
 * The Netty I/O transport of a client's own event loop.
 *
 * <p>The native transports need their Netty classes module (for example {@code io.netty.transport.classes.epoll})
 * and the matching native library jar at runtime. On the module path the classes module must also be resolved, for
 * example with {@code --add-modules io.netty.transport.classes.epoll}.
 */
public enum ClientTransport {
    /**
     * Pick the best available transport, in the order {@link #IO_URING}, {@link #EPOLL}, {@link #KQUEUE},
     * {@link #NIO}.
     */
    AUTO,
    /** Java NIO. Always available. */
    NIO,
    /** Linux epoll. */
    EPOLL,
    /** Linux io_uring. */
    IO_URING,
    /** BSD and macOS kqueue. */
    KQUEUE
}
