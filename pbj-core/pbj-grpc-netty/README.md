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
- **Inbound flow control follows the application.** A request message's HTTP/2 window credit is returned only after the
  application's `onNext` for it returns, so a slow or blocked handler slows the client down instead of buffering. While no
  whole message waits for the application, the bytes of a message still arriving are credited at once, so a message
  larger than the window can arrive.
- **Outbound backpressure.** When a stream has more than `maxPendingOutboundBytesPerStream` response bytes not yet
  written to the socket, `onNext` on an application thread waits, up to `writeTimeout`; after that the stream is reset
  and the call cancelled. `onNext` on an event loop never waits; the stream is reset if it gets more than twice the
  limit behind.
- **Cancellation reaches the application.** A client reset, a closed connection or a `GOAWAY` covering the stream
  cancels the call: the application's response `Flow.Subscription` is cancelled and, if the client was still sending,
  its request pipeline gets `onError(GrpcException(CANCELLED))`. A reset affects only its own stream.
- **Connection management** (`ConnectionSettings`, as grpc-java). Optional server keepalive pings (`keepAliveTime`,
  closed if unanswered within `keepAliveTimeout`). Clients that ping more often than `permitKeepAliveTime`, or with
  no open calls unless `permitKeepAliveWithoutCalls`, get `GOAWAY ENHANCE_YOUR_CALM "too_many_pings"` after three
  strikes. `maxConnectionAge` (±10% jitter) and `maxConnectionIdle` drain the connection with a double `GOAWAY`;
  `maxConnectionAgeGrace` bounds how long open calls may continue. Keepalive, age and idle limits are **off by
  default**, so long-lived streams are never closed unless configured. Rapid reset is limited by
  `Http2Settings.maxRstFramesPerWindow`.
- **Graceful stop.** `stop(grace)` sends `GOAWAY` on every connection, lets open calls finish for up to `grace`, then
  closes what is left.

All settings and their defaults are documented in the javadoc of the settings records.
