// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.ServerChannel;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.kqueue.KQueue;
import io.netty.channel.kqueue.KQueueIoHandler;
import io.netty.channel.kqueue.KQueueServerSocketChannel;
import io.netty.channel.kqueue.KQueueSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.channel.uring.IoUring;
import io.netty.channel.uring.IoUringIoHandler;
import io.netty.channel.uring.IoUringServerSocketChannel;
import io.netty.channel.uring.IoUringSocketChannel;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.Future;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The Netty event loop groups and channel types a server uses. Either <b>owned</b>, created here for one server and
 * shut down when it stops, or <b>shared</b>, passed in by the caller (for example to share event loops between
 * several servers and clients) and never shut down by PBJ.
 *
 * <p>The acceptor group accepts connections; the worker group runs the I/O of accepted connections. Owned groups use
 * daemon threads named {@code pbj-netty-acceptor-*} and {@code pbj-netty-worker-*}.
 */
public final class NettyEventLoops {
    /** The native transports in the order {@link NettyTransport#AUTO} tries them. NIO is the fallback. */
    private static final List<NettyTransport> AUTO_ORDER =
            List.of(NettyTransport.IO_URING, NettyTransport.EPOLL, NettyTransport.KQUEUE);

    private final NettyTransport resolvedTransport;
    private final EventLoopGroup acceptorGroup;
    private final EventLoopGroup workerGroup;
    private final Class<? extends ServerChannel> serverChannelClass;
    private final Class<? extends Channel> channelClass;
    private final boolean owned;

    private NettyEventLoops(
            @NonNull final NettyTransport resolvedTransport,
            @NonNull final EventLoopGroup acceptorGroup,
            @NonNull final EventLoopGroup workerGroup,
            @NonNull final Class<? extends ServerChannel> serverChannelClass,
            @NonNull final Class<? extends Channel> channelClass,
            final boolean owned) {
        this.resolvedTransport = resolvedTransport;
        this.acceptorGroup = acceptorGroup;
        this.workerGroup = workerGroup;
        this.serverChannelClass = serverChannelClass;
        this.channelClass = channelClass;
        this.owned = owned;
    }

    /**
     * Create event loop groups owned by the server they are given to; {@link PbjNettyServer#stop} shuts them down.
     * Give owned event loops to one server only.
     *
     * @param transport the transport; {@link NettyTransport#AUTO} picks the first available of io_uring, epoll,
     *     kqueue and NIO
     * @param acceptorThreads the acceptor thread count, or 0 for Netty's default (twice the CPU count)
     * @param workerThreads the worker thread count, or 0 for Netty's default (twice the CPU count)
     * @return the event loops
     * @throws IllegalStateException if the requested native transport is not available
     */
    @NonNull
    public static NettyEventLoops owned(
            @NonNull final NettyTransport transport, final int acceptorThreads, final int workerThreads) {
        requireNonNull(transport, "transport");
        if (acceptorThreads < 0 || workerThreads < 0) {
            throw new IllegalArgumentException("thread counts must not be negative");
        }
        final NettyTransport resolved = transport == NettyTransport.AUTO ? resolveAuto() : transport;
        if (!isAvailable(resolved)) {
            throw new IllegalStateException("Netty transport " + resolved + " is not available");
        }
        final Natives natives = natives(resolved);
        final EventLoopGroup acceptor = new MultiThreadIoEventLoopGroup(
                acceptorThreads, new DefaultThreadFactory("pbj-netty-acceptor", true), natives.ioHandlerFactory());
        final EventLoopGroup worker = new MultiThreadIoEventLoopGroup(
                workerThreads, new DefaultThreadFactory("pbj-netty-worker", true), natives.ioHandlerFactory());
        return new NettyEventLoops(
                resolved, acceptor, worker, natives.serverChannelClass(), natives.channelClass(), true);
    }

    /**
     * Use event loop groups owned by the caller. PBJ never shuts them down. The channel classes must match the
     * groups' transport.
     *
     * @param acceptorGroup the group that accepts connections
     * @param workerGroup the group that runs connection I/O
     * @param serverChannelClass the listening channel class, such as {@code NioServerSocketChannel.class}
     * @param channelClass the connection channel class for clients, such as {@code NioSocketChannel.class}
     * @return the event loops
     */
    @NonNull
    public static NettyEventLoops shared(
            @NonNull final EventLoopGroup acceptorGroup,
            @NonNull final EventLoopGroup workerGroup,
            @NonNull final Class<? extends ServerChannel> serverChannelClass,
            @NonNull final Class<? extends Channel> channelClass) {
        requireNonNull(acceptorGroup, "acceptorGroup");
        requireNonNull(workerGroup, "workerGroup");
        requireNonNull(serverChannelClass, "serverChannelClass");
        requireNonNull(channelClass, "channelClass");
        return new NettyEventLoops(
                transportOf(serverChannelClass), acceptorGroup, workerGroup, serverChannelClass, channelClass, false);
    }

    /**
     * Check whether a transport can be used: its Netty classes module and native library are present and load.
     *
     * @param transport the transport
     * @return true if available; always true for {@link NettyTransport#NIO} and {@link NettyTransport#AUTO}
     */
    public static boolean isAvailable(@NonNull final NettyTransport transport) {
        requireNonNull(transport, "transport");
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

    /**
     * Get the transport in use. For owned loops created with {@link NettyTransport#AUTO} this is the transport that
     * was picked. For shared loops it is inferred from the server channel class, or {@link NettyTransport#AUTO} if the
     * class is not one of Netty's.
     *
     * @return the transport
     */
    @NonNull
    public NettyTransport resolvedTransport() {
        return resolvedTransport;
    }

    /**
     * Get the group that accepts connections.
     *
     * @return the acceptor group
     */
    @NonNull
    public EventLoopGroup acceptorGroup() {
        return acceptorGroup;
    }

    /**
     * Get the group that runs connection I/O.
     *
     * @return the worker group
     */
    @NonNull
    public EventLoopGroup workerGroup() {
        return workerGroup;
    }

    /**
     * Get the listening channel class.
     *
     * @return the server channel class
     */
    @NonNull
    public Class<? extends ServerChannel> serverChannelClass() {
        return serverChannelClass;
    }

    /**
     * Get the connection channel class, for clients sharing these loops.
     *
     * @return the channel class
     */
    @NonNull
    public Class<? extends Channel> channelClass() {
        return channelClass;
    }

    /**
     * Check whether these loops are owned and shut down by the server.
     *
     * @return true if owned, false if shared
     */
    public boolean isOwned() {
        return owned;
    }

    /**
     * Shut down the groups if they are owned, waiting up to {@code timeout} for them to terminate. Does nothing for
     * shared groups. Must not be called from one of these event loops.
     *
     * @param timeout the longest time to wait
     */
    public void shutdownIfOwned(@NonNull final Duration timeout) {
        requireNonNull(timeout, "timeout");
        if (!owned) {
            return;
        }
        final long millis = Math.max(0, timeout.toMillis());
        final Future<?> acceptorDone = acceptorGroup.shutdownGracefully(0, millis, TimeUnit.MILLISECONDS);
        final Future<?> workerDone = workerGroup.shutdownGracefully(0, millis, TimeUnit.MILLISECONDS);
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        acceptorDone.awaitUninterruptibly(millis);
        workerDone.awaitUninterruptibly(Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
    }

    /** Pick the first available native transport, or NIO. */
    private static NettyTransport resolveAuto() {
        for (final NettyTransport transport : AUTO_ORDER) {
            if (isAvailable(transport)) {
                return transport;
            }
        }
        return NettyTransport.NIO;
    }

    /** Infer the transport from a server channel class by its package, without loading native classes. */
    private static NettyTransport transportOf(final Class<? extends ServerChannel> serverChannelClass) {
        return switch (serverChannelClass.getPackageName()) {
            case "io.netty.channel.socket.nio" -> NettyTransport.NIO;
            case "io.netty.channel.epoll" -> NettyTransport.EPOLL;
            case "io.netty.channel.uring" -> NettyTransport.IO_URING;
            case "io.netty.channel.kqueue" -> NettyTransport.KQUEUE;
            default -> NettyTransport.AUTO;
        };
    }

    /** Get the I/O handler and channel classes of an available, resolved transport. */
    private static Natives natives(final NettyTransport transport) {
        return switch (transport) {
            case EPOLL -> EpollSupport.natives();
            case IO_URING -> IoUringSupport.natives();
            case KQUEUE -> KQueueSupport.natives();
            case NIO, AUTO ->
                new Natives(NioIoHandler.newFactory(), NioServerSocketChannel.class, NioSocketChannel.class);
        };
    }

    /** The parts of a transport needed to create event loops and channels. */
    private record Natives(
            IoHandlerFactory ioHandlerFactory,
            Class<? extends ServerChannel> serverChannelClass,
            Class<? extends Channel> channelClass) {}

    // Each native transport is only touched through its own holder class, so a missing optional module only fails
    // when that transport is asked for, with a LinkageError that isAvailable() turns into false.

    /** Linux epoll, from the optional {@code io.netty.transport.classes.epoll} module. */
    private static final class EpollSupport {
        static boolean isAvailable() {
            return Epoll.isAvailable();
        }

        static Natives natives() {
            return new Natives(EpollIoHandler.newFactory(), EpollServerSocketChannel.class, EpollSocketChannel.class);
        }
    }

    /** Linux io_uring, from the optional {@code io.netty.transport.classes.io_uring} module. */
    private static final class IoUringSupport {
        static boolean isAvailable() {
            return IoUring.isAvailable();
        }

        static Natives natives() {
            return new Natives(
                    IoUringIoHandler.newFactory(), IoUringServerSocketChannel.class, IoUringSocketChannel.class);
        }
    }

    /** BSD and macOS kqueue, from the optional {@code io.netty.transport.classes.kqueue} module. */
    private static final class KQueueSupport {
        static boolean isAvailable() {
            return KQueue.isAvailable();
        }

        static Natives natives() {
            return new Natives(
                    KQueueIoHandler.newFactory(), KQueueServerSocketChannel.class, KQueueSocketChannel.class);
        }
    }
}
