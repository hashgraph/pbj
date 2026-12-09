// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.client;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A {@link ClientStreamTransport} that records every call. Callbacks run on the calling thread unless an executor is
 * given.
 */
final class FakeClientStreamTransport implements ClientStreamTransport {
    /** The arguments of a {@link #sendMessage} call. */
    record Message(Bytes payload, boolean compressed, boolean endOfStream) {}

    /** Every send, in order, as a short description. */
    final List<String> events = new CopyOnWriteArrayList<>();

    final List<Map.Entry<String, String>> headers = new CopyOnWriteArrayList<>();
    final List<Message> messages = new CopyOnWriteArrayList<>();
    final List<Integer> consumed = new CopyOnWriteArrayList<>();
    final List<Bytes> received = new CopyOnWriteArrayList<>();
    final AtomicInteger cancels = new AtomicInteger();
    final AtomicInteger awaitWritableCalls = new AtomicInteger();

    private final Executor executor;

    FakeClientStreamTransport() {
        this(Runnable::run);
    }

    FakeClientStreamTransport(final Executor executor) {
        this.executor = executor;
    }

    @Override
    public void sendHeaders(final Iterable<Map.Entry<String, String>> requestHeaders) {
        requestHeaders.forEach(headers::add);
        events.add("headers");
    }

    @Override
    public void awaitWritable() {
        awaitWritableCalls.incrementAndGet();
    }

    @Override
    public void sendMessage(final Bytes payload, final boolean compressed, final boolean endOfStream) {
        messages.add(new Message(payload, compressed, endOfStream));
        events.add("message" + (endOfStream ? ":eos" : ""));
    }

    @Override
    public void halfClose() {
        events.add("halfClose");
    }

    @Override
    public void cancel() {
        cancels.incrementAndGet();
        events.add("cancel");
    }

    @Override
    public Executor callbackExecutor() {
        return executor;
    }

    @Override
    public void messageConsumed(final int wireBytes) {
        consumed.add(wireBytes);
    }

    @Override
    public void messageReceived(final Bytes wirePayload) {
        received.add(wirePayload);
    }

    String header(final String name) {
        return headers.stream()
                .filter(e -> e.getKey().equals(name))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null);
    }

    int totalConsumed() {
        return consumed.stream().mapToInt(Integer::intValue).sum();
    }
}
