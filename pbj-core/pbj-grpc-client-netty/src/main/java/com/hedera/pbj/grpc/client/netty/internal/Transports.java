// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.client.netty.ClientTransport;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.kqueue.KQueue;
import io.netty.channel.kqueue.KQueueIoHandler;
import io.netty.channel.kqueue.KQueueSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.channel.uring.IoUring;
import io.netty.channel.uring.IoUringIoHandler;
import io.netty.channel.uring.IoUringSocketChannel;
import io.netty.util.concurrent.DefaultThreadFactory;
import java.util.List;

/**
 * Creates a client's own event loop for a {@link ClientTransport}. Native transports are only touched through their
 * own holder classes, so a missing optional Netty module only fails when that transport is asked for.
 */
public final class Transports {
    /** The native transports in the order {@link ClientTransport#AUTO} tries them. NIO is the fallback. */
    private static final List<ClientTransport> AUTO_ORDER =
            List.of(ClientTransport.IO_URING, ClientTransport.EPOLL, ClientTransport.KQUEUE);

    /**
     * An event loop group and the matching channel class.
     *
     * @param group the event loop group
     * @param channelClass the socket channel class
     */
    public record EventLoops(
            @NonNull EventLoopGroup group, @NonNull Class<? extends Channel> channelClass) {}

    private Transports() {}

    /**
     * Create a one-thread event loop group of daemon threads named {@code pbj-netty-client-*}.
     *
     * @param transport the transport; {@link ClientTransport#AUTO} picks the first available
     * @return the new group and its channel class
     * @throws IllegalStateException if the transport is not available
     */
    @NonNull
    public static EventLoops create(@NonNull final ClientTransport transport) {
        requireNonNull(transport, "transport");
        final ClientTransport resolved = transport == ClientTransport.AUTO ? resolveAuto() : transport;
        if (!isAvailable(resolved)) {
            throw new IllegalStateException("Netty transport " + resolved + " is not available");
        }
        final DefaultThreadFactory threads = new DefaultThreadFactory("pbj-netty-client", true);
        return switch (resolved) {
            case EPOLL -> EpollSupport.create(threads);
            case IO_URING -> IoUringSupport.create(threads);
            case KQUEUE -> KQueueSupport.create(threads);
            case NIO, AUTO ->
                new EventLoops(
                        new MultiThreadIoEventLoopGroup(1, threads, NioIoHandler.newFactory()), NioSocketChannel.class);
        };
    }

    /**
     * Check whether a transport can be used: its Netty classes module and native library are present and load.
     *
     * @param transport the transport
     * @return true if available; always true for {@link ClientTransport#NIO} and {@link ClientTransport#AUTO}
     */
    public static boolean isAvailable(@NonNull final ClientTransport transport) {
        try {
            return switch (transport) {
                case AUTO, NIO -> true;
                case EPOLL -> EpollSupport.isAvailable();
                case IO_URING -> IoUringSupport.isAvailable();
                case KQUEUE -> KQueueSupport.isAvailable();
            };
        } catch (final LinkageError e) {
            // The transport's classes are not on the class or module path, or are not readable.
            return false;
        }
    }

    private static ClientTransport resolveAuto() {
        for (final ClientTransport transport : AUTO_ORDER) {
            if (isAvailable(transport)) {
                return transport;
            }
        }
        return ClientTransport.NIO;
    }

    /** Linux epoll, from the optional {@code io.netty.transport.classes.epoll} module. */
    private static final class EpollSupport {
        static boolean isAvailable() {
            return Epoll.isAvailable();
        }

        static EventLoops create(final DefaultThreadFactory threads) {
            return new EventLoops(
                    new MultiThreadIoEventLoopGroup(1, threads, EpollIoHandler.newFactory()), EpollSocketChannel.class);
        }
    }

    /** Linux io_uring, from the optional {@code io.netty.transport.classes.io_uring} module. */
    private static final class IoUringSupport {
        static boolean isAvailable() {
            return IoUring.isAvailable();
        }

        static EventLoops create(final DefaultThreadFactory threads) {
            return new EventLoops(
                    new MultiThreadIoEventLoopGroup(1, threads, IoUringIoHandler.newFactory()),
                    IoUringSocketChannel.class);
        }
    }

    /** BSD and macOS kqueue, from the optional {@code io.netty.transport.classes.kqueue} module. */
    private static final class KQueueSupport {
        static boolean isAvailable() {
            return KQueue.isAvailable();
        }

        static EventLoops create(final DefaultThreadFactory threads) {
            return new EventLoops(
                    new MultiThreadIoEventLoopGroup(1, threads, KQueueIoHandler.newFactory()),
                    KQueueSocketChannel.class);
        }
    }
}
