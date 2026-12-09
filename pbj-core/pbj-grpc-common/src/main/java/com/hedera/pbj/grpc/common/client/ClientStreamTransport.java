// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.client;

import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * The transport side of one client stream, implemented by each client transport and driven by {@link GrpcClientCall}.
 *
 * <p>{@link GrpcClientCall} calls {@link #sendHeaders} once, first. After that it calls {@link #sendMessage} and
 * {@link #halfClose} in order, never concurrently with each other, from application threads. These send methods must
 * not block: they write or enqueue, and the transport keeps their order. Backpressure is applied separately by
 * {@link #awaitWritable()}, which the call invokes before {@link #sendMessage} holding no lock.
 *
 * <p>{@link #cancel()} is called at most once, from any thread, and may run concurrently with a send. Once cancelled,
 * the transport must drop later sends rather than write them on the reset stream. {@link #cancel()} may also be called
 * before {@link #sendHeaders}, or concurrently with it, if the application cancels while the call starts.
 *
 * <p>Known exception: the Helidon client's {@link #sendMessage} blocks in Helidon's writer while the server's
 * flow-control window is full, and {@link GrpcClientCall} holds its send lock meanwhile. Only other senders of the same
 * call wait on that lock; {@link #cancel()} and reply delivery do not.
 */
public interface ClientStreamTransport {
    /**
     * Send the request headers. Must not block. The headers include the pseudo-headers {@code :method},
     * {@code :path} and, if configured, {@code :authority}, followed by {@code te}, {@code content-type},
     * {@code grpc-encoding}, {@code grpc-accept-encoding}, {@code grpc-timeout} if the call has a deadline, and the
     * application metadata. Names are lower-case. The transport adds {@code :scheme} and any headers of its own, such
     * as {@code user-agent}.
     *
     * @param headers the request headers, in order
     */
    void sendHeaders(Iterable<Map.Entry<String, String>> headers);

    /**
     * Wait until the stream can accept more request data, for backpressure. Called on the application thread before
     * {@link #sendMessage}, holding no lock. May block on other threads, for example until the stream is writable or
     * a write timeout fails it. Must return immediately when called on the transport's own thread, such as a Netty
     * event loop.
     */
    void awaitWritable();

    /**
     * Send one request message. Must not block. The transport writes the 5-byte gRPC prefix (compression flag and
     * length) followed by the payload into its own buffer, so the payload is copied once.
     *
     * @param payload the message payload, already compressed if {@code compressed} is true
     * @param compressed whether the payload is compressed with the request {@code grpc-encoding}
     * @param endOfStream whether this is the last request message, so the stream is half-closed with it
     */
    void sendMessage(Bytes payload, boolean compressed, boolean endOfStream);

    /** Half-close the stream: the client sends no more messages. Must not block. */
    void halfClose();

    /**
     * Reset the stream with RST_STREAM CANCELLED. Must not block. Called at most once, from any thread, including
     * while a send is in progress on another thread.
     */
    void cancel();

    /**
     * The executor that runs this call's reply callbacks. It must run the tasks of one call one at a time, in order.
     * Return an executor that runs tasks directly, such as {@code Runnable::run}, to deliver replies on the thread
     * that calls {@link GrpcClientCall#onData}.
     *
     * @return the executor for reply callbacks
     */
    Executor callbackExecutor();

    /**
     * Return inbound flow-control credit. Called once the application has handled a reply message, for the bytes of a
     * partial reply while no whole reply waits (see {@link com.hedera.pbj.grpc.common.InboundCredit}), and for bytes
     * the call discards: data arriving after the call ended, and the bytes of a reply that failed. May be called from
     * any thread. Held bytes of a partial reply left when the call ends abruptly, by cancel, deadline or a transport
     * error, are not credited; the stream is gone by then.
     *
     * @param wireBytes the number of bytes handled, including message prefixes
     */
    void messageConsumed(int wireBytes);

    /**
     * Inspect each reply message as it arrived on the wire, before decompression. Called on the thread that calls
     * {@link GrpcClientCall#onData}. Does nothing by default.
     *
     * @param wirePayload the message payload without its 5-byte prefix, possibly compressed
     */
    default void messageReceived(Bytes wirePayload) {}
}
