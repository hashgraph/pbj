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

Generated client stubs take any `GrpcClient`, so `new MyServiceInterface.MyServiceClient(client, requestOptions)`
works unchanged. Stubs do not expose the `GrpcCall`, so use `createCall` directly when a call needs `cancel()` or a
deadline.

Add `com.hedera.pbj:pbj-grpc-client-netty` to the build and `requires com.hedera.pbj.grpc.client.netty;` to
`module-info.java`.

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
  `callbackExecutor(PbjNettyGrpcClient.DIRECT_CALLBACKS)` runs every callback on the event loop, including the error
  after `cancel()` from another thread; callbacks must then never block.
- **Cancellation and `Subscription.cancel()`.** A deadline, a lost connection, `cancel()` and `close()` are detected
  on the event loop and reported to the reply pipeline as `onError` on the callback executor. The client never hands
  the reply pipeline a `Flow.Subscription` and never calls `Subscription.cancel()` itself. Where a subscription is
  cancelled by a deadline or a disconnect, as with the response subscription of a `pbj-grpc-netty` service, that
  `cancel()` may run on the event loop, as Reactive Streams (rule 3.5) allows: keep every `cancel()` fast, thread-safe
  and non-blocking.
- **Errors** are always `GrpcException`s: the server's status and message from the trailers, `UNAVAILABLE` when the
  connection is lost, `CANCELLED` after `cancel()` or `close()`, and `DEADLINE_EXCEEDED` when the deadline passes.
  `clientEndStreamReceived()` is called when the server ends the call, before `onComplete` or `onError`.
- **Message limits.** `maxIncomingMessageSize` (4 MiB by default) bounds a reply message, compressed or not; a larger
  one fails the call with `RESOURCE_EXHAUSTED`. `maxFieldSize` (`Codec.DEFAULT_MAX_SIZE` by default) is passed to the
  reply codec as its largest length-delimited field, the same setting as the Helidon client's `maxSize`; a reply with
  a larger field fails the call with `INTERNAL`. The Helidon client's `maxIncomingBufferSize` includes the 5-byte gRPC
  prefix, so the same limit is `maxIncomingMessageSize(maxIncomingBufferSize - 5)`.
- **Flow control.** Reply bytes are returned to the server's window only after the pipeline's `onNext` returns, so a
  slow application slows the server down. While no whole reply waits for the application, the bytes of a reply still
  arriving are credited at once, so a reply larger than the window can arrive. `sendRequest` on an application
  thread waits while more than `maxPendingOutboundBytesPerStream` request bytes (4 MiB) are waiting to be written, up
  to `writeTimeout` (10 seconds); after that the call fails with `UNAVAILABLE`. On an event loop it never waits.
- **TLS** (JDK provider) negotiates HTTP/2 with ALPN. The server certificate's host name is checked against the
  authority host unless `hostnameVerification(false)`; `insecureTrustAll()` never checks it.
- **Event loops** are the client's own one-thread group (`transport(ClientTransport.AUTO)` picks io_uring, epoll,
  kqueue, then NIO), shut down by `close()`, or a shared group from `eventLoopGroup(group, channelClass)`, which is
  never shut down by the client.
- **Liveness.** `keepAlive(interval, timeout)` pings the server when the connection is quiet while calls are open,
  and fails the connection with `UNAVAILABLE` when a ping goes unanswered; the server must permit pings that often
  (`permitKeepAliveTime` on `pbj-grpc-netty` and grpc-java servers). `idleTimeout` fails a single call that receives
  nothing for that long; it is off by default so quiet long-lived streams stay open.

## Differences from `pbj-grpc-client-helidon`

Both clients run the same call core from `pbj-grpc-common`, so replies, errors and `clientEndStreamReceived()` are
reported the same way. Transport-specific differences:

- The Netty client reconnects: after the server closes the connection or sends `GOAWAY`, the next call opens a new
  one. The Helidon client connects once and does not reconnect.
- `sendRequest` never throws on a dead connection; the call fails with `onError(GrpcException(UNAVAILABLE))`. The
  Helidon client throws `UncheckedIOException` when sending on a dead connection.
- There is no `readTimeout`. In the Helidon client it only triggers an HTTP/2 ping; use `keepAlive` instead.
- Settings are plain builder methods instead of a Helidon `WebClient`, `Http2ClientProtocolConfig` and
  `PbjGrpcClientConfig`. See the [migration guide](../../docs/netty-migration-guide.md).

All settings and their defaults are documented in the javadoc of `PbjNettyGrpcClient.Builder`.
