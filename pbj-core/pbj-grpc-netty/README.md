# PBJ gRPC Server (Netty)

A gRPC server for PBJ services built directly on [Netty](https://netty.io) 4.2, with no `io.grpc` or Helidon
dependency. It serves the same `ServiceInterface` implementations as `pbj-grpc-helidon`, using the transport-neutral
call core in `pbj-grpc-common`.

It produces `pbj-grpc-netty-VERSION.jar` (JPMS module `com.hedera.pbj.grpc.netty`).

## Example

```java
PbjNettyServer server = PbjNettyServer.builder()
        .listener(PbjListener.builder("plain")
                .bind(new InetSocketAddress(50211))
                .service(myService)                       // a PBJ ServiceInterface
                .build())
        .build();
server.start();                       // binds every listener; throws UncheckedIOException on bind failure
int port = server.port("plain");      // the bound port, useful with port 0
...
server.stop(Duration.ofSeconds(5));   // unbind, drain, close, release owned threads
```

A fuller listener, with TLS, tuned settings, a per-method size limit and a health route:

```java
PbjListener tls = PbjListener.builder("tls")
        .bind(new InetSocketAddress(50212))
        .tls(PbjTlsConfig.fromPem(Path.of("node.crt"), Path.of("node.key"))   // PKCS#8 key
                .protocols("TLSv1.2", "TLSv1.3")
                .build())
        .service(myService, new GrpcServiceOptions(
                GrpcCompression.IDENTITY,                  // reply encoding
                GrpcCompression.getDecompressorNames(),    // accepted request encodings
                133_120,                                   // max request message size
                Map.of("callEthereum", 1_048_576),         // per-method overrides
                null))                                     // executor: use the listener's callback mode
        .http2(Http2Settings.builder().initialWindowSize(8 * 1024 * 1024).maxConcurrentStreams(100).build())
        .socket(SocketSettings.builder().backlog(8192).maxConnections(1000).build())
        .connection(ConnectionSettings.builder()
                .keepAliveTime(Duration.ofSeconds(60))
                .permitKeepAliveTime(Duration.ofSeconds(60))
                .build())
        .httpRoute("/healthz/livez", request -> HttpRouteResponse.ok("OK"))
        .callbackMode(CallbackMode.DIRECT)                 // only for handlers that never block
        .build();
```

Add `com.hedera.pbj:pbj-grpc-netty` to the build and `requires com.hedera.pbj.grpc.netty;` to `module-info.java`.
The module uses only these Netty modules. Its `module-info` requires `io.netty.common`, `io.netty.buffer`,
`io.netty.transport`, `io.netty.codec`, `io.netty.codec.http`, `io.netty.handler` and `io.netty.codec.http2`;
`io.netty.resolver` and `io.netty.codec.compression` come in transitively. The native transports'
`io.netty.transport.classes.*` modules are optional (`requires static`).

## Key concepts

- **Listener** (`PbjListener`): one bound socket with its own services and `Http2Settings`, `SocketSettings` and
  `ConnectionSettings`. A server can have several.
- **Event loops** (`NettyEventLoops`): owned by the server (default, `NettyTransport.AUTO`) or shared with other
  servers and clients; shared loops are never shut down by PBJ. `AUTO` picks io_uring, epoll, kqueue, then NIO. The
  native transports need their Netty classes module and native jar at runtime; on the module path, add the classes
  module with `--add-modules`, for example `--add-modules io.netty.transport.classes.epoll`.
- **Callback mode** (`CallbackMode`): `OFFLOAD_DEFAULT` (default) runs application callbacks on a server-owned pool of
  platform threads (up to `offloadPoolMaxThreads`, 4096 by default; work queues past that); `offload(executor)` uses
  your executor; `DIRECT` runs them on the event loop (the application must never block). A service's own
  `GrpcServiceOptions.executor()` overrides the listener's mode, which overrides the server's.

## Protocol, flow control and cancellation

- **Native gRPC over HTTP/2.** A plaintext listener detects the protocol from the first bytes: the HTTP/2 preface
  (prior knowledge) starts HTTP/2; anything else is HTTP/1.1, where a client may switch to HTTP/2 with
  `Upgrade: h2c`. The upgrade request itself is served as HTTP/2 stream 1, so it may be a gRPC call. A TLS listener
  (`PbjListener.Builder.tls`) lets ALPN pick `h2` or `http/1.1`. Native gRPC needs HTTP/2; a gRPC request over
  HTTP/1.1 is answered `505`.
- **Plain HTTP routes** (`PbjListener.Builder.httpRoute(pathOrPrefix, HttpRouteHandler)`), for health and status
  endpoints, on HTTP/1.1 and HTTP/2. A path ending in `/*` is a prefix (`/statusz/*` matches `/statusz` and everything
  below it). The handler gets the method, path (without query string), protocol version and headers, and returns an
  `HttpRouteResponse` (status, content type, body, and whether to close an HTTP/1.1 connection; ignored on HTTP/2).
  Handlers may block: they run on the offload pool, never an event loop, even with `CallbackMode.DIRECT`. Unknown
  paths, and a `GET` of a gRPC method, get `404 text/plain`; a failing handler `500`; a request body over the
  listener's `maxMessageSizeBytes` `413`. HTTP/1.1 requests on one connection are answered in order.
- **TLS** (`PbjTlsConfig`, JDK provider). Key and certificate chain from PEM files (PKCS#8 key) or a
  `KeyManagerFactory`; optional protocol and cipher suite lists; client certificates `NONE`, `OPTIONAL` or `REQUIRE`,
  trusted from a PEM file, a `TrustManagerFactory` or the JDK default; handshake timeout (10 seconds by default). A
  client's verified certificate chain is in `RequestOptions.remoteCertificateChain()`. Files are read and the
  configuration checked when it is built.
- **Inbound flow control follows the application.** A request message's HTTP/2 window credit is returned only after
  the application's `onNext` for it returns, so a slow or blocked handler slows the client down instead of buffering.
  While no whole message waits for the application, the bytes of a message still arriving are credited at once, so a
  message larger than the window can arrive.
- **Outbound backpressure.** When a stream has more than `maxPendingOutboundBytesPerStream` response bytes not yet
  written to the socket, `onNext` on an application thread waits, up to `writeTimeout`; after that the stream is reset
  and the call cancelled. `onNext` on an event loop never waits; the stream is reset if it gets more than twice the
  limit behind.
- **Cancellation reaches the application.** A client reset, a closed connection or a `GOAWAY` covering the stream
  cancels the call: the application's response `Flow.Subscription` is cancelled and, if the client was still sending,
  its request pipeline gets `onError(GrpcException(CANCELLED))`. A reset affects only its own stream. A deadline
  (`grpc-timeout`) that passes does the same with `DEADLINE_EXCEEDED`; if the client had already finished sending,
  only the subscription is cancelled. Further `onNext` calls on the response pipeline are ignored.
- **`Subscription.cancel()` may run on an event loop.** The deadline timer and the disconnect or reset that cancel a
  call run on the connection's event loop, and they call the application's `Flow.Subscription.cancel()` there, in
  every callback mode. Reactive Streams (rule 3.5) requires `cancel()` to be thread-safe, and here it must also be
  **fast and non-blocking**: set a flag or hand the work to another thread, never wait or do I/O in `cancel()`.
  `onError` on the request pipeline still runs on the callback executor.
- **Connection management** (`ConnectionSettings`, as grpc-java). Optional server keepalive pings (`keepAliveTime`,
  closed if unanswered within `keepAliveTimeout`). Clients that ping more often than `permitKeepAliveTime`, or with
  no open calls unless `permitKeepAliveWithoutCalls`, get `GOAWAY ENHANCE_YOUR_CALM "too_many_pings"` after three
  strikes. `maxConnectionAge` (±10% jitter) and `maxConnectionIdle` drain the connection with a double `GOAWAY`;
  `maxConnectionAgeGrace` bounds how long open calls may continue. Keepalive, age and idle limits are **off by
  default**, so long-lived streams are never closed unless configured. Rapid reset is limited by
  `Http2Settings.maxRstFramesPerWindow`.
- **Graceful stop.** `stop(grace)` sends `GOAWAY` on every connection, lets open calls finish for up to `grace`, then
  closes what is left.
- **Metrics.** `PbjNettyServer.Builder.metrics(GrpcMetrics)` reports calls started, rejected and completed (with
  status and duration), messages and bytes in each direction, deadlines, connections and offload pool saturation,
  with the transport tag `grpc` or `grpc-web` (the protocol, not the network stack), as the Helidon server's
  counters. Callbacks run on the event loop, so they must be cheap. Default: none.

## Differences from `pbj-grpc-helidon`

Both servers run the same transport-neutral call core from `pbj-grpc-common`, so a service behaves the same on
either. The differences are in configuration and threading: plain builders instead of Helidon config (`PbjConfig`,
`Http2Config`, `ListenerConfig`), several listeners on one server each with their own services, application callbacks
on an offload pool by default instead of Helidon's virtual threads, and plain HTTP routes in place of Helidon's
`HttpRouting`. See the [migration guide](../../docs/netty-migration-guide.md) for setting-by-setting mappings and the
behaviour changes.

All settings and their defaults are documented in the javadoc of the settings records.
