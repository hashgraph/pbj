// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.hedera.pbj.grpc.common.DeadlineScheduler;
import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.GrpcFramer;
import com.hedera.pbj.grpc.common.GrpcRequestHeaders;
import com.hedera.pbj.grpc.common.metrics.GrpcMetrics;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import com.hedera.pbj.runtime.grpc.ServiceInterface.MethodType;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class GrpcServerCallTest {
    private static final String SERVICE = "test.Svc";
    private static final String METHOD = "Call";
    private static final GrpcServiceOptions OPTIONS =
            new GrpcServiceOptions("identity", Set.of("identity"), 1000, Map.of(), null);

    private FakeServerStreamTransport transport;
    private FakeScheduler scheduler;
    private RecordingMetrics metrics;
    private FakeHeaders headers;
    private TestService service;

    @BeforeEach
    void setUp() {
        transport = new FakeServerStreamTransport();
        scheduler = new FakeScheduler();
        metrics = new RecordingMetrics();
        headers = new FakeHeaders();
        headers.put("content-type", "application/grpc");
        service = new TestService();
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Tests

    @Test
    void unaryHappyPath() {
        final GrpcServerCall call = call(MethodType.UNARY);
        service.onEndStream = responses -> {
            responses.onNext(text("reply"));
            responses.onComplete();
        };
        call.start();
        assertThat(transport.events).containsExactly("headers:application/grpc,identity,identity");

        call.onData(input(frame("hello")), true);

        assertThat(service.app.events).containsExactly("onNext:hello", "end");
        assertThat(transport.messages).containsExactly(text("reply"));
        assertThat(transport.compressedFlags).containsExactly(false);
        assertThat(transport.trailers)
                .containsExactly(new FakeServerStreamTransport.Trailers(GrpcStatus.OK, null, false, 200));
        assertThat(transport.events)
                .containsExactly(
                        "headers:application/grpc,identity,identity", "message:5", "trailers:" + GrpcStatus.OK);
        assertThat(service.options.contentType()).isEqualTo("application/grpc+proto");
        assertThat(service.options.maxMessageSizeBytes()).isEqualTo(1000);
        assertThat(call.isCompleted()).isTrue();
    }

    @Test
    void badContentTypeIs415TrailersOnly() {
        headers.put("content-type", "text/plain");
        final GrpcServerCall call = call(MethodType.UNARY);
        call.start();

        assertThat(transport.events).containsExactly("trailers:" + GrpcStatus.INVALID_ARGUMENT);
        assertThat(transport.trailers.getFirst().trailersOnly()).isTrue();
        assertThat(transport.trailers.getFirst().httpStatus()).isEqualTo(415);
        assertThat(service.openCount.get()).isZero();
        assertThat(call.isCompleted()).isTrue();
        assertThat(metrics.events)
                .contains("callRejected:" + GrpcMetrics.RejectReason.BAD_CONTENT_TYPE)
                .contains("callCompleted:" + GrpcStatus.INVALID_ARGUMENT);
    }

    @Test
    void unknownEncodingIsUnimplemented() {
        headers.put("grpc-encoding", "bogus");
        final GrpcServerCall call = call(MethodType.UNARY);
        call.start();

        assertThat(transport.events).containsExactly("trailers:" + GrpcStatus.UNIMPLEMENTED);
        assertThat(transport.trailers.getFirst().trailersOnly()).isTrue();
        assertThat(transport.trailers.getFirst().httpStatus()).isEqualTo(200);
        assertThat(service.openCount.get()).isZero();
        assertThat(metrics.events).contains("callRejected:" + GrpcMetrics.RejectReason.UNSUPPORTED_ENCODING);
    }

    @Test
    void secondRequestOnUnaryIsInvalidArgument() {
        final GrpcServerCall call = call(MethodType.UNARY);
        call.start();
        call.onData(input(concat(frame("one"), frame("two"))), true);

        assertThat(trailerStatuses()).containsExactly(GrpcStatus.INVALID_ARGUMENT);
        assertThat(transport.trailers.getFirst().trailersOnly()).isFalse();
        assertThat(service.app.events).containsExactly("onNext:one", "onError:" + GrpcStatus.INVALID_ARGUMENT);
    }

    @Test
    void truncatedMessageIsInvalidArgument() {
        final GrpcServerCall call = call(MethodType.UNARY);
        call.start();
        final byte[] frame = frame("hello");
        call.onData(input(java.util.Arrays.copyOf(frame, 7)), true);

        assertThat(trailerStatuses()).containsExactly(GrpcStatus.INVALID_ARGUMENT);
        assertThat(service.app.events).containsExactly("onError:" + GrpcStatus.INVALID_ARGUMENT);
    }

    @Test
    void missingRequestOnUnaryEndOfStreamIsInvalidArgument() {
        final GrpcServerCall call = call(MethodType.UNARY);
        call.start();
        call.onData(input(new byte[0]), true);

        assertThat(trailerStatuses()).containsExactly(GrpcStatus.INVALID_ARGUMENT);
        assertThat(service.app.events).containsExactly("onError:" + GrpcStatus.INVALID_ARGUMENT);
    }

    @Test
    void openThrowsGrpcExceptionGivesItsStatus() {
        service.openFailure = new GrpcException(GrpcStatus.PERMISSION_DENIED, "no");
        final GrpcServerCall call = call(MethodType.UNARY);
        call.start();

        // Response headers were already sent before open, so the status goes in normal trailers.
        assertThat(transport.trailers)
                .containsExactly(
                        new FakeServerStreamTransport.Trailers(GrpcStatus.PERMISSION_DENIED, "no", false, 200));
        assertThat(call.isCompleted()).isTrue();
        assertThat(metrics.events).contains("callRejected:" + GrpcMetrics.RejectReason.OPEN_FAILED);
        // Data arriving after the failure is ignored but its flow-control credit is returned.
        call.onData(input(frame("late")), true);
        assertThat(transport.trailers).hasSize(1);
        assertThat(transport.consumed).containsExactly(frame("late").length);
    }

    @Test
    void openThrowsRuntimeExceptionGivesUnknown() {
        service.openFailure = new IllegalStateException("secret");
        final GrpcServerCall call = call(MethodType.UNARY);
        final List<LogRecord> logged = captureLogs(call::start);

        assertThat(transport.trailers)
                .containsExactly(new FakeServerStreamTransport.Trailers(GrpcStatus.UNKNOWN, null, false, 200));
        assertThat(logged).singleElement().satisfies(r -> assertThat(r.getThrown())
                .isSameAs(service.openFailure));
    }

    @Test
    void deadlineBeforeOpenReturnsIsDeliveredAfterOpen() throws Exception {
        headers.put("grpc-timeout", "1S");
        final GrpcServerCall call = call(MethodType.UNARY);
        final List<String> seenDuringOpen = new ArrayList<>();
        service.duringOpen = () -> {
            scheduler.fire();
            seenDuringOpen.addAll(transport.events);
            seenDuringOpen.add("app:" + service.app.events.size());
        };
        Thread.sleep(20);
        call.start();

        // The deadline is measured from header receipt (call construction), not from start().
        assertThat(scheduler.delayNanos).isPositive().isLessThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(980));
        assertThat(seenDuringOpen)
                .containsExactly(
                        "headers:application/grpc,identity,identity",
                        "trailers:" + GrpcStatus.DEADLINE_EXCEEDED,
                        "app:0");
        assertThat(service.app.events).containsExactly("onError:" + GrpcStatus.DEADLINE_EXCEEDED);
        assertThat(metrics.events).contains("deadlineExceeded");
    }

    @Test
    void deadlineSendsDeadlineExceededOnce() {
        headers.put("grpc-timeout", "100m");
        final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
        call.start();
        final RecordingSubscription subscription = new RecordingSubscription();
        service.responses.onSubscribe(subscription);

        scheduler.fire();
        scheduler.fire();
        service.responses.onComplete();

        assertThat(trailerStatuses()).containsExactly(GrpcStatus.DEADLINE_EXCEEDED);
        assertThat(transport.trailers.getFirst().trailersOnly()).isFalse();
        assertThat(service.app.events).containsExactly("onError:" + GrpcStatus.DEADLINE_EXCEEDED);
        assertThat(subscription.cancelled.get()).isEqualTo(1);
        assertThat(metrics.events.stream().filter("deadlineExceeded"::equals)).hasSize(1);
    }

    @Test
    void completionCancelsTheDeadline() {
        headers.put("grpc-timeout", "100m");
        final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
        call.start();
        service.responses.onComplete();
        assertThat(scheduler.cancelled).isTrue();
    }

    @Test
    void onErrorGrpcExceptionUsesItsStatus() {
        final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
        call.start();
        service.responses.onError(new GrpcException(GrpcStatus.NOT_FOUND, "x"));

        assertThat(transport.trailers)
                .containsExactly(new FakeServerStreamTransport.Trailers(GrpcStatus.NOT_FOUND, "x", false, 200));
    }

    @Test
    void onErrorOtherIsInternal() {
        final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
        call.start();
        service.responses.onError(new IllegalStateException("secret"));

        assertThat(transport.trailers)
                .containsExactly(new FakeServerStreamTransport.Trailers(GrpcStatus.INTERNAL, null, false, 200));
    }

    @Test
    void onlyOneTrailerEver() throws Exception {
        headers.put("grpc-timeout", "1H");
        final ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            for (int i = 0; i < 1000; i++) {
                transport = new FakeServerStreamTransport();
                scheduler = new FakeScheduler();
                metrics = new RecordingMetrics();
                final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
                call.start();
                final Pipeline<? super Bytes> responses = service.responses;
                final FakeScheduler deadline = scheduler;
                final CyclicBarrier barrier = new CyclicBarrier(5);
                final List<Callable<Void>> racers = List.of(
                        () -> {
                            barrier.await();
                            responses.onComplete();
                            return null;
                        },
                        () -> {
                            barrier.await();
                            responses.onError(new GrpcException(GrpcStatus.ABORTED));
                            return null;
                        },
                        () -> {
                            barrier.await();
                            deadline.fire();
                            return null;
                        },
                        () -> {
                            barrier.await();
                            call.onCancel(GrpcStatus.CANCELLED);
                            return null;
                        },
                        () -> {
                            barrier.await();
                            responses.onNext(text("x"));
                            return null;
                        });
                final List<Future<Void>> futures = new ArrayList<>();
                for (final Callable<Void> racer : racers) {
                    futures.add(pool.submit(racer));
                }
                for (final Future<?> future : futures) {
                    future.get(10, TimeUnit.SECONDS);
                }
                final String iteration = "iteration " + i;
                assertThat(call.isCompleted()).isTrue();
                assertThat(metrics.events.stream().filter(e -> e.startsWith("callCompleted:")))
                        .as(iteration)
                        .hasSize(1);
                final boolean cancelWon = metrics.events.contains("callCompleted:" + GrpcStatus.CANCELLED);
                assertThat(transport.trailers).as(iteration).hasSize(cancelWon ? 0 : 1);
                if (!cancelWon) {
                    // Nothing is sent after the trailers.
                    assertThat(transport.events.getLast()).as(iteration).startsWith("trailers:");
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void onNextAfterCompleteIsIgnored() {
        final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
        call.start();
        service.responses.onComplete();
        service.responses.onNext(text("late"));

        assertThat(transport.messages).isEmpty();
        assertThat(transport.events).last().isEqualTo("trailers:" + GrpcStatus.OK);
    }

    @Test
    void cancelNotifiesRequestPipelineAndCancelsSubscription() {
        final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
        call.start();
        final RecordingSubscription subscription = new RecordingSubscription();
        service.responses.onSubscribe(subscription);
        assertThat(subscription.requested.get()).isEqualTo(Long.MAX_VALUE);

        call.onCancel(GrpcStatus.CANCELLED);

        assertThat(subscription.cancelled.get()).isEqualTo(1);
        assertThat(service.app.events).containsExactly("onError:" + GrpcStatus.CANCELLED);
        assertThat(transport.trailers).isEmpty();
        assertThat(call.isCompleted()).isTrue();
        assertThat(metrics.events).contains("callCompleted:" + GrpcStatus.CANCELLED);

        // A subscription arriving after cancellation is cancelled straight away.
        final RecordingSubscription late = new RecordingSubscription();
        service.responses.onSubscribe(late);
        assertThat(late.cancelled.get()).isEqualTo(1);
    }

    @Test
    void claimedCancelWinsOverLaterCompletionAndNotifiesTheAppWhenRun() {
        final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
        call.start();
        final RecordingSubscription subscription = new RecordingSubscription();
        service.responses.onSubscribe(subscription);

        final Runnable notifyApp = call.claimCancel(GrpcStatus.CANCELLED);

        // The terminal state is claimed at once, without running application code.
        assertThat(notifyApp).isNotNull();
        assertThat(call.isCompleted()).isTrue();
        assertThat(metrics.events).contains("callCompleted:" + GrpcStatus.CANCELLED);
        assertThat(subscription.cancelled.get()).isZero();
        assertThat(service.app.events).isEmpty();

        // The application completes before the deferred notification runs: it loses.
        service.responses.onComplete();
        assertThat(transport.trailers).isEmpty();

        notifyApp.run();
        assertThat(subscription.cancelled.get()).isEqualTo(1);
        assertThat(service.app.events).containsExactly("onError:" + GrpcStatus.CANCELLED);
        assertThat(metrics.events.stream().filter(e -> e.startsWith("callCompleted:")))
                .containsExactly("callCompleted:" + GrpcStatus.CANCELLED);
    }

    @Test
    void claimCancelAfterCompletionReturnsNull() {
        final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
        call.start();
        final RecordingSubscription subscription = new RecordingSubscription();
        service.responses.onSubscribe(subscription);
        service.responses.onComplete();

        assertThat(call.claimCancel(GrpcStatus.CANCELLED)).isNull();
        assertThat(subscription.cancelled.get()).isZero();
        assertThat(service.app.events).isEmpty();
    }

    @Test
    void claimedCancelOfHalfClosedCallOnlyCancelsSubscription() {
        final GrpcServerCall call = call(MethodType.SERVER_STREAMING);
        call.start();
        final RecordingSubscription subscription = new RecordingSubscription();
        service.responses.onSubscribe(subscription);
        call.onData(input(frame("req")), true);

        final Runnable notifyApp = call.claimCancel(GrpcStatus.CANCELLED);
        assertThat(notifyApp).isNotNull();
        notifyApp.run();

        assertThat(subscription.cancelled.get()).isEqualTo(1);
        assertThat(service.app.events).containsExactly("onNext:req", "end");
    }

    @Test
    void halfClosedServerStreamCancelledOnReset() {
        final GrpcServerCall call = call(MethodType.SERVER_STREAMING);
        call.start();
        final RecordingSubscription subscription = new RecordingSubscription();
        service.responses.onSubscribe(subscription);
        call.onData(input(frame("req")), true);
        service.responses.onNext(text("r1"));

        call.onCancel(GrpcStatus.CANCELLED);

        assertThat(subscription.cancelled.get()).isEqualTo(1);
        assertThat(service.app.events).containsExactly("onNext:req", "end");
        assertThat(transport.trailers).isEmpty();
    }

    @Test
    void cancelFromAnotherThreadDuringOpenIsDeliveredAfterOpenReturns() {
        final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
        service.duringOpen = () -> {
            final Thread canceller = Thread.ofPlatform().start(() -> call.onCancel(GrpcStatus.CANCELLED));
            try {
                canceller.join(2000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        };

        call.start();

        assertThat(service.app.events).containsExactly("onError:" + GrpcStatus.CANCELLED);
        assertThat(transport.trailers).isEmpty();
        assertThat(metrics.events)
                .filteredOn(event -> event.startsWith("callCompleted"))
                .containsExactly("callCompleted:" + GrpcStatus.CANCELLED);
    }

    @Test
    void cancelRacingDataOnAnotherThreadEndsTheCallOnce() throws Exception {
        for (int i = 0; i < 200; i++) {
            setUp();
            final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
            call.start();
            final RecordingSubscription subscription = new RecordingSubscription();
            service.responses.onSubscribe(subscription);
            final CountDownLatch go = new CountDownLatch(1);
            final Thread canceller = Thread.ofPlatform().start(() -> {
                try {
                    go.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                call.onCancel(GrpcStatus.CANCELLED);
            });
            go.countDown();
            for (int m = 0; m < 20; m++) {
                call.onData(input(frame("m")), m == 19);
            }
            canceller.join(2000);

            assertThat(call.isCompleted()).isTrue();
            assertThat(transport.trailers).isEmpty();
            assertThat(subscription.cancelled.get()).isEqualTo(1);
            assertThat(metrics.events)
                    .filteredOn(event -> event.startsWith("callCompleted"))
                    .containsExactly("callCompleted:" + GrpcStatus.CANCELLED);
            final List<String> events = service.app.events;
            assertThat(events).filteredOn(event -> event.startsWith("onError")).hasSizeLessThanOrEqualTo(1);
            // The app learns the request stream ended: either the client half-closed first, or it was cancelled.
            assertThat(events).containsAnyOf("end", "onError:" + GrpcStatus.CANCELLED);
        }
    }

    @Test
    void messageConsumedCalledAfterOnNextReturns() {
        final GrpcServerCall call = call(MethodType.CLIENT_STREAMING);
        final List<Integer> consumedDuringOnNext = new ArrayList<>();
        service.onNext = () -> consumedDuringOnNext.addAll(transport.consumed);
        call.start();
        call.onData(input(frame("abc")), false);

        assertThat(consumedDuringOnNext).isEmpty();
        assertThat(transport.consumed).containsExactly(GrpcDeframer.PREFIX_LENGTH + 3);
    }

    @Test
    void bytesOfAPartialRequestAreCreditedAtOnce() {
        // A request larger than the flow-control window can only arrive if its bytes are credited before it is whole.
        final GrpcServerCall call = call(MethodType.CLIENT_STREAMING);
        final List<Integer> consumedDuringOnNext = new ArrayList<>();
        service.onNext = () -> consumedDuringOnNext.addAll(transport.consumed);
        call.start();
        final byte[] all = concat(frame("first"), frame("second"));
        call.onData(input(java.util.Arrays.copyOfRange(all, 0, 3)), false);
        assertThat(transport.consumed).containsExactly(3);
        // The rest of the first message is credited only after the application handled it.
        call.onData(input(java.util.Arrays.copyOfRange(all, 3, 12)), false);
        assertThat(consumedDuringOnNext).containsExactly(3);
        assertThat(transport.totalConsumed()).isEqualTo(12);
        call.onData(input(java.util.Arrays.copyOfRange(all, 12, all.length)), false);

        assertThat(service.app.events).containsExactly("onNext:first", "onNext:second");
        assertThat(transport.totalConsumed()).isEqualTo(all.length);
    }

    @Test
    void metricsCalledForStartAndComplete() {
        final GrpcServerCall call = call(MethodType.UNARY);
        service.onEndStream = responses -> {
            responses.onNext(text("reply"));
            responses.onComplete();
        };
        call.start();
        call.onData(input(frame("hello")), true);

        assertThat(metrics.events)
                .containsExactly(
                        "callStarted",
                        "messageReceived:" + frame("hello").length,
                        "messageSent:" + frame("reply").length,
                        "callCompleted:" + GrpcStatus.OK);
        assertThat(metrics.labels).allMatch(("grpc/" + SERVICE + "/" + METHOD)::equals);
        assertThat(metrics.nanos).isNotNegative();
    }

    @Test
    void perMethodMaxMessageSizeApplied() {
        final GrpcServerCall call = call(
                MethodType.CLIENT_STREAMING,
                new GrpcServiceOptions("identity", Set.of("identity"), 100, Map.of(METHOD, 200), null));
        call.start();
        assertThat(service.options.maxMessageSizeBytes()).isEqualTo(200);

        call.onData(input(frame("x".repeat(150))), false);
        assertThat(service.app.events).containsExactly("onNext:" + "x".repeat(150));
        assertThat(transport.trailers).isEmpty();

        call.onData(input(frame("y".repeat(250))), false);
        assertThat(trailerStatuses()).containsExactly(GrpcStatus.RESOURCE_EXHAUSTED);
        assertThat(service.app.events).last().isEqualTo("onError:" + GrpcStatus.RESOURCE_EXHAUSTED);
    }

    @Test
    void deadlineAfterHalfCloseOnlyCancelsSubscription() {
        headers.put("grpc-timeout", "1S");
        final GrpcServerCall call = call(MethodType.SERVER_STREAMING);
        call.start();
        final RecordingSubscription subscription = new RecordingSubscription();
        service.responses.onSubscribe(subscription);
        call.onData(input(frame("req")), true);

        scheduler.fire();

        assertThat(trailerStatuses()).containsExactly(GrpcStatus.DEADLINE_EXCEEDED);
        assertThat(subscription.cancelled.get()).isEqualTo(1);
        assertThat(service.app.events).containsExactly("onNext:req", "end");
    }

    @Test
    void cancelAfterSuccessfulCompletionDoesNotNotifyTheApp() {
        final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
        call.start();
        final RecordingSubscription subscription = new RecordingSubscription();
        service.responses.onSubscribe(subscription);
        service.responses.onComplete();

        call.onCancel(GrpcStatus.CANCELLED);

        assertThat(service.app.events).isEmpty();
        assertThat(subscription.cancelled.get()).isZero();
        assertThat(trailerStatuses()).containsExactly(GrpcStatus.OK);
        assertThat(metrics.events.stream().filter(e -> e.startsWith("callCompleted:")))
                .containsExactly("callCompleted:" + GrpcStatus.OK);
    }

    @Test
    void defaultOptionsAcceptZstd() {
        assertThat(GrpcServiceOptions.DEFAULT.acceptEncodings()).contains("zstd", "gzip", "identity");
        assertThat(GrpcServiceOptions.DEFAULT.acceptEncodingHeader()).contains("zstd");
    }

    @Test
    void acceptEncodingHeaderIsPrebuiltAndOrdered() {
        final Set<String> encodings = new LinkedHashSet<>(List.of("gzip", "identity"));
        final GrpcServiceOptions options = new GrpcServiceOptions("identity", encodings, 10, Map.of(), null);
        assertThat(options.acceptEncodingHeader()).isEqualTo("gzip,identity");
        assertThat(options.acceptEncodingHeader()).isSameAs(options.acceptEncodingHeader());
        assertThat(new GrpcServiceOptions("identity", Set.of(), 10, Map.of(), null).acceptEncodingHeader())
                .isEqualTo("identity");
    }

    @Test
    void compressedResponsesAreSentAsCompressedPayloads() {
        headers.put("grpc-accept-encoding", "gzip");
        final GrpcServerCall call =
                call(MethodType.BIDI_STREAMING, new GrpcServiceOptions("gzip", Set.of("gzip"), 1000, Map.of(), null));
        call.start();
        service.responses.onNext(text("reply"));

        assertThat(transport.events.getFirst()).isEqualTo("headers:application/grpc,gzip,gzip");
        assertThat(transport.compressedFlags).containsExactly(true);
        assertThat(GrpcCompression.getDecompressor("gzip").decompress(transport.messages.getFirst()))
                .isEqualTo(text("reply"));
    }

    static Stream<Arguments> failingRequests() {
        final byte[] partial = java.util.Arrays.copyOf(frame("hello"), 7);
        return Stream.of(
                Arguments.of("second unary request", List.of(concat(frame("one"), frame("two"))), true),
                Arguments.of("second request in a later chunk", List.of(frame("one"), frame("two")), true),
                Arguments.of("truncated", List.of(partial), true),
                Arguments.of(
                        "truncated over chunks",
                        List.of(java.util.Arrays.copyOf(partial, 3), new byte[] {0, 0, 0, 0}),
                        true),
                Arguments.of("bad compression flag", List.of(GrpcFramer.frame(2, text("x"))), false),
                Arguments.of(
                        "compressed with identity encoding",
                        List.of(concat(GrpcFramer.frame(GrpcFramer.COMPRESSED_FLAG, text("zz")), frame("tail"))),
                        false),
                Arguments.of("oversize", List.of(frame("x".repeat(2000))), false),
                Arguments.of("data after failure", List.of(GrpcFramer.frame(2, text("x")), frame("late")), true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("failingRequests")
    void everyDeliveredByteIsCreditedOnErrorPaths(
            final String name, final List<byte[]> chunks, final boolean endOfStream) {
        final GrpcServerCall call = call(MethodType.UNARY);
        call.start();
        int delivered = 0;
        for (int i = 0; i < chunks.size(); i++) {
            final byte[] chunk = chunks.get(i);
            delivered += chunk.length;
            call.onData(input(chunk), endOfStream && i == chunks.size() - 1);
        }

        assertThat(call.isCompleted()).isTrue();
        assertThat(transport.trailers).hasSize(1);
        assertThat(transport.totalConsumed()).isEqualTo(delivered);
    }

    @Test
    void partialMessageIsCreditedWhenDataArrivesAfterCompletion() {
        final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
        call.start();
        final byte[] partial = java.util.Arrays.copyOf(frame("hello"), 7);
        call.onData(input(partial), false);
        service.responses.onComplete();
        call.onData(input(frame("late")), false);

        assertThat(transport.totalConsumed()).isEqualTo(partial.length + frame("late").length);
    }

    @Test
    void blockedWriterDoesNotBlockTerminalPaths() throws Exception {
        headers.put("grpc-timeout", "1S");
        final GrpcServerCall call = call(MethodType.BIDI_STREAMING);
        call.start();
        final CountDownLatch gate = new CountDownLatch(1);
        transport.writableGate = gate;
        final Thread writer = Thread.ofPlatform().start(() -> service.responses.onNext(text("reply")));
        try {
            assertThat(transport.awaitingWritable.await(5, TimeUnit.SECONDS)).isTrue();

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                call.onData(input(GrpcFramer.frame(2, text("x"))), false);
                scheduler.fire();
            });

            assertThat(trailerStatuses()).containsExactly(GrpcStatus.UNIMPLEMENTED);
        } finally {
            gate.countDown();
            writer.join(5000);
        }
        assertThat(writer.isAlive()).isFalse();
        assertThat(transport.messages).isEmpty();
        assertThat(transport.trailers).hasSize(1);
    }

    @Test
    void offloadRunsOpenAndMessagesOnTheExecutorInOrder() throws Exception {
        final ExecutorService offload = Executors.newSingleThreadExecutor(r -> new Thread(r, "offload"));
        try {
            transport = new FakeServerStreamTransport(offload);
            final GrpcServerCall call = call(MethodType.CLIENT_STREAMING);
            final List<Integer> creditsSeenInOnNext = new CopyOnWriteArrayList<>();
            service.onNext = () -> creditsSeenInOnNext.add(transport.consumed.size());
            service.onEndStream = responses -> responses.onComplete();
            call.start();
            call.onData(input(frame("a")), false);
            call.onData(input(frame("bb")), true);
            offload.submit(() -> {}).get(5, TimeUnit.SECONDS);

            assertThat(service.threads)
                    .containsExactly("open:offload", "onNext:offload", "onNext:offload", "end:offload");
            assertThat(service.app.events).containsExactly("onNext:a", "onNext:bb", "end");
            assertThat(creditsSeenInOnNext).containsExactly(0, 1);
            assertThat(transport.consumed).containsExactly(frame("a").length, frame("bb").length);
            assertThat(transport.consumedThreads).containsOnly("offload");
            assertThat(trailerStatuses()).containsExactly(GrpcStatus.OK);
        } finally {
            offload.shutdownNow();
        }
    }

    @Test
    void offloadDeadlineDuringOpenIsDeliveredAfterOpenReturns() throws Exception {
        headers.put("grpc-timeout", "1S");
        final ExecutorService offload = Executors.newSingleThreadExecutor(r -> new Thread(r, "offload"));
        try {
            transport = new FakeServerStreamTransport(offload);
            final CountDownLatch inOpen = new CountDownLatch(1);
            final CountDownLatch releaseOpen = new CountDownLatch(1);
            service.duringOpen = () -> {
                inOpen.countDown();
                try {
                    assertThat(releaseOpen.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            final GrpcServerCall call = call(MethodType.UNARY);
            call.start();
            assertThat(inOpen.await(5, TimeUnit.SECONDS)).isTrue();

            scheduler.fire();
            assertThat(trailerStatuses()).containsExactly(GrpcStatus.DEADLINE_EXCEEDED);
            assertThat(service.app.events).isEmpty();

            releaseOpen.countDown();
            offload.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertThat(service.app.events).containsExactly("onError:" + GrpcStatus.DEADLINE_EXCEEDED);
            assertThat(service.threads).containsExactly("open:offload", "onError:offload");
            assertThat(call.isCompleted()).isTrue();
        } finally {
            offload.shutdownNow();
        }
    }

    @Test
    void metadataNotBuiltUnlessRequested() {
        headers.put("x-custom", "v");
        headers.put("grpc-timeout", "1S");
        final GrpcServerCall call = call(MethodType.UNARY);
        service.onEndStream = responses -> responses.onComplete();
        call.start();
        call.onData(input(frame("hello")), true);
        assertThat(headers.forEachCount.get()).isZero();

        final Map<String, String> metadata = service.options.metadata();
        assertThat(metadata.get("x-custom")).isEqualTo("v");
        assertThat(metadata).doesNotContainKey("grpc-timeout");
        assertThat(metadata.size()).isEqualTo(2); // content-type and x-custom
        assertThat(headers.forEachCount.get()).isEqualTo(1);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Helpers

    private GrpcServerCall call(final MethodType type) {
        return call(type, OPTIONS);
    }

    private GrpcServerCall call(final MethodType type, final GrpcServiceOptions options) {
        service.type = type;
        final ServiceInterface.Method method = service.methods().getFirst();
        final GrpcRouter.Route route = new GrpcRouter.Route(service, method, options, SERVICE, METHOD);
        return new GrpcServerCall(
                route, headers, "grpc", "localhost", null, Optional.empty(), transport, scheduler, metrics);
    }

    /** Run an action, capturing what GrpcServerCall logs instead of printing it. */
    private static List<LogRecord> captureLogs(final Runnable action) {
        final Logger logger = Logger.getLogger(GrpcServerCall.class.getName());
        final List<LogRecord> records = new CopyOnWriteArrayList<>();
        final Handler handler = new Handler() {
            @Override
            public void publish(final LogRecord logRecord) {
                records.add(logRecord);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        final boolean useParent = logger.getUseParentHandlers();
        logger.setUseParentHandlers(false);
        logger.addHandler(handler);
        try {
            action.run();
        } finally {
            logger.removeHandler(handler);
            logger.setUseParentHandlers(useParent);
        }
        return records;
    }

    private List<GrpcStatus> trailerStatuses() {
        return transport.trailers.stream()
                .map(FakeServerStreamTransport.Trailers::status)
                .toList();
    }

    private static Bytes text(final String s) {
        return Bytes.wrap(s.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] frame(final String s) {
        return GrpcFramer.frame(GrpcFramer.UNCOMPRESSED_FLAG, text(s));
    }

    private static byte[] concat(final byte[] a, final byte[] b) {
        final byte[] result = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }

    private static GrpcDeframer.Input input(final byte[] data) {
        return new GrpcDeframer.Input() {
            private int position;

            @Override
            public int available() {
                return data.length - position;
            }

            @Override
            public int read() {
                return data[position++] & 0xFF;
            }

            @Override
            public void read(final byte[] dst, final int offset, final int length) {
                System.arraycopy(data, position, dst, offset, length);
                position += length;
            }
        };
    }

    /** Request headers backed by a map, counting full iterations. */
    private static final class FakeHeaders implements GrpcRequestHeaders {
        private final Map<String, String> map = new LinkedHashMap<>();
        final AtomicInteger forEachCount = new AtomicInteger();

        void put(final String name, final String value) {
            map.put(name, value);
        }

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
            forEachCount.incrementAndGet();
            map.forEach(action);
        }
    }

    /** A scheduler that only runs its task when the test fires it. */
    private static final class FakeScheduler implements DeadlineScheduler {
        volatile long delayNanos = -1;
        volatile Runnable task;
        volatile boolean cancelled;

        @Override
        public Cancellable schedule(final long delayNanos, final Runnable task) {
            this.delayNanos = delayNanos;
            this.task = task;
            return () -> cancelled = true;
        }

        void fire() {
            task.run();
        }
    }

    private static final class RecordingSubscription implements Flow.Subscription {
        final java.util.concurrent.atomic.AtomicLong requested = new java.util.concurrent.atomic.AtomicLong();
        final AtomicInteger cancelled = new AtomicInteger();

        @Override
        public void request(final long n) {
            requested.addAndGet(n);
        }

        @Override
        public void cancel() {
            cancelled.incrementAndGet();
        }
    }

    private static final class RecordingMetrics implements GrpcMetrics {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<String> labels = new CopyOnWriteArrayList<>();
        volatile long nanos = -1;

        private void record(final String transport, final String service, final String method, final String event) {
            labels.add(transport + "/" + service + "/" + method);
            events.add(event);
        }

        @Override
        public void callStarted(final String transport, final String service, final String method) {
            record(transport, service, method, "callStarted");
        }

        @Override
        public void callRejected(
                final String transport, final String service, final String method, final RejectReason reason) {
            record(transport, service, method, "callRejected:" + reason);
        }

        @Override
        public void callCompleted(
                final String transport,
                final String service,
                final String method,
                final GrpcStatus status,
                final long nanos) {
            this.nanos = nanos;
            record(transport, service, method, "callCompleted:" + status);
        }

        @Override
        public void messageReceived(final String transport, final String service, final String method, final int b) {
            record(transport, service, method, "messageReceived:" + b);
        }

        @Override
        public void messageSent(final String transport, final String service, final String method, final int b) {
            record(transport, service, method, "messageSent:" + b);
        }

        @Override
        public void deadlineExceeded(final String transport, final String service, final String method) {
            record(transport, service, method, "deadlineExceeded");
        }
    }

    /** The application's request pipeline, recording what it receives. */
    private static final class AppPipeline implements Pipeline<Bytes> {
        final List<String> events = new CopyOnWriteArrayList<>();
        private final TestService service;

        AppPipeline(final TestService service) {
            this.service = service;
        }

        @Override
        public void onSubscribe(final Flow.Subscription subscription) {}

        @Override
        public void onNext(final Bytes item) {
            service.threads.add("onNext:" + Thread.currentThread().getName());
            events.add("onNext:" + item.asUtf8String());
            service.onNext.run();
        }

        @Override
        public void clientEndStreamReceived() {
            service.threads.add("end:" + Thread.currentThread().getName());
            events.add("end");
            service.onEndStream.accept(service.responses);
        }

        @Override
        public void onError(final Throwable throwable) {
            service.threads.add("onError:" + Thread.currentThread().getName());
            events.add("onError:" + ((GrpcException) throwable).status());
        }

        @Override
        public void onComplete() {
            events.add("onComplete");
        }
    }

    /** A service with a single method whose type is set by the test. */
    private static final class TestService implements ServiceInterface {
        volatile MethodType type = MethodType.UNARY;
        volatile RuntimeException openFailure;
        volatile Runnable duringOpen = () -> {};
        volatile Runnable onNext = () -> {};
        volatile java.util.function.Consumer<Pipeline<? super Bytes>> onEndStream = responses -> {};
        final AtomicInteger openCount = new AtomicInteger();
        final List<String> threads = new CopyOnWriteArrayList<>();
        volatile AppPipeline app = new AppPipeline(this);
        volatile RequestOptions options;
        volatile Pipeline<? super Bytes> responses;

        @Override
        public String serviceName() {
            return "Svc";
        }

        @Override
        public String fullName() {
            return SERVICE;
        }

        @Override
        public List<Method> methods() {
            final MethodType methodType = type;
            return List.of(new Method() {
                @Override
                public String name() {
                    return METHOD;
                }

                @Override
                public MethodType type() {
                    return methodType;
                }
            });
        }

        @Override
        public Pipeline<? super Bytes> open(
                final Method method, final RequestOptions opts, final Pipeline<? super Bytes> responses) {
            openCount.incrementAndGet();
            threads.add("open:" + Thread.currentThread().getName());
            this.options = opts;
            this.responses = responses;
            this.app = new AppPipeline(this);
            if (openFailure != null) {
                throw openFailure;
            }
            duringOpen.run();
            return app;
        }
    }
}
