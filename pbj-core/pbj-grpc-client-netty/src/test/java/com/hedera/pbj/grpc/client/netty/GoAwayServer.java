// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty;

import greeter.HelloReply;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2GoAwayFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2Frame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2FrameStream;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2StreamFrame;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A bare HTTP/2 server for tests that answers every call with one {@code HelloReply}, sends {@code GOAWAY(NO_ERROR)}
 * after answering the first call on each connection, and never closes a connection itself.
 */
final class GoAwayServer implements AutoCloseable {
    private final EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    private final Channel serverChannel;

    /** Connections accepted so far. */
    final AtomicInteger accepted = new AtomicInteger();

    /** Completes when the first connection is closed, by the client. */
    final CompletableFuture<Void> firstConnectionClosed = new CompletableFuture<>();

    GoAwayServer() throws InterruptedException {
        serverChannel = new ServerBootstrap()
                .group(group)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(final Channel channel) {
                        if (accepted.incrementAndGet() == 1) {
                            channel.closeFuture().addListener(_ -> firstConnectionClosed.complete(null));
                        }
                        channel.pipeline()
                                .addLast(Http2FrameCodecBuilder.forServer().build(), new Responder());
                    }
                })
                .bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
                .sync()
                .channel();
    }

    int port() {
        return ((InetSocketAddress) serverChannel.localAddress()).getPort();
    }

    @Override
    public void close() throws InterruptedException {
        serverChannel.close().sync();
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }

    /** Answers each request once its last frame arrives. */
    private static final class Responder extends SimpleChannelInboundHandler<Http2Frame> {
        private boolean goAwaySent;

        @Override
        protected void channelRead0(final ChannelHandlerContext ctx, final Http2Frame frame) {
            final boolean endOfStream = frame instanceof final Http2HeadersFrame headers && headers.isEndStream()
                    || frame instanceof final Http2DataFrame data && data.isEndStream();
            if (!endOfStream) {
                return;
            }
            final Http2FrameStream stream = ((Http2StreamFrame) frame).stream();
            ctx.write(new DefaultHttp2HeadersFrame(
                            new DefaultHttp2Headers().status("200").add("content-type", "application/grpc"))
                    .stream(stream));
            final byte[] reply =
                    HelloReply.newBuilder().setMessage("Hello").build().toByteArray();
            final ByteBuf data = ctx.alloc().buffer(5 + reply.length);
            data.writeByte(0).writeInt(reply.length).writeBytes(reply);
            ctx.write(new DefaultHttp2DataFrame(data).stream(stream));
            ctx.write(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers().add("grpc-status", "0"), true)
                    .stream(stream));
            if (!goAwaySent) {
                goAwaySent = true;
                ctx.write(new DefaultHttp2GoAwayFrame(Http2Error.NO_ERROR));
            }
            ctx.flush();
        }
    }
}
