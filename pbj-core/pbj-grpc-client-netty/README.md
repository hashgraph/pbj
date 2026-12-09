# PBJ gRPC Client (Netty)

A gRPC client for PBJ services built directly on [Netty](https://netty.io) 4.2, with no `io.grpc` or Helidon
dependency. It implements the PBJ `GrpcClient` interface, so generated client stubs work with it, using the
transport-neutral call core in `pbj-grpc-common`.

It produces `pbj-grpc-client-netty-VERSION.jar` (JPMS module `com.hedera.pbj.grpc.client.netty`).

## Example

```java
PbjNettyGrpcClient client = PbjNettyGrpcClient.builder()
        .target("node.example.com", 50211)
        .tls(PbjClientTls.system())           // or of(SSLContext), of(TrustManagerFactory), ...
        .encoding("zstd")                     // request compression; replies may use any registered decompressor
        .build();                             // nothing connects until the first call

GrpcCall<MyRequest, MyReply> call = client.createCall(
        "pkg.MyService/myMethod", MyRequest.PROTOBUF, MyReply.PROTOBUF, replies, Map.of("x-id", "42"),
        Duration.ofSeconds(5));               // optional deadline, sent as grpc-timeout
call.sendRequest(request, true);              // replies arrive on the `replies` Pipeline
...
call.cancel();                                // RST_STREAM; replies.onError(GrpcException(CANCELLED))
client.close();                               // cancels open calls, then closes the connection
```

## Key concepts

- **One connection, many threads.** All calls share one HTTP/2 connection, opened by the first call and opened again
  by the next call after it fails, closes or the server sends `GOAWAY`. Netty's event loop owns the connection, so the
  client is safe to use from any number of threads. Calls over the server's `MAX_CONCURRENT_STREAMS` wait for a free
  stream.
- **Connecting.** `createCall` waits for the connection, at most `connectTimeout` (10 seconds by default), except on
  an event loop, where it never blocks. If connecting fails, the call's pipeline gets
  `onError(GrpcException(UNAVAILABLE))`.
- **Where replies run.** By default on the client's own pool of platform threads (at most 4096; work queues past
  that), one call's callbacks at a time and in order. `callbackExecutor(executor)` uses your executor the same way.
  `callbackExecutor(GrpcServiceOptions.DIRECT_EXECUTOR)` runs every callback on the event loop, including the error
  after `cancel()` from another thread; callbacks must then never block.
- **Errors** are always `GrpcException`s: the server's status and message from the trailers, `UNAVAILABLE` when the
  connection is lost, `CANCELLED` after `cancel()` or `close()`, and `DEADLINE_EXCEEDED` when the deadline passes.
  `clientEndStreamReceived()` is called when the server ends the call, before `onComplete` or `onError`.
- **Flow control.** Reply bytes are returned to the server's window only after the pipeline's `onNext` returns, so a
  slow application slows the server down. While no whole reply waits for the application, the bytes of a reply still
  arriving are credited at once, so a reply larger than the window can arrive. `sendRequest` on an application thread waits while more than
  `maxPendingOutboundBytesPerStream` request bytes (4 MiB) are waiting to be written, up to `writeTimeout`
  (10 seconds); after that the call fails with `UNAVAILABLE`. On an event loop it never waits.
- **TLS** (JDK provider) negotiates HTTP/2 with ALPN. The server certificate's host name is checked against the
  authority host unless `hostnameVerification(false)`; `insecureTrustAll()` never checks it.
- **Event loops** are the client's own one-thread group (`transport(ClientTransport.AUTO)` picks io_uring, epoll,
  kqueue, then NIO), shut down by `close()`, or a shared group from `eventLoopGroup(group, channelClass)`, which is
  never shut down by the client.

All settings and their defaults are documented in the javadoc of `PbjNettyGrpcClient.Builder`.
