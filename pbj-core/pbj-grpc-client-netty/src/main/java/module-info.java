// SPDX-License-Identifier: Apache-2.0
/** A gRPC client for PBJ services built directly on Netty. */
module com.hedera.pbj.grpc.client.netty {
    requires transitive com.hedera.pbj.runtime;
    requires transitive io.netty.buffer;
    requires transitive io.netty.transport;
    requires com.hedera.pbj.grpc.common;
    requires io.netty.codec.http2;
    requires io.netty.codec.http;
    requires io.netty.codec;
    requires io.netty.common;
    requires io.netty.handler;
    requires static transitive com.github.spotbugs.annotations;
    requires static io.netty.transport.classes.epoll;
    requires static io.netty.transport.classes.io_uring;
    requires static io.netty.transport.classes.kqueue;

    exports com.hedera.pbj.grpc.client.netty;
}
