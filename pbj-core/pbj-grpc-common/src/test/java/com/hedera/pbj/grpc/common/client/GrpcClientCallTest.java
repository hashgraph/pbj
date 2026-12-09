// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.GrpcFramer;
import com.hedera.pbj.grpc.common.server.DeadlineScheduler;
import com.hedera.pbj.grpc.common.server.GrpcRequestHeaders;
import com.hedera.pbj.grpc.common.server.GrpcTimeout;
import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.WritableSequentialData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import com.hedera.pbj.runtime.io.buffer.RandomAccessData;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GrpcClientCallTest {
    private static final String METHOD = "pkg.Greeter/SayHello";

    private FakeClientStreamTransport transport;
    private FakeScheduler scheduler;
    private RecordingPipeline replies;
    private GrpcClientCallConfig config;

    @BeforeEach
    void setUp() {
        transport = new FakeClientStreamTransport();
        scheduler = new FakeScheduler();
        replies = new RecordingPipeline();
        config = config("identity", 1024);
    }

    private static GrpcClientCallConfig config(final String encoding, final int maxMessageSize) {
        return new GrpcClientCallConfig(
                "localhost:8080", "application/grpc+proto", encoding, Set.of("gzip"), maxMessageSize);
    }

    private GrpcClientCall<String, String> call(final Map<String, String> metadata, final Duration deadline) {
        return new GrpcClientCall<>(
                METHOD,
                StringCodec.INSTANCE,
                StringCodec.INSTANCE,
                replies,
                metadata,
                config,
                deadline,
                scheduler,
                transport);
    }

    private GrpcClientCall<String, String> started() {
        final GrpcClientCall<String, String> call = call(Map.of(), null);
        call.start();
        return call;
    }

    @Test
    void unaryRoundTrip() {
        final GrpcClientCall<String, String> call = call(Map.of("x-correlation-id", "7"), null);
        call.start();

        assertThat(transport.header(":method")).isEqualTo("POST");
        assertThat(transport.header(":path")).isEqualTo("/" + METHOD);
        assertThat(transport.header(":authority")).isEqualTo("localhost:8080");
        assertThat(transport.header("te")).isEqualTo("trailers");
        assertThat(transport.header("content-type")).isEqualTo("application/grpc+proto");
        assertThat(transport.header("grpc-encoding")).isEqualTo("identity");
        assertThat(transport.header("grpc-accept-encoding")).isEqualTo("gzip");
        assertThat(transport.header("grpc-timeout")).isNull();
        assertThat(transport.header("x-correlation-id")).isEqualTo("7");

        call.sendRequest("hello", true);
        assertThat(transport.messages)
                .containsExactly(new FakeClientStreamTransport.Message(text("hello"), false, true));
        assertThat(transport.awaitWritableCalls.get()).isEqualTo(1);

        call.onHeaders(headers());
        call.onData(input(frame("world")), false);
        call.onTrailers(headers("grpc-status", "0"));

        assertThat(replies.events).containsExactly("next:world", "end", "complete");
        assertThat(call.isCompleted()).isTrue();
        assertThat(transport.totalConsumed()).isEqualTo(GrpcDeframer.PREFIX_LENGTH + 5);
        assertThat(transport.received).containsExactly(text("world"));
        assertThat(transport.cancels.get()).isZero();
    }

    @Test
    void metadataWithGrpcPrefixRejected() {
        final GrpcClientCall<String, String> call = call(Map.of("grpc-custom", "x"), null);

        assertThatThrownBy(call::start).isInstanceOf(IllegalArgumentException.class);
        assertThat(transport.events).isEmpty();
    }

    @Test
    void serverErrorStatusMapsToGrpcException() {
        final GrpcClientCall<String, String> call = started();
        call.onHeaders(headers());
        call.onTrailers(headers("grpc-status", "5", "grpc-message", "nope"));

        assertThat(replies.events).containsExactly("end", "error:NOT_FOUND");
        final GrpcException error = (GrpcException) replies.errors.getFirst();
        assertThat(error.status()).isEqualTo(GrpcStatus.NOT_FOUND);
        assertThat(error.getMessage()).isEqualTo("nope");
    }

    @Test
    void trailersOnlyResponseInHeadersIsHandled() {
        final GrpcClientCall<String, String> call = started();
        call.onHeaders(headers("grpc-status", "12"));

        assertThat(replies.events).containsExactly("end", "error:UNIMPLEMENTED");
        assertThat(call.isCompleted()).isTrue();
    }

    @Test
    void missingOrInvalidStatusIsUnknown() {
        started().onTrailers(headers());
        final RecordingPipeline first = replies;
        replies = new RecordingPipeline();
        started().onTrailers(headers("grpc-status", "NaN"));
        final RecordingPipeline second = replies;
        replies = new RecordingPipeline();
        started().onTrailers(headers("grpc-status", "666"));

        assertThat(first.events).containsExactly("end", "error:UNKNOWN");
        assertThat(second.events).containsExactly("end", "error:UNKNOWN");
        assertThat(replies.events).containsExactly("end", "error:UNKNOWN");
    }

    @Test
    void percentEncodedMessageDecoded() {
        final GrpcClientCall<String, String> call = started();
        call.onTrailers(headers("grpc-status", "3", "grpc-message", "caf%C3%A9%20is%20closed%2"));

        assertThat(replies.errors.getFirst().getMessage()).isEqualTo("café is closed%2");
    }

    @Test
    void endStreamCallsClientEndStreamReceivedFirst() {
        final GrpcClientCall<String, String> call = started();
        call.onHeaders(headers());
        call.onData(input(frame("a")), false);
        call.onTrailers(headers("grpc-status", "13"));

        assertThat(replies.events).containsExactly("next:a", "end", "error:INTERNAL");
    }

    @Test
    void cancelGivesCancelledOnce() {
        final GrpcClientCall<String, String> call = started();
        call.cancel();
        call.cancel();
        call.onTrailers(headers("grpc-status", "0"));
        call.onTransportError(GrpcStatus.UNAVAILABLE, new IOException("late"));
        call.sendRequest("ignored", false);
        call.completeRequests();

        assertThat(transport.cancels.get()).isEqualTo(1);
        assertThat(replies.events).containsExactly("error:CANCELLED");
        assertThat(((GrpcException) replies.errors.getFirst()).status()).isEqualTo(GrpcStatus.CANCELLED);
        // Nothing is sent on a reset stream.
        assertThat(transport.events).containsExactly("headers", "cancel");
    }

    @Test
    void cancelAfterCompletionDoesNothing() {
        final GrpcClientCall<String, String> call = started();
        call.onTrailers(headers("grpc-status", "0"));
        call.cancel();

        assertThat(transport.cancels.get()).isZero();
        assertThat(replies.events).containsExactly("end", "complete");
    }

    @Test
    void deadlineSendsTimeoutHeaderAndExpires() {
        final GrpcClientCall<String, String> call = call(Map.of(), Duration.ofMillis(1500));
        call.start();

        final String timeout = transport.header("grpc-timeout");
        assertThat(timeout).isNotNull();
        assertThat(GrpcTimeout.parseNanos(timeout).getAsLong()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(1500));
        assertThat(scheduler.delayNanos).isPositive().isLessThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(1500));

        scheduler.fire();

        assertThat(transport.cancels.get()).isEqualTo(1);
        assertThat(replies.events).containsExactly("error:DEADLINE_EXCEEDED");
        assertThat(call.isCompleted()).isTrue();
    }

    @Test
    void completionCancelsDeadline() {
        final GrpcClientCall<String, String> call = call(Map.of(), Duration.ofSeconds(5));
        call.start();
        call.onTrailers(headers("grpc-status", "0"));

        assertThat(scheduler.cancelled).isTrue();
        scheduler.fire();
        assertThat(replies.events).containsExactly("end", "complete");
        assertThat(transport.cancels.get()).isZero();
    }

    @Test
    void timeoutHeaderFitsEightDigits() {
        assertThat(GrpcTimeout.toHeaderValue(TimeUnit.MILLISECONDS.toNanos(1500)))
                .isEqualTo("1500m");
        assertThat(GrpcTimeout.toHeaderValue(5)).isEqualTo("5n");
        assertThat(GrpcTimeout.toHeaderValue(0)).isEqualTo("1n");
        assertThat(GrpcTimeout.toHeaderValue(123_456_789L)).isEqualTo("123457u");
        for (final long nanos :
                new long[] {1, 999, 123_456_789L, 99_999_999_999L, TimeUnit.HOURS.toNanos(30), Long.MAX_VALUE}) {
            final String value = GrpcTimeout.toHeaderValue(nanos);
            assertThat(value).matches("\\d{1,8}[HMSmun]");
            // Rounded up, never shorter than requested.
            assertThat(GrpcTimeout.parseNanos(value).getAsLong()).isGreaterThanOrEqualTo(nanos);
        }
    }

    /**
     * The server enforces the deadline too, and its cancel can arrive before the local deadline fires: once the
     * deadline has passed, a cancel from the server is reported as the deadline, as grpc-java does.
     */
    @Test
    void serverCancelAfterTheDeadlineIsDeadlineExceeded() throws InterruptedException {
        final GrpcClientCall<String, String> reset = call(Map.of(), Duration.ofMillis(1));
        reset.start();
        Thread.sleep(5);
        reset.onTransportError(GrpcStatus.CANCELLED, null);

        final GrpcClientCall<String, String> trailers = call(Map.of(), Duration.ofMillis(1));
        trailers.start();
        Thread.sleep(5);
        trailers.onTrailers(headers("grpc-status", Integer.toString(GrpcStatus.CANCELLED.ordinal())));

        assertThat(replies.events).containsExactly("error:DEADLINE_EXCEEDED", "end", "error:DEADLINE_EXCEEDED");
    }

    @Test
    void serverCancelBeforeTheDeadlineIsCancelled() {
        final GrpcClientCall<String, String> call = call(Map.of(), Duration.ofSeconds(30));
        call.start();
        call.onTransportError(GrpcStatus.CANCELLED, null);

        assertThat(replies.events).containsExactly("error:CANCELLED");
    }

    @Test
    void transportErrorGivesUnavailable() {
        final GrpcClientCall<String, String> call = started();
        final IOException cause = new IOException("connection reset");
        call.onTransportError(GrpcStatus.UNAVAILABLE, cause);

        assertThat(replies.events).containsExactly("error:UNAVAILABLE");
        assertThat(replies.errors.getFirst().getCause()).isSameAs(cause);
        assertThat(transport.cancels.get()).isZero();
        assertThat(call.isCompleted()).isTrue();
    }

    @Test
    void sendAfterCompleteRequestsThrows() {
        final GrpcClientCall<String, String> call = started();
        call.sendRequest("one", false);
        call.completeRequests();
        call.completeRequests();

        assertThatThrownBy(() -> call.sendRequest("two", false)).isInstanceOf(IllegalStateException.class);
        assertThat(transport.events).containsExactly("headers", "message", "halfClose");
    }

    @Test
    void sendAfterEndOfStreamRequestThrows() {
        final GrpcClientCall<String, String> call = started();
        call.sendRequest("one", true);

        assertThatThrownBy(() -> call.sendRequest("two", false)).isInstanceOf(IllegalStateException.class);
        call.completeRequests();
        assertThat(transport.events).containsExactly("headers", "message:eos");
    }

    @Test
    void requestCompressedWithConfiguredEncoding() {
        config = config("gzip", 1024);
        final GrpcClientCall<String, String> call = started();
        call.sendRequest("squeeze me", false);

        assertThat(transport.header("grpc-encoding")).isEqualTo("gzip");
        final FakeClientStreamTransport.Message message = transport.messages.getFirst();
        assertThat(message.compressed()).isTrue();
        assertThat(GrpcCompression.decompress(GrpcCompression.getDecompressor("gzip"), message.payload(), 1024))
                .isEqualTo(text("squeeze me"));
    }

    @Test
    void unknownRequestEncodingFallsBackToIdentity() {
        config = config("no-such-encoding", 1024);
        final GrpcClientCall<String, String> call = started();
        call.sendRequest("plain", false);

        assertThat(transport.header("grpc-encoding")).isEqualTo("identity");
        assertThat(transport.messages.getFirst().compressed()).isFalse();
    }

    @Test
    void compressedReplyDecompressed() {
        final GrpcClientCall<String, String> call = started();
        call.onHeaders(headers("grpc-encoding", "gzip"));
        final Bytes compressed = GrpcCompression.getCompressor("gzip").compress(text("zipped"));
        call.onData(input(GrpcFramer.frame(GrpcFramer.COMPRESSED_FLAG, compressed)), false);
        call.onTrailers(headers("grpc-status", "0"));

        assertThat(replies.events).containsExactly("next:zipped", "end", "complete");
        assertThat(transport.received).containsExactly(compressed);
    }

    @Test
    void oversizeReplyIsResourceExhausted() {
        config = config("identity", 10);
        final GrpcClientCall<String, String> call = started();
        call.onHeaders(headers());
        final byte[] frame = frame("this reply is much too long");
        call.onData(input(frame), false);
        // Data after the failure is credited and ignored.
        call.onData(input(frame("x")), false);

        assertThat(replies.events).containsExactly("error:RESOURCE_EXHAUSTED");
        assertThat(transport.cancels.get()).isEqualTo(1);
        assertThat(transport.totalConsumed()).isEqualTo(frame.length + GrpcDeframer.PREFIX_LENGTH + 1);
    }

    @Test
    void oversizeDecompressedReplyIsResourceExhausted() {
        config = config("identity", 64);
        final GrpcClientCall<String, String> call = started();
        call.onHeaders(headers("grpc-encoding", "gzip"));
        final Bytes compressed = GrpcCompression.getCompressor("gzip").compress(Bytes.wrap(new byte[4096]));
        call.onData(input(GrpcFramer.frame(GrpcFramer.COMPRESSED_FLAG, compressed)), false);

        assertThat(replies.events).containsExactly("error:RESOURCE_EXHAUSTED");
        assertThat(transport.cancels.get()).isEqualTo(1);
        assertThat(transport.totalConsumed()).isEqualTo(GrpcDeframer.PREFIX_LENGTH + (int) compressed.length());
    }

    @Test
    void parseFailureIsInternalAndResetsStream() {
        final GrpcClientCall<String, String> call = started();
        call.onHeaders(headers());
        call.onData(input(frame(StringCodec.BAD)), false);

        assertThat(replies.events).containsExactly("error:INTERNAL");
        assertThat(replies.errors.getFirst().getCause()).isInstanceOf(ParseException.class);
        assertThat(transport.cancels.get()).isEqualTo(1);
    }

    @Test
    void replyPipelineFailureCancelsCall() {
        final RuntimeException failure = new RuntimeException("app failed");
        replies.onNextHook = item -> {
            throw failure;
        };
        final GrpcClientCall<String, String> call = started();
        call.onHeaders(headers());
        call.onData(input(concat(frame("a"), frame("b"))), false);
        call.onTrailers(headers("grpc-status", "0"));

        assertThat(replies.events).containsExactly("next:a", "error:CANCELLED");
        assertThat(replies.errors.getFirst().getCause()).isSameAs(failure);
        assertThat(transport.cancels.get()).isEqualTo(1);
        assertThat(transport.totalConsumed()).isEqualTo(2 * (GrpcDeframer.PREFIX_LENGTH + 1));
    }

    @Test
    void messagesSplitAcrossChunksAreReassembledAndCredited() {
        final GrpcClientCall<String, String> call = started();
        call.onHeaders(headers());
        final byte[] all = concat(frame("first"), frame("second"));
        call.onData(input(all, 0, 3), false);
        call.onData(input(all, 3, 9), false);
        call.onData(input(all, 12, all.length - 12), false);
        call.onTrailers(headers("grpc-status", "0"));

        assertThat(replies.events).containsExactly("next:first", "next:second", "end", "complete");
        assertThat(transport.totalConsumed()).isEqualTo(all.length);
    }

    @Test
    void bytesOfAPartialReplyAreCreditedAtOnce() {
        // A reply larger than the flow-control window can only arrive if its bytes are credited before it is whole.
        final GrpcClientCall<String, String> call = started();
        call.onHeaders(headers());
        final byte[] all = concat(frame("first"), frame("second"));
        call.onData(input(all, 0, 3), false);
        assertThat(transport.totalConsumed()).isEqualTo(3);
        call.onData(input(all, 3, 9), false);
        assertThat(transport.totalConsumed()).isEqualTo(12);
        call.onData(input(all, 12, all.length - 12), false);
        call.onTrailers(headers("grpc-status", "0"));

        assertThat(replies.events).containsExactly("next:first", "next:second", "end", "complete");
        assertThat(transport.totalConsumed()).isEqualTo(all.length);
    }

    @Test
    void dataEndingStreamWithoutTrailersIsAnError() {
        final GrpcClientCall<String, String> call = started();
        call.onHeaders(headers());
        call.onData(input(frame("a")), true);

        assertThat(replies.events).containsExactly("next:a", "end", "error:INTERNAL");
    }

    @Test
    void cancelWhileOnNextRunsIsDeliveredAfterItReturns() throws Exception {
        final CountDownLatch inOnNext = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        replies.onNextHook = item -> {
            inOnNext.countDown();
            await(release);
        };
        final GrpcClientCall<String, String> call = started();
        call.onHeaders(headers());
        final Thread receiver = Thread.ofPlatform().start(() -> call.onData(input(frame("slow")), false));
        assertThat(inOnNext.await(10, TimeUnit.SECONDS)).isTrue();

        // Cancelling from another thread does not wait for the application's onNext to return.
        call.cancel();
        assertThat(transport.cancels.get()).isEqualTo(1);
        assertThat(replies.events).containsExactly("next:slow");

        release.countDown();
        receiver.join(10_000);
        assertThat(replies.events).containsExactly("next:slow", "error:CANCELLED");
    }

    @Test
    void cancelFromInsideOnNextIsDeliveredAfterOnNextReturns() {
        final List<GrpcClientCall<String, String>> holder = new ArrayList<>();
        replies.onNextHook = item -> {
            holder.getFirst().cancel();
            replies.events.add("after-cancel");
        };
        final GrpcClientCall<String, String> call = started();
        holder.add(call);
        call.onHeaders(headers());
        call.onData(input(concat(frame("a"), frame("b"))), false);

        assertThat(replies.events).containsExactly("next:a", "after-cancel", "error:CANCELLED");
    }

    @Test
    void offloadExecutorDeliversInOrderOffTheTransportThread() throws Exception {
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            transport = new FakeClientStreamTransport(executor);
            final List<String> threads = new CopyOnWriteArrayList<>();
            replies.onNextHook = item -> threads.add(Thread.currentThread().getName());
            final GrpcClientCall<String, String> call = started();
            call.onHeaders(headers());
            call.onData(input(concat(frame("1"), frame("2"), frame("3"))), false);
            call.onTrailers(headers("grpc-status", "0"));

            assertThat(replies.done.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(replies.events).containsExactly("next:1", "next:2", "next:3", "end", "complete");
            assertThat(threads).doesNotContain(Thread.currentThread().getName());
            assertThat(transport.totalConsumed()).isEqualTo(3 * (GrpcDeframer.PREFIX_LENGTH + 1));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void offloadCancelSkipsQueuedReplies() throws Exception {
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            final CountDownLatch release = new CountDownLatch(1);
            transport = new FakeClientStreamTransport(executor);
            replies.onNextHook = item -> await(release);
            final GrpcClientCall<String, String> call = started();
            call.onHeaders(headers());
            call.onData(input(concat(frame("1"), frame("2"), frame("3"))), false);
            call.cancel();
            release.countDown();

            assertThat(replies.done.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(replies.events).last().isEqualTo("error:CANCELLED");
            assertThat(replies.events.stream()
                            .filter(e -> e.startsWith("next:"))
                            .count())
                    .isLessThanOrEqualTo(1);
            executor.submit(() -> {}).get(10, TimeUnit.SECONDS);
            // Skipped replies are still credited.
            assertThat(transport.totalConsumed()).isEqualTo(3 * (GrpcDeframer.PREFIX_LENGTH + 1));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void cancelBeforeStartSendsNothing() {
        final GrpcClientCall<String, String> call = call(Map.of(), Duration.ofSeconds(1));
        call.cancel();
        call.start();

        assertThat(transport.events).containsExactly("cancel");
        assertThat(transport.headers).isEmpty();
        assertThat(scheduler.task).isNull();
        assertThat(replies.events).containsExactly("error:CANCELLED");
    }

    @Test
    void offloadReplyParseFailureAfterTrailersIsReported() throws Exception {
        final RecordingPipeline result = offloadReplyAfterTrailers(frame(StringCodec.BAD));

        assertThat(result.events).containsExactly("end", "error:INTERNAL");
        assertThat(result.errors.getFirst().getCause()).isInstanceOf(ParseException.class);
    }

    @Test
    void offloadReplyPipelineFailureAfterTrailersIsReported() throws Exception {
        final RuntimeException failure = new RuntimeException("app failed");
        replies.onNextHook = item -> {
            throw failure;
        };
        final RecordingPipeline result = offloadReplyAfterTrailers(concat(frame("a"), frame("b")));

        assertThat(result.events).containsExactly("next:a", "end", "error:CANCELLED");
        assertThat(result.errors.getFirst().getCause()).isSameAs(failure);
    }

    /** Queue the replies behind a blocked executor so the server's trailers arrive before they are handled. */
    private RecordingPipeline offloadReplyAfterTrailers(final byte[] data) throws Exception {
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            final CountDownLatch release = new CountDownLatch(1);
            executor.execute(() -> await(release));
            transport = new FakeClientStreamTransport(executor);
            final GrpcClientCall<String, String> call = started();
            call.onHeaders(headers());
            call.onData(input(data), false);
            call.onTrailers(headers("grpc-status", "0"));
            release.countDown();

            assertThat(replies.done.await(10, TimeUnit.SECONDS)).isTrue();
            executor.shutdown();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            assertThat(transport.totalConsumed()).isEqualTo(data.length);
            return replies;
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void onlyOneTerminalCallbackEver() throws Exception {
        raceTerminalOutcomes(false);
    }

    @Test
    void onlyOneTerminalCallbackEverWithOffloadExecutor() throws Exception {
        raceTerminalOutcomes(true);
    }

    private void raceTerminalOutcomes(final boolean offload) throws Exception {
        final ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            for (int i = 0; i < 1000; i++) {
                final ExecutorService callbacks = offload ? Executors.newSingleThreadExecutor() : null;
                transport =
                        callbacks == null ? new FakeClientStreamTransport() : new FakeClientStreamTransport(callbacks);
                scheduler = new FakeScheduler();
                replies = new RecordingPipeline();
                final int index = i;
                final GrpcClientCall<String, String> call = call(Map.of(), Duration.ofHours(1));
                call.start();
                call.onHeaders(headers());
                final FakeScheduler deadline = scheduler;
                final CyclicBarrier barrier = new CyclicBarrier(5);
                final List<Callable<Void>> racers = List.of(
                        () -> {
                            barrier.await();
                            call.cancel();
                            return null;
                        },
                        () -> {
                            barrier.await();
                            deadline.fire();
                            return null;
                        },
                        () -> {
                            barrier.await();
                            // Every other iteration the reply fails, racing a failure with the other outcomes.
                            call.onData(input(frame(index % 2 == 0 ? "x" : StringCodec.BAD)), false);
                            call.onTrailers(headers("grpc-status", "0"));
                            return null;
                        },
                        () -> {
                            barrier.await();
                            call.onTransportError(GrpcStatus.UNAVAILABLE, null);
                            return null;
                        },
                        () -> {
                            barrier.await();
                            call.sendRequest("y", false);
                            return null;
                        });
                final List<Future<Void>> futures = new ArrayList<>();
                for (final Callable<Void> racer : racers) {
                    futures.add(pool.submit(racer));
                }
                for (final Future<?> future : futures) {
                    future.get(10, TimeUnit.SECONDS);
                }
                if (callbacks != null) {
                    callbacks.shutdown();
                    assertThat(callbacks.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
                }
                final String iteration = "iteration " + i + " " + replies.events;
                assertThat(call.isCompleted()).as(iteration).isTrue();
                assertThat(replies.terminals()).as(iteration).isEqualTo(1);
                // Nothing reaches the application after the terminal callback.
                assertThat(replies.events.getLast()).as(iteration).matches("complete|error:.*");
                assertThat(transport.cancels.get()).as(iteration).isLessThanOrEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Helpers

    private static Bytes text(final String s) {
        return Bytes.wrap(s.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] frame(final String s) {
        return GrpcFramer.frame(GrpcFramer.UNCOMPRESSED_FLAG, text(s));
    }

    private static byte[] concat(final byte[]... arrays) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (final byte[] a : arrays) {
            out.writeBytes(a);
        }
        return out.toByteArray();
    }

    private static GrpcDeframer.Input input(final byte[] data) {
        return input(data, 0, data.length);
    }

    private static GrpcDeframer.Input input(final byte[] data, final int offset, final int length) {
        return new GrpcDeframer.Input() {
            private int position = offset;
            private final int limit = offset + length;

            @Override
            public int available() {
                return limit - position;
            }

            @Override
            public int read() {
                return data[position++] & 0xFF;
            }

            @Override
            public void read(final byte[] dst, final int dstOffset, final int len) {
                System.arraycopy(data, position, dst, dstOffset, len);
                position += len;
            }
        };
    }

    private static GrpcRequestHeaders headers(final String... namesAndValues) {
        final Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            map.put(namesAndValues[i], namesAndValues[i + 1]);
        }
        return new GrpcRequestHeaders() {
            @Override
            public String get(final String name) {
                return map.get(name);
            }

            @Override
            public List<String> getAll(final String name) {
                return map.containsKey(name) ? List.of(map.get(name).split(",")) : List.of();
            }

            @Override
            public void forEach(final BiConsumer<String, String> action) {
                map.forEach(action);
            }
        };
    }

    private static void await(final CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch never released");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Records every signal as a short string. */
    private static final class RecordingPipeline implements Pipeline<String> {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();
        final CountDownLatch done = new CountDownLatch(1);
        volatile Consumer<String> onNextHook;

        @Override
        public void onSubscribe(final Flow.Subscription subscription) {
            events.add("subscribe");
        }

        @Override
        public void onNext(final String item) {
            events.add("next:" + item);
            final Consumer<String> hook = onNextHook;
            if (hook != null) {
                hook.accept(item);
            }
        }

        @Override
        public void clientEndStreamReceived() {
            events.add("end");
        }

        @Override
        public void onError(final Throwable throwable) {
            errors.add(throwable);
            events.add("error:" + (throwable instanceof GrpcException g ? g.status() : throwable));
            done.countDown();
        }

        @Override
        public void onComplete() {
            events.add("complete");
            done.countDown();
        }

        long terminals() {
            return events.stream()
                    .filter(e -> e.equals("complete") || e.startsWith("error:"))
                    .count();
        }
    }

    /** A scheduler that only runs its task when the test fires it. */
    private static final class FakeScheduler implements DeadlineScheduler {
        volatile long delayNanos = -1;
        volatile Runnable task;
        volatile boolean cancelled;

        @Override
        public Cancellable schedule(final long delay, final Runnable scheduledTask) {
            this.delayNanos = delay;
            this.task = scheduledTask;
            return () -> cancelled = true;
        }

        void fire() {
            final Runnable scheduled = task;
            if (scheduled != null) {
                scheduled.run();
            }
        }
    }

    /** UTF-8 strings; the text {@link #BAD} fails to parse. */
    private static final class StringCodec extends Codec<String> {
        static final StringCodec INSTANCE = new StringCodec();
        static final String BAD = "bad";

        @Override
        protected String parseImpl(
                final ReadableSequentialData input,
                final boolean strictMode,
                final boolean parseUnknownFields,
                final int maxDepth,
                final int maxSize)
                throws ParseException {
            final String text = input.readBytes((int) input.remaining()).asUtf8String();
            if (BAD.equals(text)) {
                throw new ParseException("cannot parse " + text);
            }
            return text;
        }

        @Override
        protected void writeImpl(final String item, final WritableSequentialData output) {
            output.writeBytes(item.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        protected long writeImpl(final String item, final RandomAccessData output, final long offset) {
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
