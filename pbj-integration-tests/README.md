# PBJ Integration Tests

A separate Gradle project that uses the `pbj-compiler` plugin to generate code from the [Hiero Consensus Node](https://github.com/hiero-ledger/hiero-consensus-node) protobuf schemas. The generated code is compiled and tested as part of the build to ensure correctness across a wide range of protobuf features.

For build instructions, see the [main README](../README.md#build).

## Test Suites

- **Everything message** — An `Everything` protobuf message with every possible field type, used to validate encoding and decoding of all field types. New protobuf features should be added here.
- **JMH benchmarks** — Performance comparison of PBJ vs Google Protobuf generated code. Run with `./gradlew jmh`.
- **gRPC benchmarks** — `PbjGrpcBench` and `TestBlockGrpcBench` compare the PBJ gRPC transports (`transport` parameter: `helidon` or `netty`, server and client alike). `./gradlew jmh` skips them; run them with `./gradlew jmhGrpc`, passing JMH arguments in `-PjmhArgs`, for example `./gradlew jmhGrpc -PjmhArgs="PbjGrpcBench.benchUnary -p weight=LIGHT -wi 1 -i 2 -f 1"`. With no `-PjmhArgs` both benchmarks run with all their parameters, which takes hours. Network latency simulation (`-Dpbj.bench.networkMbps`, passed with `-PjmhArgs="... -jvmArgsAppend -Dpbj.bench.networkMbps=1000"`) slows down only the Helidon client, so it is off by default and Netty trials refuse to run with it.
- **Fuzz testing** — Corrupts serialized data and verifies that parsing produces expected errors rather than crashes or silent data corruption. Run with `./gradlew fuzzTest`.
