// SPDX-License-Identifier: Apache-2.0
plugins {
    id("org.hiero.gradle.module.library")
    id("org.hiero.gradle.feature.protobuf") // protobuf plugin is only used for tests
}

description = "A Netty gRPC server with PBJ"

testModuleInfo {
    requires("com.google.common")
    requires("com.google.protobuf")
    requires("com.google.protobuf.util")
    requires("io.grpc")
    requires("io.grpc.protobuf")
    requires("io.grpc.stub")
    requires("org.assertj.core")
    requires("org.junit.jupiter.api")
    requiresStatic("java.annotation")
    runtimeOnly("io.grpc.netty")

    exportsTo("com.google.protobuf") // for test protobufs
}

// Fail loudly on any ByteBuf leak in tests.
tasks.test { jvmArgs("-Dio.netty.leakDetection.level=PARANOID") }
