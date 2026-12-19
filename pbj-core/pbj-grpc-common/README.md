# PBJ gRPC Common

Transport-neutral gRPC code shared by the PBJ gRPC servers and clients on Helidon (`pbj-grpc-helidon`,
`pbj-grpc-client-helidon`) and Netty (`pbj-grpc-netty`, `pbj-grpc-client-netty`). It depends on neither Helidon nor
Netty, only on `pbj-runtime` and `zstd-jni`. It holds:

- Framing: `GrpcDeframer`, `GrpcFramer`, `Base64ChunkDecoder`, and `InboundCredit` (inbound flow-control credit).
- Transport types shared by servers and clients: `GrpcTimeout`, `DeadlineScheduler`, `GrpcRequestHeaders` and
  `GrpcHeaderNames`.
- The server call core (`server`): `GrpcRouter`, `GrpcServerCall`, `GrpcWebServerCall`, `GrpcServiceOptions`,
  header handling, and the `ServerStreamTransport` interface each server implements.
- The client call core (`client`): `GrpcClientCall`, `GrpcClientCallConfig`, and the `ClientStreamTransport` interface
  each client implements.
- The gRPC-Web core (`web`): CORS, content negotiation, limits.
- Compression (`compression`): zstd, registered for every transport.
- The `GrpcMetrics` listener interface (`metrics`).

It produces `pbj-grpc-common-VERSION.jar`.

For the overall gRPC architecture, see [architecture.md](../../docs/architecture.md#grpc-architecture).
