// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;

/**
 * The transport-facing side of one server call, as a transport drives it: a native gRPC {@link GrpcServerCall} or a
 * {@link GrpcWebServerCall}. {@link #start()} and {@link #onData} are called by the transport, one at a time, in order;
 * {@link #claimCancel} from any thread once the call has started.
 */
public interface ServerStreamCall {
    /** Start the call, once the transport has routed its request. */
    void start();

    /**
     * Handle request body bytes.
     *
     * @param data the bytes
     * @param endOfStream whether the client has finished sending
     */
    void onData(@NonNull GrpcDeframer.Input data, boolean endOfStream);

    /**
     * The stream is gone. End the call as cancelled at once, without running application code, and return what tells
     * the application, to run once on the call's callback executor.
     *
     * @param status the status to report, normally {@link GrpcStatus#CANCELLED}
     * @return the application notification, or null if the call had already ended
     */
    @Nullable
    Runnable claimCancel(@NonNull GrpcStatus status);
}
