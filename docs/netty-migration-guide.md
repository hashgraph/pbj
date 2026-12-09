# Migrating to the Netty gRPC Transport

PBJ gRPC runs on two HTTP/2 transports: Helidon (`pbj-grpc-helidon`, `pbj-grpc-client-helidon`) and Netty
(`pbj-grpc-netty`, `pbj-grpc-client-netty`). This guide maps the settings of an existing Helidon or `io.grpc` +
`grpc-netty` setup onto the Netty transport, using the Hiero Block Node (BN) and Consensus Node (CN) as worked
examples, and lists the behaviour changes to check. For the modules themselves, see the
[`pbj-grpc-netty` README](../pbj-core/pbj-grpc-netty/README.md) and the
[`pbj-grpc-client-netty` README](../pbj-core/pbj-grpc-client-netty/README.md).

Services (`ServiceInterface` implementations) and generated client stubs do not change. Only the code that builds
servers and clients does.

## Dependencies

```kotlin
implementation("com.hedera.pbj:pbj-grpc-netty:<version>")         // server
implementation("com.hedera.pbj:pbj-grpc-client-netty:<version>")  // client
```

```java
module my.app {
    requires com.hedera.pbj.grpc.netty;         // server
    requires com.hedera.pbj.grpc.client.netty;  // client
}
```

PBJ is built against Netty 4.2 (`io.netty:netty-bom:4.2.21.Final`); use the same or a later 4.2 release. The modules
need only the core Netty jars (`common`, `buffer`, `transport`, `resolver`, `codec`, `codec-compression`,
`codec-http`, `handler`, `codec-http2`). For the native transports add the matching `netty-transport-native-*` jars
with their classifier; on the module path also add the classes module, for example
`--add-modules io.netty.transport.classes.epoll`. Without them, `NettyTransport.AUTO` falls back to NIO.

## Block Node: Helidon to Netty

BN builds one Helidon `WebServer` with a named socket per port, an `Http2Config`, a `PbjConfig`, `SocketOptions`,
gRPC services on `PbjRouting`, and health endpoints on `HttpRouting`. On Netty this becomes one `PbjNettyServer` with
one `PbjListener` per port. The defaults below are BN's (`ServerConfig`, `WebServerHttp2Config`).

### Server settings

| BN Helidon setting (default) | Netty setting |
|---|---|
| `WebServerConfig.port` / `ListenerConfig.port` per plugin port (`40840`) | one `PbjListener.builder(name).bind(new InetSocketAddress(port))` per port |
| `PbjRouting.builder().service(service, PbjGrpcServiceConfig)` | `PbjListener.Builder.service(service, GrpcServiceOptions)`; `PbjGrpcServiceConfig(encoding, acceptEncodings)` becomes `new GrpcServiceOptions(encoding, acceptEncodings, maxMessageSizeBytes, Map.of(), null)` |
| `PbjConfig.maxMessageSizeBytes` (`131_072_000`) | `PbjListener.Builder.maxMessageSizeBytes` for services added without options, or `GrpcServiceOptions.maxMessageSizeBytes` |
| `Http2Config.initialWindowSize` (`8_388_608`) | `Http2Settings.initialWindowSize(8_388_608)`; also raise `connectionWindowSize` (default 1 MiB) to match |
| `Http2Config.maxFrameSize` (`8_388_608`) | `Http2Settings.maxFrameSize(8_388_608)` |
| `Http2Config.maxHeaderListSize` (`8192`) | `Http2Settings.maxHeaderListSize(8192)` (the default) |
| `Http2Config.maxConcurrentStreams` (`100`) | `Http2Settings.maxConcurrentStreams(100)`; streams over it get `REFUSED_STREAM`, the connection stays up |
| `Http2Config.maxRapidResets` (`50`) / `rapidResetCheckPeriod` (`10_000` ms) | `Http2Settings.maxRstFramesPerWindow(50)` / `rstWindow(Duration.ofSeconds(10))` |
| `Http2Config.maxEmptyFrames` (`10`) | `Http2Settings.maxConsecutiveEmptyDataFrames(10)` |
| `Http2Config.flowControlTimeout` (`10_000` ms) | `ConnectionSettings.writeTimeout(Duration.ofSeconds(10))`: how long an application thread's `onNext` may wait while the stream is more than `maxPendingOutboundBytesPerStream` (4 MiB) behind. Only that stream is reset, never the connection |
| `SocketOptions.tcpNoDelay` (`true`) | `SocketSettings.tcpNoDelay(true)` (the default) |
| `SocketOptions.socketReceiveBufferSize` (`0`, kernel autotuning) | `SocketSettings.receiveBufferSize` (`0` leaves the OS default), set on the listening socket so accepted sockets inherit it |
| `SocketOptions.socketSendBufferSize` (`0`) | `SocketSettings.sendBufferSize` (`0` leaves the OS default) |
| `backlog` (`8_192`) | `SocketSettings.backlog(8192)` |
| `maxTcpConnections` (`1000`) | `SocketSettings.maxConnections(1000)` |
| `writeQueueLength` (`8_192`) | no equivalent; outbound buffering is bounded in bytes by `SocketSettings.writeBufferWaterMarks` and `ConnectionSettings.maxPendingOutboundBytesPerStream` |
| `idleConnectionTimeout` (`120` min) / `idleConnectionPeriod` (`5` min) | `ConnectionSettings.maxConnectionIdle(Duration.ofMinutes(120))`, optional. It closes a connection with **no open calls** for that long; a quiet subscriber's connection stays open. Default off |
| `shutdownDelayMillis` (`500`) / `WebServer.stop()` | `PbjNettyServer.stop(Duration.ofMillis(500))`: `GOAWAY`, open calls get up to the grace, then the rest are closed |
| `HttpRouting` health routes (`/healthz/livez`, `/healthz/readyz`, `/statusz/*`) | `PbjListener.Builder.httpRoute("/healthz/livez", handler)`; a path ending in `/*` is a prefix. Served on HTTP/1.1 and HTTP/2; `HttpRouteResponse.closeConnection` sets `Connection: close` on HTTP/1.1 and is ignored on HTTP/2 |
| Virtual thread per stream; handlers may park | default `CallbackMode.OFFLOAD_DEFAULT`: a per-server platform-thread pool (up to 4096 threads, queued past that), one stream's callbacks at a time; handlers may block. Or `CallbackMode.offload(executor)` |

```java
Http2Settings http2 = Http2Settings.builder()
        .initialWindowSize(8_388_608)
        .connectionWindowSize(8_388_608)
        .maxFrameSize(8_388_608)
        .maxHeaderListSize(8192)
        .maxConcurrentStreams(100)
        .maxRstFramesPerWindow(50)
        .rstWindow(Duration.ofSeconds(10))
        .maxConsecutiveEmptyDataFrames(10)
        .build();
SocketSettings socket = SocketSettings.builder()
        .backlog(8192)
        .tcpNoDelay(true)
        .maxConnections(1000)
        .build();
ConnectionSettings connection = ConnectionSettings.builder()
        .writeTimeout(Duration.ofSeconds(10))
        .permitKeepAliveTime(Duration.ofSeconds(10))   // allow BN clients' pings, see below
        .build();
GrpcServiceOptions options = new GrpcServiceOptions(
        GrpcCompression.IDENTITY, GrpcCompression.getDecompressorNames(), 131_072_000, Map.of(), null);

PbjNettyServer server = PbjNettyServer.builder()
        .listener(PbjListener.builder("port-40840")
                .bind(new InetSocketAddress(40840))
                .http2(http2)
                .socket(socket)
                .connection(connection)
                .service(subscriberService, options)
                .service(publisherService, options)
                .httpRoute("/healthz/livez", request -> HttpRouteResponse.ok("OK"))
                .httpRoute("/healthz/readyz", request -> HttpRouteResponse.ok("OK"))
                .httpRoute("/statusz/*", request -> HttpRouteResponse.json(statusJson()))
                .build())
        .build();
server.start();
```

### Client settings

BN's `BlockNodeClient` builds a Helidon `WebClient` with `Http2ClientProtocolConfig`, a `GrpcClientProtocolConfig`
and a `PbjGrpcClientConfig`. On Netty all of these are methods of `PbjNettyGrpcClient.Builder`. The defaults below are
BN's (`GrpcWebClientTuning` unset).

| BN Helidon client setting (default) | `PbjNettyGrpcClient.Builder` |
|---|---|
| `WebClient.baseUri("http(s)://host:port")` | `target(host, port)` |
| `Tls.builder().enabled(enableTls)` | `tls(PbjClientTls.system())` or `tls(PbjClientTls.disabled())` (the default); custom trust: `PbjClientTls.of(SSLContext)` or `of(TrustManagerFactory)` |
| `WebClient.connectTimeout` (10 s) | `connectTimeout(Duration.ofSeconds(10))` (the default) |
| `Http2ClientProtocolConfig.priorKnowledge` (`false`: HTTP/1.1 upgrade) | `priorKnowledge(false)`; the Netty default is `true`. TLS always uses ALPN |
| `Http2ClientProtocolConfig.maxFrameSize` (2 MiB) | `maxFrameSize(2 * 1024 * 1024)` |
| `Http2ClientProtocolConfig.initialWindowSize` (2 MiB) | `initialWindowSize(2 * 1024 * 1024)`, for each stream and the connection |
| `Http2ClientProtocolConfig.maxHeaderListSize` (`8192`) | `maxHeaderListSize(8192)` (the default) |
| `Http2ClientProtocolConfig.flowControlBlockTimeout` (10 s) | `writeTimeout(Duration.ofSeconds(10))` (the default): how long `sendRequest` may wait while the server is not reading; then the call fails with `UNAVAILABLE` |
| `PbjGrpcClientConfig.readTimeout` (10 s) with `ping(true)`, `pingTimeout` (500 ms) | `keepAlive(Duration.ofSeconds(10), timeout)`. Helidon's `readTimeout` only sends a ping. In Netty an unanswered ping fails the connection and its calls with `UNAVAILABLE`, so choose a timeout a busy server can meet (seconds rather than 500 ms). The server must permit pings this often: on a Netty server, `ConnectionSettings.permitKeepAliveTime` (default 5 minutes) |
| BN's own inactivity timeout per batch | optional `idleTimeout(duration)`: fails a call that receives nothing for that long. Default off |
| `PbjGrpcClientConfig.authority` (`Optional.of("")`) | `authority(...)`; leave unset for `host:port` |
| `PbjGrpcClientConfig.contentType` (`application/grpc`) | `contentType(...)`; `application/grpc` is the default |
| `PbjGrpcClientConfig.encoding` / `acceptEncodings` | `encoding(...)` / `acceptEncodings(...)`; same defaults (identity, every registered decompressor) |
| `PbjGrpcClientConfig.maxSize` (`maxProtobufMessageSizeBytes`) | `maxFieldSize(maxProtobufMessageSizeBytes)` |
| `PbjGrpcClientConfig.maxIncomingBufferSize` | `maxIncomingMessageSize(maxIncomingBufferSize - 5)`; Helidon's buffer includes the 5-byte gRPC prefix |
| `GrpcClientProtocolConfig.pollWaitTime`, `abortPollTimeExpired`, `initBufferSize` | none; the Netty client is event-driven and does not poll |
| `WebClient.keepAlive(true)` (HTTP/1.1) | none; one HTTP/2 connection per client, reopened after it is lost |
| two `PbjGrpcClient`s over two `WebClient`s (subscribe and status ports) | two `PbjNettyGrpcClient`s; share an event loop with `eventLoopGroup(group, channelClass)` if wanted |
| closing the client to kill abandoned streams (backfill) | `close()`: every open call gets `onError(GrpcException(CANCELLED))`, then the connection closes. Or cancel one call with `GrpcCall.cancel()` |

```java
PbjNettyGrpcClient client = PbjNettyGrpcClient.builder()
        .target(host, port)
        .tls(enableTls ? PbjClientTls.system() : PbjClientTls.disabled())
        .priorKnowledge(false)
        .connectTimeout(Duration.ofSeconds(10))
        .maxFrameSize(2 * 1024 * 1024)
        .initialWindowSize(2 * 1024 * 1024)
        .writeTimeout(Duration.ofSeconds(10))
        .keepAlive(Duration.ofSeconds(10), Duration.ofSeconds(5))
        .maxFieldSize(maxProtobufMessageSizeBytes)
        .maxIncomingMessageSize(maxIncomingBufferSize - 5)
        .build();
```

### BN #3825: cancellation of half-closed server streams

[hiero-block-node#3825](https://github.com/hiero-ledger/hiero-block-node/issues/3825) tracks streaming resources
(for example a throttle permit) that stay held after a subscriber cancels or disconnects. On Helidon, a cancelled or
disconnected half-closed server stream (such as `subscribeBlockStream`) was not reported to the service; the service
only found out on its next write, or when the idle-connection reaper closed the socket hours later.

On the Netty server, a client reset, a closed connection (including one closed by keepalive, age or idle limits) or a
`GOAWAY` covering the stream cancels the call at once: the service's response `Flow.Subscription` is cancelled, and if
the client was still sending, the request pipeline gets `onError(GrpcException(CANCELLED))`. Release per-call
resources in the subscription's `cancel()` (keeping it fast, see below) or in `onError`. Helidon now reports the same
signals as far as Helidon's own API tells PBJ about resets and disconnects.

## Consensus Node: grpc-netty to Netty

CN's `NettyGrpcServerManager` builds three `io.grpc` servers with `NettyServerBuilder`, configured from `NettyConfig`
and `GrpcConfig`: plain on 50211, TLS on 50212, and a node operator port 50213 bound to `localhost` serving queries
only. Each becomes a `PbjListener`. CN starts each port separately, retries binding, and keeps running without the TLS
or operator port if it fails to start, so use one `PbjNettyServer` per port, sharing event loops; a server whose
`start()` fails cannot be started again, so build a new one for each retry.

### Server settings

| CN `NettyServerBuilder` / `NettyConfig` setting (prod default) | Netty setting |
|---|---|
| `NettyServerBuilder.forPort(port)` | `PbjListener.builder("plain").bind(new InetSocketAddress(port))` |
| `forAddress(new InetSocketAddress("localhost", port))` (operator port) | `bind(new InetSocketAddress("localhost", port))` |
| `channelType(EpollServerSocketChannel.class)`, `bossEventLoopGroup(new EpollEventLoopGroup(bossThreads))`, `workerEventLoopGroup(new EpollEventLoopGroup(workerThreads))`, NIO fallback | `eventLoops(NettyEventLoops.owned(NettyTransport.AUTO, bossThreads, workerThreads))`: io_uring, epoll, kqueue, then NIO. `NettyTransport.EPOLL` to require epoll. To share loops between the three servers, create the groups once and pass `NettyEventLoops.shared(acceptor, worker, serverChannelClass, channelClass)` |
| `bossThreads` / `workerThreads` (`0`) | the same; `0` is Netty's default |
| `directExecutor()` | `callbackMode(CallbackMode.DIRECT)` on the server builder or listener. Handlers then run on the event loop and must never block |
| `keepAliveTime` (`60` s) | `ConnectionSettings.keepAliveTime(Duration.ofSeconds(60))` |
| `keepAliveTimeout` (`15` s) | `ConnectionSettings.keepAliveTimeout(Duration.ofSeconds(15))` |
| `permitKeepAliveTime` (`60` s, the same property as `keepAliveTime`) | `ConnectionSettings.permitKeepAliveTime(Duration.ofSeconds(60))`; violations get `GOAWAY ENHANCE_YOUR_CALM`, as in grpc-java |
| `maxConnectionAge` (`15` s) | `ConnectionSettings.maxConnectionAge(Duration.ofSeconds(15))` (±10% jitter, as grpc-java) |
| `maxConnectionAgeGrace` (`5` s) | `ConnectionSettings.maxConnectionAgeGrace(Duration.ofSeconds(5))` |
| `maxConnectionIdle` (`10` s) | `ConnectionSettings.maxConnectionIdle(Duration.ofSeconds(10))` |
| `maxConcurrentCallsPerConnection` (`10`) | `Http2Settings.maxConcurrentStreams(10)` |
| `flowControlWindow` (`10240`) | `Http2Settings.initialWindowSize(10_240)`. The connection window cannot be below the HTTP/2 minimum: leave `connectionWindowSize` at its default or set `connectionWindowSize(65_535)` |
| DEV profile: none of the above, only `directExecutor()` | the defaults (keepalive, age and idle limits off) plus `CallbackMode.DIRECT` |
| `sslContext(GrpcSslContexts.configure(SslContextBuilder.forServer(crt, key)).protocols("TLSv1.2", "TLSv1.3").ciphers(SUPPORTED_CIPHERS, ...))` | `tls(PbjTlsConfig.fromPem(crtPath, keyPath).protocols("TLSv1.2", "TLSv1.3").ciphers(...).build())`. The key must be unencrypted PKCS#8 PEM; otherwise use `PbjTlsConfig.fromKeyManager(keyManagerFactory)`. `build()` throws `IllegalArgumentException` for missing or invalid files, where CN caught `FileNotFoundException` and `SSLException` |
| `tlsCrt.path` / `tlsKey.path` (`hedera.crt` / `hedera.key`) | the `fromPem` paths |
| `addService(ServerServiceDefinition)` for each `RpcServiceDefinition` | `PbjListener.Builder.service(ServiceInterface, GrpcServiceOptions)`. CN's hand-written definitions with raw-bytes marshallers are wrapped as `ServiceInterface`s |
| HAPI message size limits in the marshallers: `MAX_TRANSACTION_SIZE` (`133120`) for every method; `jumboTransactions.maxTxnSize` (`133120`) for the methods in `jumboTransactions.grpcMethodNames` (`callEthereum`), only when `jumboTransactions.isEnabled` (`true`) | `new GrpcServiceOptions(encoding, acceptEncodings, 133_120, jumboOverrides, null)` for the HAPI services, where `jumboOverrides` maps each jumbo method name to `jumboMaxTxnSize` when jumbo is enabled, and is `Map.of()` otherwise. `methodMaxMessageSizeBytes` is keyed by the method name without the service. Larger requests fail with `RESOURCE_EXHAUSTED`. Per-method checks inside the workflows, such as the query limit `hedera.transaction.maxBytes` (`6144`), stay in the service code |
| CLPR `proto.ClprEndpointService/sync`, registered by hand in `addClprStreamingSync` with its own wire limit `ClprEndpointServiceDefinition.MAX_SYNC_BYTES` (4 MiB) | the CLPR service's own options: `new GrpcServiceOptions(encoding, acceptEncodings, 133_120, Map.of("sync", MAX_SYNC_BYTES), null)`. Without the override, sync frames over 133120 bytes fail with `RESOURCE_EXHAUSTED` |
| `intercept(usageTracker)` (`x-user-agent` usage tracking) | no interceptors: read `RequestOptions.metadata().get("x-user-agent")` in the service's `open(...)`, where the method is known; or count calls with a `GrpcMetrics` passed to `PbjNettyServer.Builder.metrics` |
| `GrpcException` replaces `StatusRuntimeException` in workflows | throw `GrpcException(GrpcStatus.X, message)` or pass it to the reply pipeline's `onError` |
| `server.start()` with `startRetries` (`90`) every `startRetryIntervalMs` (`1000`) | `start()` throws `UncheckedIOException` if a port cannot be bound; retry with a new `PbjNettyServer` |
| `server.getPort()` | `server.port("plain")` |
| `shutdownNow()` then `awaitTermination(terminationTimeout)` (`5` s) | `stop(Duration.ZERO)` to close at once, or `stop(Duration.ofSeconds(5))` to let open calls finish first (`GOAWAY`, drain, then close) |
| `isTerminated()` | `!isRunning()` |

```java
// One set of event loops for all three servers; PBJ never shuts down shared loops.
EventLoopGroup acceptor = new MultiThreadIoEventLoopGroup(bossThreads, EpollIoHandler.newFactory());
EventLoopGroup worker = new MultiThreadIoEventLoopGroup(workerThreads, EpollIoHandler.newFactory());
NettyEventLoops loops = NettyEventLoops.shared(
        acceptor, worker, EpollServerSocketChannel.class, EpollSocketChannel.class);

ConnectionSettings connection = ConnectionSettings.builder()
        .keepAliveTime(Duration.ofSeconds(60))
        .keepAliveTimeout(Duration.ofSeconds(15))
        .permitKeepAliveTime(Duration.ofSeconds(60))
        .maxConnectionAge(Duration.ofSeconds(15))
        .maxConnectionAgeGrace(Duration.ofSeconds(5))
        .maxConnectionIdle(Duration.ofSeconds(10))
        .build();
Http2Settings http2 = Http2Settings.builder()
        .initialWindowSize(10_240)
        .maxConcurrentStreams(10)
        .build();
// HAPI services: 133120 bytes, raised for the jumbo methods when jumbo transactions are enabled.
Map<String, Integer> jumboOverrides = new HashMap<>();
if (jumboConfig.isEnabled()) {
    for (String method : jumboConfig.grpcMethodNames()) {   // default "callEthereum"
        jumboOverrides.put(method, jumboConfig.maxTxnSize());
    }
}
GrpcServiceOptions hapiOptions = new GrpcServiceOptions(
        GrpcCompression.IDENTITY, GrpcCompression.getDecompressorNames(), 133_120, jumboOverrides, null);
// CLPR: sync frames up to MAX_SYNC_BYTES (4 MiB), as CN's hand-registered sync marshaller allows.
GrpcServiceOptions clprOptions = new GrpcServiceOptions(
        GrpcCompression.IDENTITY,
        GrpcCompression.getDecompressorNames(),
        133_120,
        Map.of("sync", ClprEndpointServiceDefinition.MAX_SYNC_BYTES),
        null);

PbjListener.Builder tls = PbjListener.builder("tls")
        .bind(new InetSocketAddress(50212))
        .tls(PbjTlsConfig.fromPem(Path.of("hedera.crt"), Path.of("hedera.key"))
                .protocols("TLSv1.2", "TLSv1.3")
                .ciphers(
                        "TLS_DHE_RSA_WITH_AES_256_GCM_SHA384",
                        "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
                        "TLS_AES_256_GCM_SHA384")
                .build())
        .http2(http2)
        .connection(connection);
for (ServiceInterface service : hapiServices) {
    tls.service(service, hapiOptions);
}
tls.service(clprService, clprOptions);
PbjNettyServer tlsServer = PbjNettyServer.builder()
        .eventLoops(loops)
        .callbackMode(CallbackMode.DIRECT)
        .listener(tls.build())
        .build();
tlsServer.start();
```

### CLPR client: io.grpc to `PbjNettyGrpcClient`

CN's `ClprEndpointClientImpl` uses an `io.grpc` `ManagedChannel` from `NettyChannelBuilder` and
`ClientCalls.blockingBidiStreamingCall` with a deadline for the bidirectional `proto.ClprEndpointService/sync`
method, wrapped by `ClprStreamingSyncCall` (`write`, `read`, `halfClose`, `cancel`).

| CLPR io.grpc | PBJ Netty client |
|---|---|
| `NettyChannelBuilder.forAddress(address)` | `PbjNettyGrpcClient.builder().target(address.getHostString(), address.getPort())` |
| `maxInboundMessageSize(MAX_SYNC_BYTES)` (4 MiB) | `maxIncomingMessageSize(MAX_SYNC_BYTES)` |
| `usePlaintext()` | `tls(PbjClientTls.disabled())` (the default), HTTP/2 prior knowledge |
| `sslContext(... InsecureTrustManagerFactory ... endpointIdentificationAlgorithm(null))` | `tls(PbjClientTls.insecureTrustAll())`: any certificate, no host name check |
| `MethodDescriptor` with `byte[]` marshallers, then `ClprStreamingSyncPayload.PROTOBUF` by hand | `createCall(SYNC_FULL_METHOD_NAME, ClprStreamingSyncPayload.PROTOBUF, ClprStreamingSyncPayload.PROTOBUF, replies, Map.of(), deadline)` |
| `CallOptions.DEFAULT.withDeadline(deadline)`, an absolute `io.grpc.Deadline` built by the caller | the relative `Duration deadline` argument of `createCall`. Convert with `Duration.ofNanos(deadline.timeRemaining(TimeUnit.NANOSECONDS))` at the moment the call is created, or build a `Duration` directly. Sent as `grpc-timeout`; the call fails with `DEADLINE_EXCEEDED` when it passes |
| `BlockingClientCall.write(bytes)` | `call.sendRequest(payload, false)`; waits while more than `maxPendingOutboundBytesPerStream` bytes are unsent, up to `writeTimeout`. Never throws on a dead connection: the failure arrives as `onError(GrpcException(UNAVAILABLE))` |
| `BlockingClientCall.read()` | take from a queue filled by the reply `Pipeline` (`onNext`, `onError`, `onComplete`), as below |
| `halfClose()` | `call.completeRequests()` |
| `cancel(message, cause)` | `call.cancel()`; the reply pipeline gets `onError(GrpcException(CANCELLED))` |
| `ManagedChannel.shutdown()` (`retireChannel`) | none needed for running calls; `close()` cancels them, so close a retired client after its calls end |
| `shutdown()` + `awaitTermination(5 s)` + `shutdownNow()` | `close()`: cancels open calls, then closes the connection |

```java
PbjNettyGrpcClient client = PbjNettyGrpcClient.builder()
        .target(address.getHostString(), address.getPort())
        .tls(useTls ? PbjClientTls.insecureTrustAll() : PbjClientTls.disabled())
        .maxIncomingMessageSize(MAX_SYNC_BYTES)
        .build();

// A blocking read() on top of the event-driven reply pipeline.
BlockingQueue<Object> replies = new LinkedBlockingQueue<>();
Object end = new Object();
Pipeline<ClprStreamingSyncPayload> replyPipeline = new Pipeline<>() {
    @Override
    public void onSubscribe(Flow.Subscription subscription) {}

    @Override
    public void onNext(ClprStreamingSyncPayload reply) {
        replies.add(reply);
    }

    @Override
    public void onError(Throwable error) {
        replies.add(error);   // a GrpcException: the server's status, UNAVAILABLE, CANCELLED or DEADLINE_EXCEEDED
    }

    @Override
    public void onComplete() {
        replies.add(end);
    }
};

GrpcCall<ClprStreamingSyncPayload, ClprStreamingSyncPayload> call = client.createCall(
        "proto.ClprEndpointService/sync",
        ClprStreamingSyncPayload.PROTOBUF,
        ClprStreamingSyncPayload.PROTOBUF,
        replyPipeline,
        Map.of(),
        syncTimeout);                  // a Duration; from an io.grpc.Deadline:
                                       // Duration.ofNanos(deadline.timeRemaining(TimeUnit.NANOSECONDS))
call.sendRequest(request, false);      // write
Object next = replies.take();          // read: a payload, a GrpcException, or end
call.completeRequests();               // halfClose
call.cancel();                         // cancel early, for example on a malformed reply
client.close();                        // when the client is retired
```

## Behaviour changes

### Both transports (from the shared call core)

These apply to Helidon and Netty alike. Applications that relied on the old Helidon behaviour need changes.

- **Client reset or disconnect, on the server:** the service's request pipeline gets
  `onError(GrpcException(CANCELLED))` (was `onComplete()`), and the response `Flow.Subscription` is cancelled. On
  Helidon this applies as far as Helidon reports resets and disconnects.
- **Client `close()`:** every open call's reply pipeline gets `onError(GrpcException(CANCELLED))` (was: the connection
  dropped with no per-call signal).
- **Deadline after the client half-closed:** only the response subscription is cancelled; the request pipeline,
  already completed, does not get `onError` (was: always `onError(DEADLINE_EXCEEDED)`).
- **`open()` throwing a non-gRPC exception:** clients see `UNKNOWN` in well-formed trailers (was a malformed second
  `HEADERS` frame, reported by grpc-java as `INTERNAL`).
- **Request message over the size limit:** `RESOURCE_EXHAUSTED`, the gRPC convention (was `INVALID_ARGUMENT`).
- **Client reply errors are always `GrpcException`s:** a transport failure is `UNAVAILABLE` (with the cause attached),
  an unparsable reply `INTERNAL`, a malformed `grpc-status` `UNKNOWN`. A missing `grpc-message` gives a null message
  (was `""`). The server's end of stream also calls `clientEndStreamReceived()` on the client's reply pipeline.
- **A server `CANCELLED` after the call's deadline** is reported as `DEADLINE_EXCEEDED` on both clients.

### Transport-specific differences

- **Reconnecting:** only the Netty client reconnects after the server closes the connection or sends `GOAWAY`; the
  next call opens a new connection. The Helidon client connects once and does not reconnect.
- **Sending on a dead connection:** the Helidon client throws `UncheckedIOException` from `sendRequest`. The Netty
  client never throws on send; the call fails with `onError(GrpcException(UNAVAILABLE))`.
- **Client liveness:** the Helidon client's `readTimeout` only triggers a ping. The Netty client uses
  `keepAlive(interval, timeout)`, where a missing ping answer fails the connection with `UNAVAILABLE`, and an optional
  per-call `idleTimeout`.
- **Non-gRPC requests on the Netty server:** a `POST` with a content type that is not `application/grpc*` to a path
  that is not a gRPC method gets `404 text/plain` (or the matching plain HTTP route), as on Helidon. A `POST` with
  `application/grpc` to an unknown method still gets `UNIMPLEMENTED`, a non-gRPC content type on a gRPC method path
  gets `415`, and a `GET` of a gRPC method path gets `404`.
- **Where callbacks run:** Helidon runs each stream's callbacks on its own virtual thread. The Netty server and client
  run them on a platform-thread pool by default, or on the event loop with `CallbackMode.DIRECT` (server) or
  `PbjNettyGrpcClient.DIRECT_CALLBACKS` (client). grpc-java with `directExecutor()` corresponds to `DIRECT`.
- **`Subscription.cancel()` may run on an event loop.** On the Netty server, a deadline, reset or disconnect cancels
  the service's response `Flow.Subscription` on the connection's event loop, whatever the callback mode. Reactive
  Streams (rule 3.5) requires `cancel()` to be thread-safe; on Netty it must also be fast and non-blocking.
- **Per-stream limits fail only the stream:** too many concurrent streams are refused with `REFUSED_STREAM`, and a
  write that times out resets only its own stream. Helidon closes the whole connection in these cases.
- **Inbound flow control** follows the application on Netty: a request message's window credit is returned after
  `onNext` returns, so a handler that parks slows the client through HTTP/2 flow control.
