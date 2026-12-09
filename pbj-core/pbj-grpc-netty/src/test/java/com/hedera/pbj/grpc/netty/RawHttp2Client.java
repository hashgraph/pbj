// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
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
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2FrameAdapter;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2Settings;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
    private final List<GoAway> goAways = new CopyOnWriteArrayList<>();
    private final AtomicInteger pingsReceived = new AtomicInteger();
    private final Map<Long, CompletableFuture<Void>> pingAcks = new ConcurrentHashMap<>();
    private final CompletableFuture<Void> settingsReceived = new CompletableFuture<>();
    private final Channel channel;
    private volatile ChannelHandlerContext ctx;

    /** The HTTP/1.1 request that asks to upgrade to h2c, or null to start with the HTTP/2 preface. */
    private final byte[] upgradeRequest;

    /** The head of the server's HTTP/1.1 response to {@link #upgradeRequest}, up to the blank line. */
    private final CompletableFuture<String> upgradeResponse = new CompletableFuture<>();

    /** Whether received data is credited back to the server at once; otherwise call {@link #windowUpdate}. */
    private volatile boolean autoWindowUpdate = true;

    /** Whether the server's PINGs are acked. */
    private volatile boolean ackPings = true;

    /** A GOAWAY from the server. */
    record GoAway(int lastStreamId, long errorCode, String debugData) {}

    RawHttp2Client(final int port) throws InterruptedException {
        this(port, null);
    }

    /**
     * Connect, optionally upgrading from HTTP/1.1. With an upgrade request, it is sent first; once the server
     * answers {@code 101 Switching Protocols} the client sends the HTTP/2 preface. The server's response to the
     * upgrade request itself arrives on stream 1.
     *
     * @param port the server's port
     * @param upgradeRequest the full HTTP/1.1 upgrade request, or null to start with the HTTP/2 preface
     */
    RawHttp2Client(final int port, final byte[] upgradeRequest) throws InterruptedException {
        this.upgradeRequest = upgradeRequest;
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

    /**
     * An HTTP/1.1 request asking to upgrade to h2c, with client settings that disable push.
     *
     * @param method the request method
     * @param path the request path
     * @param extraHeaders more header lines, each ending in CRLF
     * @param body the request body, possibly empty
     * @return the request bytes
     */
    static byte[] h2cUpgradeRequest(
            final String method, final String path, final String extraHeaders, final byte[] body) {
        final String head = method + " " + path + " HTTP/1.1\r\n"
                + "Host: localhost\r\n"
                + "Connection: Upgrade, HTTP2-Settings\r\n"
                + "Upgrade: h2c\r\n"
                // Base64url of one setting: ENABLE_PUSH (0x2) = 0.
                + "HTTP2-Settings: AAIAAAAA\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + extraHeaders
                + "\r\n";
        final byte[] headBytes = head.getBytes(StandardCharsets.US_ASCII);
        final byte[] request = new byte[headBytes.length + body.length];
        System.arraycopy(headBytes, 0, request, 0, headBytes.length);
        System.arraycopy(body, 0, request, headBytes.length, body.length);
        return request;
    }

    /** The head of the server's HTTP/1.1 response to the upgrade request. */
    CompletableFuture<String> upgradeResponse() {
        return upgradeResponse;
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

    /** Every GOAWAY received, in order. */
    List<GoAway> goAways() {
        return goAways;
    }

    /** How many PINGs (not acks) the server has sent. */
    int pingsReceived() {
        return pingsReceived.get();
    }

    /** Stop or resume acking the server's PINGs. */
    void ackPings(final boolean ack) {
        ackPings = ack;
    }

    /**
     * Send a PING. Frames are handled in order, so once it is acked the server has handled everything sent before.
     *
     * @return completes when the server acks it
     */
    CompletableFuture<Void> ping(final long data) {
        final CompletableFuture<Void> ack = pingAcks.computeIfAbsent(data, _ -> new CompletableFuture<>());
        run(() -> writer.writePing(ctx, false, data, ctx.newPromise()));
        return ack;
    }

    /** Send HEADERS then RST_STREAM for {@code count} new streams from {@code firstStreamId}, in one flush. */
    void headersAndResets(final int firstStreamId, final int count, final Http2Headers headers) {
        run(() -> {
            for (int i = 0; i < count; i++) {
                final int streamId = firstStreamId + 2 * i;
                writer.writeHeaders(ctx, streamId, headers, 0, false, ctx.newPromise());
                writer.writeRstStream(ctx, streamId, Http2Error.CANCEL.code(), ctx.newPromise());
            }
        });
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

    private static final byte[] HEAD_END = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    private final class FrameHandler extends ByteToMessageDecoder {
        private final DefaultHttp2FrameReader reader = new DefaultHttp2FrameReader();
        private final Listener listener = new Listener();
        private boolean awaitingUpgrade;

        @Override
        public void handlerAdded(final ChannelHandlerContext context) {
            ctx = context;
        }

        @Override
        public void channelActive(final ChannelHandlerContext context) throws Exception {
            if (upgradeRequest != null) {
                awaitingUpgrade = true;
                context.writeAndFlush(Unpooled.wrappedBuffer(upgradeRequest));
            } else {
                sendPreface(context);
            }
            super.channelActive(context);
        }

        private void sendPreface(final ChannelHandlerContext context) {
            context.write(Http2CodecUtil.connectionPrefaceBuf());
            writer.writeSettings(context, new Http2Settings(), context.newPromise());
            context.flush();
        }

        @Override
        protected void decode(final ChannelHandlerContext context, final ByteBuf in, final List<Object> out)
                throws Exception {
            if (awaitingUpgrade) {
                final int end = ByteBufUtil.indexOf(Unpooled.wrappedBuffer(HEAD_END), in);
                if (end < 0) {
                    return;
                }
                final String head = in.readCharSequence(
                                end - in.readerIndex() + HEAD_END.length, StandardCharsets.US_ASCII)
                        .toString();
                awaitingUpgrade = false;
                upgradeResponse.complete(head);
                if (!head.startsWith("HTTP/1.1 101")) {
                    in.skipBytes(in.readableBytes());
                    context.close();
                    return;
                }
                sendPreface(context);
            }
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
            pingsReceived.incrementAndGet();
            if (ackPings) {
                writer.writePing(context, true, data, context.newPromise());
                context.flush();
            }
        }

        @Override
        public void onPingAckRead(final ChannelHandlerContext context, final long data) {
            final CompletableFuture<Void> ack = pingAcks.get(data);
            if (ack != null) {
                ack.complete(null);
            }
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
            goAways.add(new GoAway(lastStreamId, errorCode, debug.toString(StandardCharsets.UTF_8)));
            goAway.complete(errorCode);
        }
    }
}
