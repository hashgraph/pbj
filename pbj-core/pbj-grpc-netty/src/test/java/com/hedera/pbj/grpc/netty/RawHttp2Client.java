// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.http2.DefaultHttp2FrameReader;
import io.netty.handler.codec.http2.DefaultHttp2FrameWriter;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2CodecUtil;
import io.netty.handler.codec.http2.Http2FrameAdapter;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2Settings;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * A minimal HTTP/2 client for tests that writes raw frames, with no client-side stream limits or validation, and
 * records what the server sends back per stream.
 */
final class RawHttp2Client implements AutoCloseable {
    /** What the server sent on one stream. */
    static final class StreamResult {
        final List<Http2Headers> headers = new CopyOnWriteArrayList<>();
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        /** If set, receives response data instead of {@link #data}. Called on the client's event loop. */
        volatile Consumer<ByteBuf> dataConsumer;

        final CompletableFuture<Long> rst = new CompletableFuture<>();
        /** Completes when the server ends the stream, by END_STREAM or RST_STREAM. */
        final CompletableFuture<Void> done = new CompletableFuture<>();

        synchronized byte[] dataBytes() {
            return data.toByteArray();
        }

        Http2Headers last() {
            return headers.getLast();
        }
    }

    private final EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    private final DefaultHttp2FrameWriter writer = new DefaultHttp2FrameWriter();
    private final Map<Integer, StreamResult> streams = new ConcurrentHashMap<>();
    private final CompletableFuture<Long> goAway = new CompletableFuture<>();
    private final CompletableFuture<Void> settingsReceived = new CompletableFuture<>();
    private final Channel channel;
    private volatile ChannelHandlerContext ctx;

    /** Whether received data is credited back to the server at once; otherwise call {@link #windowUpdate}. */
    private volatile boolean autoWindowUpdate = true;

    RawHttp2Client(final int port) throws InterruptedException {
        channel = new Bootstrap()
                .group(group)
                .channel(NioSocketChannel.class)
                .handler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(final Channel ch) {
                        ch.pipeline().addLast(new FrameHandler());
                    }
                })
                .connect(InetAddress.getLoopbackAddress(), port)
                .sync()
                .channel();
        settingsReceived.orTimeout(5, TimeUnit.SECONDS).join();
    }

    /** Standard gRPC request headers for a POST to {@code path}. */
    static Http2Headers grpcHeaders(final String path, final String contentType) {
        final Http2Headers headers = new DefaultHttp2Headers()
                .method("POST")
                .scheme("http")
                .path(path)
                .authority("localhost");
        if (contentType != null) {
            headers.add("content-type", contentType);
        }
        headers.add("te", "trailers");
        return headers;
    }

    /** A gRPC length-prefixed, uncompressed message. */
    static byte[] grpcFrame(final byte[] message) {
        final byte[] framed = new byte[message.length + 5];
        framed[1] = (byte) (message.length >>> 24);
        framed[2] = (byte) (message.length >>> 16);
        framed[3] = (byte) (message.length >>> 8);
        framed[4] = (byte) message.length;
        System.arraycopy(message, 0, framed, 5, message.length);
        return framed;
    }

    StreamResult stream(final int streamId) {
        return streams.computeIfAbsent(streamId, id -> new StreamResult());
    }

    CompletableFuture<Long> goAway() {
        return goAway;
    }

    Channel channel() {
        return channel;
    }

    StreamResult headers(final int streamId, final Http2Headers headers, final boolean endStream) {
        final StreamResult result = stream(streamId);
        run(() -> writer.writeHeaders(ctx, streamId, headers, 0, endStream, ctx.newPromise()));
        return result;
    }

    void data(final int streamId, final byte[] bytes, final boolean endStream) {
        run(() -> writer.writeData(ctx, streamId, Unpooled.wrappedBuffer(bytes), 0, endStream, ctx.newPromise()));
    }

    /**
     * Stop or resume crediting received data back to the server. Resuming does not credit data received meanwhile.
     */
    void autoWindowUpdate(final boolean auto) {
        autoWindowUpdate = auto;
    }

    /** Grant the server more window on a stream and on the connection. */
    void windowUpdate(final int streamId, final int bytes) {
        run(() -> {
            writer.writeWindowUpdate(ctx, 0, bytes, ctx.newPromise());
            writer.writeWindowUpdate(ctx, streamId, bytes, ctx.newPromise());
        });
    }

    void rst(final int streamId, final long errorCode) {
        run(() -> writer.writeRstStream(ctx, streamId, errorCode, ctx.newPromise()));
    }

    private void run(final Runnable write) {
        channel.eventLoop()
                .submit(() -> {
                    write.run();
                    ctx.flush();
                })
                .syncUninterruptibly();
    }

    @Override
    public void close() {
        channel.close().syncUninterruptibly();
        writer.close();
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }

    private final class FrameHandler extends ByteToMessageDecoder {
        private final DefaultHttp2FrameReader reader = new DefaultHttp2FrameReader();
        private final Listener listener = new Listener();

        @Override
        public void handlerAdded(final ChannelHandlerContext context) {
            ctx = context;
        }

        @Override
        public void channelActive(final ChannelHandlerContext context) throws Exception {
            context.write(Http2CodecUtil.connectionPrefaceBuf());
            writer.writeSettings(context, new Http2Settings(), context.newPromise());
            context.flush();
            super.channelActive(context);
        }

        @Override
        protected void decode(final ChannelHandlerContext context, final ByteBuf in, final List<Object> out)
                throws Exception {
            reader.readFrame(context, in, listener);
        }

        @Override
        protected void handlerRemoved0(final ChannelHandlerContext context) {
            reader.close();
        }
    }

    private final class Listener extends Http2FrameAdapter {
        @Override
        public void onSettingsRead(final ChannelHandlerContext context, final Http2Settings settings) {
            writer.writeSettingsAck(context, context.newPromise());
            context.flush();
            settingsReceived.complete(null);
        }

        @Override
        public void onPingRead(final ChannelHandlerContext context, final long data) {
            writer.writePing(context, true, data, context.newPromise());
            context.flush();
        }

        @Override
        public void onHeadersRead(
                final ChannelHandlerContext context,
                final int streamId,
                final Http2Headers headers,
                final int padding,
                final boolean endOfStream) {
            final StreamResult result = stream(streamId);
            result.headers.add(headers);
            if (endOfStream) {
                result.done.complete(null);
            }
        }

        @Override
        public void onHeadersRead(
                final ChannelHandlerContext context,
                final int streamId,
                final Http2Headers headers,
                final int streamDependency,
                final short weight,
                final boolean exclusive,
                final int padding,
                final boolean endOfStream) {
            onHeadersRead(context, streamId, headers, padding, endOfStream);
        }

        @Override
        public int onDataRead(
                final ChannelHandlerContext context,
                final int streamId,
                final ByteBuf data,
                final int padding,
                final boolean endOfStream) {
            final StreamResult result = stream(streamId);
            final int length = data.readableBytes();
            final Consumer<ByteBuf> consumer = result.dataConsumer;
            if (consumer != null) {
                consumer.accept(data);
            } else {
                synchronized (result) {
                    final byte[] bytes = new byte[length];
                    data.readBytes(bytes);
                    result.data.writeBytes(bytes);
                }
            }
            if (autoWindowUpdate && length + padding > 0) {
                // Keep both windows open; this client never applies backpressure.
                writer.writeWindowUpdate(context, 0, length + padding, context.newPromise());
                if (!endOfStream) {
                    writer.writeWindowUpdate(context, streamId, length + padding, context.newPromise());
                }
                context.flush();
            }
            if (endOfStream) {
                result.done.complete(null);
            }
            return length + padding;
        }

        @Override
        public void onRstStreamRead(final ChannelHandlerContext context, final int streamId, final long errorCode) {
            final StreamResult result = stream(streamId);
            result.rst.complete(errorCode);
            result.done.complete(null);
        }

        @Override
        public void onGoAwayRead(
                final ChannelHandlerContext context,
                final int lastStreamId,
                final long errorCode,
                final ByteBuf debug) {
            goAway.complete(errorCode);
        }
    }
}
