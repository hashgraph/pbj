// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.netty;

import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.Pipeline;
import greeter.HelloReply;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** A reply pipeline that records what it receives, the order of events, and the threads they ran on. */
final class Replies implements Pipeline<HelloReply> {
    final List<String> messages = new CopyOnWriteArrayList<>();
    final List<String> events = new CopyOnWriteArrayList<>();
    final List<String> threads = new CopyOnWriteArrayList<>();
    final CompletableFuture<Void> done = new CompletableFuture<>();
    final CompletableFuture<Void> firstReply = new CompletableFuture<>();

    @Override
    public void onSubscribe(final Flow.Subscription subscription) {
        events.add("onSubscribe");
    }

    @Override
    public void onNext(final HelloReply item) {
        threads.add(Thread.currentThread().getName());
        messages.add(item.getMessage());
        events.add("onNext");
        firstReply.complete(null);
    }

    @Override
    public void clientEndStreamReceived() {
        threads.add(Thread.currentThread().getName());
        events.add("clientEndStreamReceived");
    }

    @Override
    public void onError(final Throwable throwable) {
        threads.add(Thread.currentThread().getName());
        events.add("onError");
        done.completeExceptionally(throwable);
    }

    @Override
    public void onComplete() {
        threads.add(Thread.currentThread().getName());
        events.add("onComplete");
        done.complete(null);
    }

    /** Wait for the call to complete successfully, and return the reply messages. */
    List<String> awaitSuccess() throws Exception {
        done.get(10, TimeUnit.SECONDS);
        return messages;
    }

    /** Wait for the call to fail, and return its error, which must be a {@link GrpcException}. */
    GrpcException awaitError() throws InterruptedException, TimeoutException {
        try {
            done.get(10, TimeUnit.SECONDS);
        } catch (final ExecutionException e) {
            if (e.getCause() instanceof final GrpcException grpcException) {
                return grpcException;
            }
            throw new AssertionError("Expected a GrpcException", e.getCause());
        }
        throw new AssertionError("Expected the call to fail, but it completed with " + messages);
    }
}
