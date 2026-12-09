// SPDX-License-Identifier: Apache-2.0
plugins {
    id("org.hiero.gradle.module.library")
    id("org.hiero.gradle.feature.protobuf") // protobuf plugin is only used for tests
}

description = "A PBJ gRPC client built directly on Netty"

testModuleInfo {
    requires("com.google.common")
    requires("com.google.protobuf")
    requires("com.google.protobuf.util")
    requires("com.hedera.pbj.grpc.helidon")
    requires("com.hedera.pbj.grpc.netty")
    requires("io.grpc")
    requires("io.grpc.netty")
    requires("io.grpc.protobuf")
    requires("io.grpc.stub")
    requires("io.helidon.common")
    requires("io.helidon.webserver")
    requires("org.assertj.core")
    requires("org.junit.jupiter.api")
    requiresStatic("java.annotation")

    exportsTo("com.google.protobuf") // for test protobufs
}

// Fail loudly on any ByteBuf leak in tests.
tasks.test {
    jvmArgs(
        "-Dio.netty.leakDetection.level=PARANOID",
        "--enable-native-access=com.github.luben.zstd_jni",
        "--sun-misc-unsafe-memory-access=allow", // protobuf, in tests only
    )
}
