// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.hedera.pbj.grpc.common.client.GrpcClientCall;
import com.hedera.pbj.grpc.common.client.GrpcClientCallConfig;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.RandomAccessData;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.DefaultEventLoop;
import io.netty.channel.EventLoop;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Races inside {@link NettyClientStream} that the end-to-end tests cannot force. */
@Timeout(10)
class NettyClientStreamTest {
    private final EventLoop eventLoop = new DefaultEventLoop();

    @AfterEach
    void tearDown() throws InterruptedException {
        eventLoop.shutdownGracefully(0, 1, TimeUnit.SECONDS).await();
    }

    @Test
    void sendRacingAConnectFailureReleasesItsBuffer() throws Exception {
        final AtomicReference<NettyClientStream> stream = new AtomicReference<>();
        final AtomicReference<ByteBuf> allocated = new AtomicReference<>();
        // Fails the connection on the event loop after sendMessage checked the stream was open, but before it
        // queues the message: the window the send races in.
        final PooledByteBufAllocator allocator = new PooledByteBufAllocator(false) {
            @Override
            public ByteBuf buffer(final int initialCapacity) {
                try {
                    eventLoop
                            .submit(() -> stream.get().connected(null, new IOException("connect failed")))
                            .sync();
                } catch (final InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                final ByteBuf buf = super.buffer(initialCapacity);
                allocated.set(buf);
                return buf;
            }
        };
        stream.set(new NettyClientStream(eventLoop, Runnable::run, settings(allocator), s -> {}, s -> {}));
        final ErrorPipeline replies = new ErrorPipeline();
        final GrpcClientCall<String, String> call = new GrpcClientCall<>(
                "test.Service/method",
                StringCodec.INSTANCE,
                StringCodec.INSTANCE,
                replies,
                null,
                new GrpcClientCallConfig(null, "application/grpc", "identity", Set.of(), 1 << 20),
                null,
                (delayNanos, task) -> () -> {},
                stream.get());
        stream.get().bind(call);
        call.start();

        call.sendRequest("hello", false);

        assertThat(replies.error.get(5, TimeUnit.SECONDS))
                .isInstanceOfSatisfying(
                        GrpcException.class, e -> assertThat(e.status()).isEqualTo(GrpcStatus.UNAVAILABLE));
        assertThat(allocated.get()).isNotNull();
        assertThat(allocated.get().refCnt()).isZero();
        assertThat(stream.get().pendingOutboundBytes()).isZero();
    }

    private static ClientSettings settings(final PooledByteBufAllocator allocator) {
        return new ClientSettings(
                "localhost",
                1,
                "localhost:1",
                "localhost",
                null,
                false,
                true,
                Duration.ofSeconds(1),
                1 << 20,
                16_384,
                8192,
                null,
                null,
                null,
                Duration.ofSeconds(1),
                1 << 20,
                allocator);
    }

    /** Records the error that ends the call. */
    private static final class ErrorPipeline implements Pipeline<String> {
        final CompletableFuture<Throwable> error = new CompletableFuture<>();

        @Override
        public void onSubscribe(final Flow.Subscription subscription) {}

        @Override
        public void onError(final Throwable throwable) {
            error.complete(throwable);
        }

        @Override
        public void onComplete() {
            error.complete(null);
        }
    }

    /** UTF-8 strings. */
    private static final class StringCodec extends Codec<String> {
        static final StringCodec INSTANCE = new StringCodec();

        @NonNull
        @Override
        protected String parseImpl(
                @NonNull final ReadableSequentialData input,
                final boolean strictMode,
                final boolean parseUnknownFields,
                final int maxDepth,
                final int maxSize) {
            return input.readBytes((int) input.remaining()).asUtf8String();
        }

        @Override
        protected void writeImpl(@NonNull final String item, @NonNull final WritableSequentialData output) {
            output.writeBytes(item.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        protected long writeImpl(
                @NonNull final String item, @NonNull final RandomAccessData output, final long offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int measureRecord(final String item) {
            return item.getBytes(StandardCharsets.UTF_8).length;
        }

        @Override
        public String getDefaultInstance() {
            return "";
        }
    }
}
