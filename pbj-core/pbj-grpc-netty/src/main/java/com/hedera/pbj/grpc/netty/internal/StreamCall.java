// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static java.util.Objects.requireNonNull;

import com.hedera.pbj.grpc.common.GrpcDeframer;
import com.hedera.pbj.grpc.common.server.GrpcServerCall;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.Nullable;

/**
 * The call a server stream drives: a native gRPC {@link GrpcServerCall}, or a {@link GrpcWebCall}. The transport
 * calls {@link #start()} and {@link #onData} on its own thread, in order, and {@link #claimCancel} once the stream is
 * gone.
 */
interface StreamCall {
    /** Validate the request and open the call on the service. */
    void start();

    /**
     * Handle request body bytes.
     *
     * @param data the bytes
     * @param endOfStream whether the client has finished sending
     */
    void onData(@NonNull GrpcDeframer.Input data, boolean endOfStream);

    /**
     * The stream is gone: reset by the client, its connection closed, or finished. Ends the call as cancelled if it
     * has not completed, without running application code.
     *
     * @param status the status to report, normally {@link GrpcStatus#CANCELLED}
     * @return the application notification to run once, on the call's callback executor, or null if there is none
     */
    @Nullable
    Runnable claimCancel(@NonNull GrpcStatus status);

    /**
     * Adapt a native gRPC call.
     *
     * @param call the call
     * @return the adapter
     */
    @NonNull
    static StreamCall of(@NonNull final GrpcServerCall call) {
        requireNonNull(call);
        return new StreamCall() {
            @Override
            public void start() {
                call.start();
            }

            @Override
            public void onData(@NonNull final GrpcDeframer.Input data, final boolean endOfStream) {
                call.onData(data, endOfStream);
            }

            @Nullable
            @Override
            public Runnable claimCancel(@NonNull final GrpcStatus status) {
                return call.claimCancel(status);
            }
        };
    }
}
