// SPDX-License-Identifier: Apache-2.0
plugins { id("org.hiero.gradle.module.library") }

description = "A Netty gRPC server with PBJ"

testModuleInfo {
    requires("org.assertj.core")
    requires("org.junit.jupiter.api")
    requiresStatic("java.annotation")
}

// Fail loudly on any ByteBuf leak in tests.
tasks.test { jvmArgs("-Dio.netty.leakDetection.level=PARANOID") }
