// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.pbj.grpc.common.metrics.GrpcMetrics;
import com.hedera.pbj.grpc.common.server.GrpcRouter;
import com.hedera.pbj.grpc.common.server.GrpcServiceOptions;
import com.hedera.pbj.grpc.netty.internal.HttpRouteTable;
import com.hedera.pbj.grpc.netty.internal.ListenerContext;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import io.netty.buffer.ByteBufAllocator;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/** Tests configuration defaults, validation and callback executor resolution. */
class PbjNettyServerConfigTest {
    private static final InetSocketAddress ADDRESS = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);

    @Test
    void http2Defaults() {
        final Http2Settings settings = Http2Settings.DEFAULT;
        assertThat(settings.initialWindowSize()).isEqualTo(1024 * 1024);
        assertThat(settings.connectionWindowSize()).isEqualTo(1024 * 1024);
        assertThat(settings.maxFrameSize()).isEqualTo(16384);
        assertThat(settings.maxHeaderListSize()).isEqualTo(8192);
        assertThat(settings.maxConcurrentStreams()).isEqualTo(Integer.MAX_VALUE);
        assertThat(settings.maxRstFramesPerWindow()).isEqualTo(200);
        assertThat(settings.rstWindow()).isEqualTo(Duration.ofSeconds(30));
        assertThat(settings.maxConsecutiveEmptyDataFrames()).isEqualTo(2);
        assertThatThrownBy(() -> Http2Settings.builder().maxFrameSize(1000).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Http2Settings.builder().maxConcurrentStreams(0).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void socketDefaults() {
        final SocketSettings settings = SocketSettings.DEFAULT;
        assertThat(settings.backlog()).isEqualTo(1024);
        assertThat(settings.tcpNoDelay()).isTrue();
        assertThat(settings.keepAlive()).isTrue();
        assertThat(settings.receiveBufferSize()).isZero();
        assertThat(settings.sendBufferSize()).isZero();
        assertThat(settings.maxConnections()).isZero();
        assertThat(settings.writeBufferLowWaterMark()).isEqualTo(32 * 1024);
        assertThat(settings.writeBufferHighWaterMark()).isEqualTo(64 * 1024);
        assertThatThrownBy(() ->
                        SocketSettings.builder().writeBufferWaterMarks(10, 5).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void connectionDefaults() {
        final ConnectionSettings settings = ConnectionSettings.DEFAULT;
        assertThat(settings.keepAliveTime()).isNull();
        assertThat(settings.keepAliveTimeout()).isEqualTo(Duration.ofSeconds(20));
        assertThat(settings.permitKeepAliveTime()).isEqualTo(Duration.ofMinutes(5));
        assertThat(settings.permitKeepAliveWithoutCalls()).isFalse();
        assertThat(settings.maxConnectionAge()).isNull();
        assertThat(settings.maxConnectionAgeGrace()).isNull();
        assertThat(settings.maxConnectionIdle()).isNull();
        assertThat(settings.writeTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(settings.maxPendingOutboundBytesPerStream()).isEqualTo(4 * 1024 * 1024);
        assertThatThrownBy(() -> ConnectionSettings.builder()
                        .keepAliveTime(Duration.ZERO)
                        .build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void listenerRequiresAddressAndBuildsRoutes() {
        assertThatThrownBy(() -> PbjListener.builder("x").build()).isInstanceOf(IllegalStateException.class);
        final GrpcServiceOptions own = new GrpcServiceOptions(
                "identity", Set.of("identity"), 99, Map.of(), GrpcServiceOptions.DIRECT_EXECUTOR);
        final PbjListener listener = PbjListener.builder("x")
                .bind(ADDRESS)
                .service(new TestService("a.Plain"))
                .service(new TestService("a.Own"), own)
                .maxMessageSizeBytes(1234)
                .build();
        final GrpcRouter.Route plain = listener.router().lookup("/a.Plain/Call");
        assertThat(plain).isNotNull();
        assertThat(plain.options().maxMessageSizeBytes()).isEqualTo(1234);
        assertThat(plain.options().executor()).isNull();
        assertThat(listener.router().lookup("/a.Own/Call").options()).isSameAs(own);
        assertThatThrownBy(() -> PbjListener.builder("x")
                        .bind(ADDRESS)
                        .service(new TestService("a.Plain"))
                        .service(new TestService("a.Plain"))
                        .build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void callbackModeResolution() {
        final ExecutorService custom = Executors.newSingleThreadExecutor();
        final PbjListener inherits =
                PbjListener.builder("inherits").bind(ADDRESS).build();
        final PbjListener direct = PbjListener.builder("direct")
                .bind(ADDRESS)
                .callbackMode(CallbackMode.DIRECT)
                .build();
        final PbjListener offload = PbjListener.builder("offload")
                .bind(ADDRESS)
                .callbackMode(CallbackMode.offload(custom))
                .build();
        final PbjNettyServer server = PbjNettyServer.builder()
                .listener(inherits)
                .listener(direct)
                .listener(offload)
                .build();
        server.start();
        try {
            final Executor pool = server.callbackExecutor(inherits);
            assertThat(pool).isNotNull().isNotSameAs(GrpcServiceOptions.DIRECT_EXECUTOR);
            assertThat(server.callbackExecutor(direct)).isSameAs(GrpcServiceOptions.DIRECT_EXECUTOR);
            assertThat(server.callbackExecutor(offload)).isSameAs(custom);
        } finally {
            server.stop(Duration.ofSeconds(1));
            custom.shutdown();
        }

        final PbjNettyServer directServer = PbjNettyServer.builder()
                .callbackMode(CallbackMode.DIRECT)
                .listener(inherits)
                .build();
        assertThat(directServer.callbackExecutor(inherits)).isSameAs(GrpcServiceOptions.DIRECT_EXECUTOR);
    }

    @Test
    void serviceExecutorOverridesListener() {
        final Executor serviceExecutor = Runnable::run;
        final GrpcRouter router = GrpcRouter.builder()
                .service(new TestService("a.Default"))
                .service(
                        new TestService("a.Own"),
                        new GrpcServiceOptions("identity", Set.of(), 10, Map.of(), serviceExecutor))
                .build();
        final Executor listenerExecutor = command -> {};
        final ListenerContext context = new ListenerContext(
                PbjListener.builder("x").bind(ADDRESS).build(),
                router,
                new HttpRouteTable(Map.of()),
                listenerExecutor,
                listenerExecutor,
                GrpcMetrics.NOOP,
                ByteBufAllocator.DEFAULT,
                null);
        assertThat(context.executorFor(router.lookup("/a.Default/Call"))).isSameAs(listenerExecutor);
        assertThat(context.executorFor(router.lookup("/a.Own/Call"))).isSameAs(serviceExecutor);
    }

    @Test
    void serverBuilderValidation() {
        assertThatThrownBy(() -> PbjNettyServer.builder().build()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> PbjNettyServer.builder().offloadPoolMaxThreads(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** A service with one method, "Call", that is never invoked. */
    private record TestService(String fullName) implements ServiceInterface {
        @Override
        public String serviceName() {
            return fullName.substring(fullName.lastIndexOf('.') + 1);
        }

        @Override
        public List<Method> methods() {
            return List.of(() -> "Call");
        }

        @Override
        public Pipeline<? super Bytes> open(
                final Method method, final RequestOptions opts, final Pipeline<? super Bytes> responses) {
            throw new UnsupportedOperationException();
        }
    }
}
