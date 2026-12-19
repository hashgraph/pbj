// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GrpcRouterTest {
    private static final GrpcServiceOptions CUSTOM =
            new GrpcServiceOptions("gzip", Set.of("gzip"), 42, Map.of(), GrpcServiceOptions.DIRECT_EXECUTOR);

    private final ServiceInterface greeter = service("pkg.Greeter", "SayHello", "Get");
    private final ServiceInterface store = service("pkg.Store", "Get");
    private final GrpcRouter router =
            GrpcRouter.builder().service(greeter).service(store, CUSTOM).build();

    @Test
    void lookupHit() {
        final GrpcRouter.Route route = router.lookup("/pkg.Greeter/SayHello");
        assertThat(route).isNotNull();
        assertThat(route.service()).isSameAs(greeter);
        assertThat(route.method().name()).isEqualTo("SayHello");
        assertThat(route.serviceName()).isEqualTo("pkg.Greeter");
        assertThat(route.methodName()).isEqualTo("SayHello");
        assertThat(route.options()).isSameAs(GrpcServiceOptions.DEFAULT);
    }

    @Test
    void lookupHitWithNonStringCharSequence() {
        final GrpcRouter.Route route = router.lookup(new StringBuilder("/pkg.Greeter/SayHello"));
        assertThat(route).isSameAs(router.lookup("/pkg.Greeter/SayHello"));
    }

    @Test
    void lookupMiss() {
        assertThat(router.lookup("/pkg.Greeter/Unknown")).isNull();
        assertThat(router.lookup("/pkg.Other/Get")).isNull();
        assertThat(router.lookup(new StringBuilder("/pkg.Greeter/Unknown"))).isNull();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "/",
                "//",
                "pkg.Greeter/SayHello",
                "/pkg.Greeter",
                "/pkg.Greeter/",
                "/pkg.Greeter/SayHello/",
                "/pkg.Greeter/SayHello?x=1",
                "/pkg.greeter/sayhello"
            })
    void slashAndMalformedPathsMiss(final String path) {
        assertThat(router.lookup(path)).isNull();
    }

    @Test
    void twoServicesWithTheSameMethodName() {
        final GrpcRouter.Route greeterGet = router.lookup("/pkg.Greeter/Get");
        final GrpcRouter.Route storeGet = router.lookup("/pkg.Store/Get");
        assertThat(greeterGet).isNotNull();
        assertThat(storeGet).isNotNull();
        assertThat(greeterGet.service()).isSameAs(greeter);
        assertThat(storeGet.service()).isSameAs(store);
        assertThat(storeGet.options()).isSameAs(CUSTOM);
    }

    @Test
    void duplicateRoutesAreRejected() {
        final GrpcRouter.Builder builder = GrpcRouter.builder().service(greeter);
        assertThatThrownBy(() -> builder.service(service("pkg.Greeter", "Get")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void manyRoutesAllResolve() {
        final GrpcRouter.Builder builder = GrpcRouter.builder();
        final String[] methods = new String[200];
        Arrays.setAll(methods, i -> "M" + i);
        final ServiceInterface big = service("pkg.Big", methods);
        builder.service(big);
        final GrpcRouter bigRouter = builder.build();
        for (final String m : methods) {
            assertThat(bigRouter.lookup("/pkg.Big/" + m)).isNotNull();
            assertThat(bigRouter.lookup("/pkg.Big/" + m).methodName()).isEqualTo(m);
        }
    }

    private static ServiceInterface service(final String fullName, final String... methodNames) {
        final List<ServiceInterface.Method> methods = Arrays.stream(methodNames)
                .map(name -> (ServiceInterface.Method) () -> name)
                .toList();
        return new ServiceInterface() {
            @Override
            public String serviceName() {
                return fullName.substring(fullName.lastIndexOf('.') + 1);
            }

            @Override
            public String fullName() {
                return fullName;
            }

            @Override
            public List<Method> methods() {
                return methods;
            }

            @Override
            public Pipeline<? super Bytes> open(
                    final Method method, final RequestOptions opts, final Pipeline<? super Bytes> responses) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
