// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

/**
 * A request pipeline for tests that records what the server delivers, with a response subscription that records
 * cancellation.
 */
class TestPipeline implements Pipeline<Bytes> {
    final CompletableFuture<Throwable> error = new CompletableFuture<>();
    final CompletableFuture<Void> endOfStream = new CompletableFuture<>();
    final CountDownLatch subscriptionCancelled = new CountDownLatch(1);
    private final Consumer<Bytes> onNext;
    private final Runnable onEnd;

    TestPipeline(final Consumer<Bytes> onNext, final Runnable onEnd) {
        this.onNext = onNext;
        this.onEnd = onEnd;
    }

    /** A subscription to hand to the response pipeline that counts down {@link #subscriptionCancelled}. */
    Flow.Subscription subscription() {
        return new Flow.Subscription() {
            @Override
            public void request(final long n) {}

            @Override
            public void cancel() {
                subscriptionCancelled.countDown();
            }
        };
    }

    @Override
    public void onSubscribe(final Flow.Subscription subscription) {}

    @Override
    public void onNext(final Bytes item) {
        onNext.accept(item);
    }

    @Override
    public void onError(final Throwable throwable) {
        error.complete(throwable);
    }

    @Override
    public void clientEndStreamReceived() {
        endOfStream.complete(null);
        onEnd.run();
    }

    @Override
    public void onComplete() {}
}
