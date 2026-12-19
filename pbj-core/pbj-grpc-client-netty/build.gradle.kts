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

// Report every ByteBuf leak in tests, and fail on any.
tasks.test {
    jvmArgs(
        "-Dio.netty.leakDetection.level=PARANOID",
        "--enable-native-access=com.github.luben.zstd_jni",
        "--sun-misc-unsafe-memory-access=allow", // protobuf, in tests only
    )
    // Netty only logs leaks, so fail the task when any test's captured output has a leak report.
    val testResults = reports.junitXml.outputLocation
    doLast {
        val leaky =
            testResults
                .get()
                .asFile
                .walk()
                .filter { it.isFile && it.extension == "xml" && it.readText().contains("LEAK:") }
                .map { it.name }
                .toList()
        if (leaky.isNotEmpty()) {
            throw GradleException("Netty reported ByteBuf leaks (LEAK:) in $leaky")
        }
    }
}
