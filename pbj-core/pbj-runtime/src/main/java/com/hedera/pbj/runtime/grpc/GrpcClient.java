// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.runtime.grpc;

import com.hedera.pbj.runtime.Codec;
import edu.umd.cs.findbugs.annotations.Nullable;
import java.time.Duration;
import java.util.Map;

/**
 * An interface for GRPC client.
 * <p>
 * It's capable of creating GrpcCall objects that applications can use to send requests to a GRPC service
 * and receive replies from the service through the supplied Pipeline instance.
 */
public interface GrpcClient extends AutoCloseable {
    /**
     * Create a new GRPC call.
     *
     * @param <RequestT> request type
     * @param <ReplyT> reply type
     * @param fullMethodName a full GRPC method name that includes the fully-qualified service name and the method name
     * @param requestCodec a PBJ codec for requests
     * @param replyCodec a PBJ codec for replies
     * @param pipeline a pipeline for receiving replies
     * @param metadata metadata to be sent to the service
     */
    <RequestT, ReplyT> GrpcCall<RequestT, ReplyT> createCall(
            String fullMethodName,
            Codec<RequestT> requestCodec,
            Codec<ReplyT> replyCodec,
            Pipeline<ReplyT> pipeline,
            Map<String, String> metadata);

    /**
     * Create a new GRPC call with an optional deadline.
     * <p>
     * When a deadline is given, implementations send it to the service in the {@code grpc-timeout} header and fail
     * the call locally with {@code DEADLINE_EXCEEDED} if it elapses.
     * <p>
     * The default implementation delegates to the five-argument method when {@code deadline} is {@code null}, and
     * otherwise throws {@link UnsupportedOperationException}.
     *
     * @param <RequestT> request type
     * @param <ReplyT> reply type
     * @param fullMethodName a full GRPC method name that includes the fully-qualified service name and the method name
     * @param requestCodec a PBJ codec for requests
     * @param replyCodec a PBJ codec for replies
     * @param pipeline a pipeline for receiving replies
     * @param metadata metadata to be sent to the service
     * @param deadline the call deadline, or null for no deadline
     * @throws UnsupportedOperationException if a deadline is given and the implementation does not support deadlines
     */
    default <RequestT, ReplyT> GrpcCall<RequestT, ReplyT> createCall(
            String fullMethodName,
            Codec<RequestT> requestCodec,
            Codec<ReplyT> replyCodec,
            Pipeline<ReplyT> pipeline,
            Map<String, String> metadata,
            @Nullable Duration deadline) {
        if (deadline == null) {
            return createCall(fullMethodName, requestCodec, replyCodec, pipeline, metadata);
        }
        throw new UnsupportedOperationException("Call deadlines are not supported by this GrpcClient implementation");
    }

    /**
     * Closes this GrpcClient instance releasing all resources, such as open network connections etc.
     */
    void close();
}
