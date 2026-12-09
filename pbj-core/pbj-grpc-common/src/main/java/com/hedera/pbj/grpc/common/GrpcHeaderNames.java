// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common;

/** Lower-case names of the HTTP headers used by the gRPC protocol, shared by all transports. */
public final class GrpcHeaderNames {
    /** The compression used for request or response messages. */
    public static final String GRPC_ENCODING = "grpc-encoding";

    /** The compression algorithms the sender is willing to receive. */
    public static final String GRPC_ACCEPT_ENCODING = "grpc-accept-encoding";

    /** The call timeout sent by a client. */
    public static final String GRPC_TIMEOUT = "grpc-timeout";

    /** The gRPC status code trailer. */
    public static final String GRPC_STATUS = "grpc-status";

    /** The gRPC status message trailer. */
    public static final String GRPC_MESSAGE = "grpc-message";

    /** The HTTP content type. */
    public static final String CONTENT_TYPE = "content-type";

    /** The HTTP transfer-encoding capabilities header, must be "trailers" for gRPC. */
    public static final String TE = "te";

    /** The user agent header. */
    public static final String USER_AGENT = "user-agent";

    private GrpcHeaderNames() {}
}
