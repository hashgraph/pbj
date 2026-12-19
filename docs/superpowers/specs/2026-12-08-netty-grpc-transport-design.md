# Netty Transport for PBJ gRPC — Design

Status: draft for review · Branch: `feature/netty-grpc` · Date: 2026-12-08

## 1. Intent and why

PBJ gRPC currently runs only on Helidon (`pbj-grpc-helidon` server, `pbj-grpc-client-helidon` client). Hiero uses
both Netty (consensus node, via `io.grpc` + `grpc-netty`) and Helidon (block node, and the consensus node's block-node
client). Hiero wants to standardize on one networking stack.

Helidon was originally chosen because Netty had large transitive dependencies and no JPMS support. Both problems
are solved in Netty 4.2 (every jar ships a real `module-info`, e.g. `io.netty.codec.http2`). In production Hiero
has hit many problems with Helidon and with virtual threads under its usage patterns (see §3). So the decision is to
standardize on Netty, with PBJ's own gRPC on top and **no `io.grpc` and no `grpc-netty`**.

This work adds a Netty transport for PBJ gRPC (server and client) that can replace Helidon in:

1. **Hiero Block Node (BN)** — drop-in replacement for `pbj-grpc-helidon`, `pbj-grpc-client-helidon` and the Helidon
   WebServer used for the health endpoints, so BN can remove Helidon entirely.
2. **Hiero Consensus Node (CN)** — replacement for `io.grpc` + `grpc-netty` on the gRPC server (HAPI) and the CLPR
   bidi client, and for Helidon in the block-node client.

Helidon support stays. Users choose Netty or Helidon for the HTTP layer.

## 2. Goals, non-goals, anti-goals

**Goals**
- A Netty gRPC **server** and **client** that implement the existing PBJ runtime API (`ServiceInterface`, `Pipeline`,
  `GrpcClient`, `GrpcCall`) with the same features as the Helidon modules, plus what BN and CN need (§4).
- **As much code as possible shared between Helidon and Netty.** Transport-neutral logic moves into
  `pbj-grpc-common`. Both transports become thin adapters over it.
- **Very low latency, and as little allocation as possible** within the current API. Use pooled `ByteBuf`s, avoid
  copies, no per-frame objects, no per-call threads.
- Use the latest modular Netty 4.2 with as few Netty modules as possible.
- Wire-compatible with standard gRPC clients and servers (`io.grpc`, grpc-web clients, SDKs).

**Non-goals (part 1)**
- **Zero-allocation request/response paths.** The current API hands each message over as a `Bytes` and builds
  immutable model objects, so zero allocation needs API changes. That is **part 2**, a separate PR. Part 1 must not
  block it (see §10).
- Actually porting BN and CN. Those happen in their own repos. Part 1 must provide everything they need (§4).
- Removing or deprecating Helidon support.
- Writing our own HTTP/2 implementation (approach C, below).

**Anti-goals (a failure even if it works)**
- Any dependency on `io.grpc`, `grpc-netty`, or Netty modules beyond the minimal set (§6.1).
- Behaviour or wire-format differences between the Helidon and Netty transports for the same service.
- Blocking or slow application code stalling a Netty event loop and starving other connections.
- Regressing the existing Helidon modules. Their tests must keep passing after the shared-code refactor, except
  where behaviour changes on purpose (§6.3); those tests are updated and the change is noted in the release notes.

## 3. Known Helidon problems the Netty transport must not repeat

These come from BN and CN code and docs:
- An idle, half-closed server stream is not told when the client cancels or disconnects; this is only discovered on
  the next write (BN issue #3825). **Netty must report cancellation promptly** (§7.4).
- A RST_STREAM on an older stream makes Helidon send GOAWAY and fail every stream on the connection
  (helidon#12771). **A reset must affect only its own stream.**
- When `flowControlTimeout` or `maxConcurrentStreams` is exceeded, Helidon closes the **whole connection**. In Netty,
  exceeding a per-stream limit should fail only that stream (refusing a stream over `maxConcurrentStreams` is
  standard HTTP/2 `REFUSED_STREAM`).
- The idle reaper closes TCP without telling stream handlers. Netty must notify handlers on every close (§7.4).
- `SO_RCVBUF` must be set on the listening socket (otherwise the Linux receive window stays clamped).
- Helidon's HTTP/2 client connections aren't thread-safe (HPACK corruption). **The Netty client must be safe to use
  from many threads** (§8).
- Helidon's client has problems with virtual threads in containers. **The Netty client uses no per-call threads.**
- Helidon throws if `Connection: close` is set on HTTP/2. The Netty health endpoints must handle HTTP/1.1 and HTTP/2
  correctly (§7.7).

## 4. Requirements from BN and CN

Inventoried from `hiero-block-node` (PBJ 0.16.5, Helidon 4.5.6) and `hiero-consensus-node` (grpc 1.81, Netty 4.2.17).

### 4.1 Server
| Requirement | Who | Notes |
|---|---|---|
| Unary, server-streaming, client-streaming, bidi | both | BN: bidi publish, server-streaming subscribe, unary. CN: unary HAPI + bidi CLPR `sync` |
| Several listeners per server, each with its own set of services | both | CN: plain 50211, TLS 50212, localhost-only operator port 50213 (queries only). BN: per-plugin ports |
| Bind address per listener | CN | operator port binds `localhost` |
| Ephemeral port 0 and reading back the bound port | both | `port()` |
| TLS: PEM cert + key, protocols, cipher list | CN | TLSv1.2/1.3, three fixed ciphers. Server auth only today |
| Optional mTLS + peer certificate chain in `RequestOptions` | BN (future), parity | `remoteCertificateChain()` |
| Native epoll with NIO fallback, acceptor/worker thread counts | CN | `bossThreads`/`workerThreads`, 0 = default |
| Handlers run directly on the I/O thread | CN | CN handlers are non-blocking (`directExecutor`) |
| Handlers may block (park) | BN | `PublisherHandler.onNext` parks for flow control |
| Responses written from any thread | BN | subscriber session writes from its own worker thread |
| HTTP/2 settings: initial window, max frame size, max header list size, max concurrent streams | both | BN defaults: 8 MiB window, 8 MiB frame, 8192 headers, 100 streams. CN: flow window 10240, 10 calls/connection |
| Rapid-reset protection, max consecutive empty DATA frames | BN | BN: 50 resets / 10 s, 10 empty frames |
| Keepalive pings; minimum client ping interval (permitKeepAliveTime) | CN | 60 s / 15 s timeout |
| Max connection age + grace, max connection idle | CN | 15 s + 5 s, idle 10 s |
| Max TCP connections, backlog, TCP_NODELAY, SO_RCVBUF (listener), SO_SNDBUF | BN | backlog 8192, 1000 connections |
| Idle connection timeout | BN | long-lived subscribers: default must not kill them |
| Max message size | both | BN 131 MB; CN 133120 / jumbo per method |
| Per-method max message size | CN | jumbo `callEthereum` larger than the rest |
| Request metadata, remote address, authority, method name | both | CN `x-user-agent` usage tracking; BN `hiero-correlation-id`, IP throttle |
| `Pipeline.closeConnection()`, `clientEndStreamReceived()` | BN | |
| `onError(GrpcException)` on replies → correct status; `open()` throwing → correct status | both | BN throttling returns RESOURCE_EXHAUSTED |
| Status codes OK, UNKNOWN, INVALID_ARGUMENT, INTERNAL, NOT_FOUND, FAILED_PRECONDITION, UNAVAILABLE, RESOURCE_EXHAUSTED, CANCELLED, DEADLINE_EXCEEDED, UNIMPLEMENTED | both | |
| `grpc-timeout` deadlines | parity | |
| Compression: identity, gzip, zstd | both | via `GrpcCompression` |
| Cancellation reaching the application | BN | §3 |
| Plain HTTP GET routes on HTTP/1.1 and HTTP/2 | BN | health server: `/healthz/livez`, `/healthz/readyz`, `/statusz/*`, text/JSON |
| gRPC-Web + CORS | parity | Helidon has it; neither node uses it today |
| Per-method metrics hooks | parity | Helidon PBJ has counters with a `transport` tag |
| Start, graceful stop with timeout, `isRunning` | CN | stop: GOAWAY, drain, then force |

### 4.2 Client
| Requirement | Who | Notes |
|---|---|---|
| Unary, server-streaming, bidi; `sendRequest`, `completeRequests` | both | CN block-node publish (bidi), CLPR (bidi), BN subscribe (server-streaming), status (unary) |
| Plaintext h2c with prior knowledge, and HTTP/1.1 → h2c upgrade | BN | BN defaults to upgrade |
| TLS: default JDK trust, custom `TrustManager`/`SSLContext` (cert pinning), trust-all, hostname check off | both | CN pinning: SHA-384 fingerprint |
| Metadata, authority, content type | both | `hiero-correlation-id` |
| Request compression (identity, gzip, zstd) + accepted encodings | both | CN default zstd |
| Connect timeout, read/idle timeout | both | |
| HTTP/2: initial window, max frame size, max header list size, keepalive ping + timeout | both | per-node tuning in BN and CN |
| Max incoming message size | both | |
| Safe to share across threads; many concurrent calls on one connection | both | §3 |
| **Cancel a call** and **per-call deadline** | CN | CLPR uses `cancel()` and `Deadline` with io.grpc today. **Not in the PBJ API today → added in part 1 (§9)** |
| Blocking-style use from caller threads | CN | CLPR `BlockingClientCall` read/write; can be built by the caller on `Pipeline` + queue |
| `close()` kills all calls on the connection | BN | backfill relies on closing the client to kill abandoned streams |
| Server end-of-stream reported (`clientEndStreamReceived`), `onError(GrpcException)` with the server status | CN | |

### 4.3 Left to the BN and CN ports (not PBJ work)
- CN services are hand-written `RpcServiceDefinition`s with raw-bytes marshallers and ThreadLocal buffers. The port
  wraps them as `ServiceInterface`s, or uses the part 2 zero-allocation API.
- CN workflows throw io.grpc `StatusRuntimeException`; they move to `GrpcException`.
- CN's `GrpcUsageTracker` interceptor becomes a check on per-call metadata and method name (available in
  `RequestOptions` and the metrics hook).
- Mapping each node's config properties onto the new builders.

## 5. Approaches considered

**A. Netty stream-per-channel** (`Http2FrameCodec` + `Http2MultiplexHandler`). Idiomatic and simplest, but every
stream allocates a child `Channel` + pipeline and every frame allocates a frame object. Too much garbage and extra
latency for CN's very high rate of short unary calls. Rejected.

**B. One handler per connection** (`Http2ConnectionHandler` + `Http2FrameListener`). **Chosen.** This is how
grpc-netty works. Streams are small state objects stored on Netty's `Http2Stream` via a `PropertyKey`. DATA arrives
as a pooled `ByteBuf` straight into our deframer. Writes go through `Http2ConnectionEncoder`, so Netty handles flow
control and the HTTP/2 hardening is reused (rapid reset, header limits, empty frames, SETTINGS limits).

**C. Our own HTTP/2 on bare `netty-transport`.** Fewest modules and full control down to HPACK, but means re-building
the HTTP/2 security hardening. Too much risk for part 1. Could be revisited after part 2 if profiling shows Netty's
codec is the bottleneck.

## 6. Architecture

### 6.1 Modules and dependencies

```
pbj-runtime            (API: ServiceInterface, Pipeline, GrpcClient, GrpcCall, GrpcCompression …)
   ▲
pbj-grpc-common        (transport-neutral: framing, compression, server call core, client call core,
   ▲   ▲                gRPC-Web core, routing, timeouts, headers, metrics SPI)   — no Helidon, no Netty
   │   │
   │   ├── pbj-grpc-helidon          (server adapter, refactored onto common)
   │   ├── pbj-grpc-client-helidon   (client adapter, refactored onto common)
   │   ├── pbj-grpc-netty            NEW  module com.hedera.pbj.grpc.netty         (server)
   │   └── pbj-grpc-client-netty     NEW  module com.hedera.pbj.grpc.client.netty  (client)
```

Two new Gradle modules, matching the Helidon split. Both are added to `settings.gradle.kts`, publishing and the BOM.

**Netty modules** (`netty-bom` 4.2.x, already in `hiero-dependency-versions`):
- **Required (9):** `io.netty.common`, `io.netty.buffer`, `io.netty.transport`, `io.netty.resolver`,
  `io.netty.codec` (codec-base), `io.netty.codec.compression`, `io.netty.codec.http`, `io.netty.handler`,
  `io.netty.codec.http2`. codec-compression and resolver come in transitively through codec-http and handler.
  codec-http is also needed for HTTP/1.1 (health, gRPC-Web, h2c upgrade).
- **Optional, `requires static`:** `io.netty.transport.classes.epoll`, `io.netty.transport.classes.io_uring`,
  `io.netty.transport.classes.kqueue` (for dev on macOS). Applications add the native jars at runtime.
- Not used: `netty-codec-http3`, `netty-handler-proxy`, `netty-resolver-dns`, `netty-tcnative` (JDK SSL by default;
  if tcnative/BoringSSL is on the module path, `SslContextBuilder` with `SslProvider.OPENSSL` may be selected via
  config).

### 6.2 What moves into `pbj-grpc-common`

Today the Helidon modules mix protocol logic with Helidon API calls. The transport-neutral parts move to common,
behind small transport interfaces. Proposed packages (final names are the builder's call):

- `com.hedera.pbj.grpc.common` — existing `GrpcDeframer`, `GrpcFramer`, `Base64ChunkDecoder`.
- `…common.server`:
  - `GrpcRouter`: service/method lookup from `:path`; replaces `PbjRouting`/`PbjServiceRoute`/`PbjMethodRoute`
    lookups (Helidon keeps its builder API on top).
  - `GrpcTimeout` (moved), deadline scheduling on an injected scheduler.
  - Header validation: content type, `grpc-encoding` / `grpc-accept-encoding` negotiation, metadata filtering
    (drop pseudo/protocol/hop-by-hop headers, as in Helidon today).
  - `ServerCall` state machine: open → deliver messages → half-close → complete/fail; single-request enforcement
    for unary/server-streaming; truncated-message detection; serialized delivery to the app request pipeline
    (`SerializedRequestPipeline` moved); terminal-state guarantees (exactly one trailer, `onError` after
    `onNext` returns).
  - A `ServerStreamTransport` interface the adapter implements: `sendHeaders`, `sendMessage(frame)`,
    `sendTrailers(status, message)`, `reset`, `closeConnection`, `requestMore(bytes)` (inbound flow control),
    `isWritable`/writability callback, `executor`.
  - `RequestOptions` implementation built from a transport-neutral headers view.
- `…common.web` — gRPC-Web core: CORS/origin checks, preflight, text/base64 mode, trailer-frame encoding, method-type
  rejection, concurrent-call admission and lifetime limits. Helidon's `PbjGrpcWebService` keeps its public API but
  delegates; it keeps its blocking thread model.
- `…common.client` — `ClientCall` state machine: request headers (metadata validation, no `grpc-` keys),
  encoding, framing, reply deframing/decompression/parse, status/trailer handling, `clientEndStreamReceived`,
  error mapping to `GrpcException`, cancel and deadline. Adapter interface `ClientStreamTransport`.
- `…common.metrics` — `GrpcMetrics` listener SPI (§7.8), with a no-op default.

Each adapter keeps only transport-specific code. The Helidon public API (`PbjRouting`, `PbjConfig`,
`PbjGrpcServiceConfig`, `PbjGrpcWebService`, `PbjGrpcClient`, `PbjGrpcClientConfig`) **does not change**.

### 6.3 Intentional Helidon behaviour changes (decided)

Both transports use the shared cores, so they behave the same. Where Helidon differs today, Helidon moves to the new
behaviour (decision: best result, one behaviour everywhere):
- **Client stream reset / disconnect on the server:** the app request pipeline gets `onError(GrpcException(CANCELLED))`
  (was `onComplete()`), and the app's response `Flow.Subscription` is cancelled (§7.4). BN #3825 is fixed on Helidon
  too, as far as Helidon's SPI reports resets and disconnects.
- **Client `close()`:** every open call's reply pipeline gets `onError(GrpcException(CANCELLED))` (was: connection
  dropped with no per-call signal).
- **Deadline after the client half-closed:** only the app's response subscription is cancelled; the request pipeline
  (already completed) is not sent `onError` (was: always `onError(DEADLINE_EXCEEDED)`).
- **`open()` throwing a non-gRPC exception:** clients now see `UNKNOWN` in well-formed trailers (was a malformed
  second HEADERS frame that grpc-java reported as `INTERNAL`).
- **Request message over the size limit:** `RESOURCE_EXHAUSTED` (gRPC convention; was `INVALID_ARGUMENT`).
- **Client reply errors are always `GrpcException`:** transport failure → `UNAVAILABLE` (cause attached), reply parse
  failure → `INTERNAL`, malformed `grpc-status` → `UNKNOWN`; a missing `grpc-message` gives a null message (was `""`).
  Server end-of-stream now also calls `clientEndStreamReceived()` on the client's reply pipeline. (Matches §8.)
Helidon tests that assert the old behaviour are updated. Release notes call out the change for apps that relied on
`onComplete()` after a reset. Helidon's client still connects once and does not reconnect (transport-specific, §8).

## 7. Netty server (`pbj-grpc-netty`)

### 7.1 Public API (shape; names are the builder's call)

```java
PbjNettyServer server = PbjNettyServer.builder()
    .eventLoops(NettyEventLoops.shared(...))   // optional; default: owned, auto transport
    .listener(PbjListener.builder("plain")
        .bind(new InetSocketAddress(50211))
        .service(cryptoService, serviceConfig)            // ServiceInterface + per-service options
        .service(tokenService)
        .httpRoute("/healthz/livez", healthHandler)       // plain HTTP GET routes (§7.7)
        .grpcWeb(PbjGrpcWebConfig.builder()...)           // optional (§7.7)
        .tls(PbjTlsConfig.fromPem(crt, key).protocols(...).ciphers(...).clientAuth(NONE|OPTIONAL|REQUIRE))
        .http2(Http2Settings...)                          // window, frame, header list, streams …
        .socket(SocketSettings...)                        // backlog, nodelay, rcvbuf, sndbuf, max connections
        .connection(ConnectionSettings...)                // keepalive, permit keepalive, max age/grace, idle
        .build())
    .listener(...)
    .metrics(grpcMetrics)
    .build();
server.start();            // binds all listeners; throws on bind failure (caller does retries, as CN does)
server.port("plain");      // actual bound port
server.stop(Duration);     // GOAWAY → drain until timeout → force close; shuts down owned event loops
```

- A **listener** is one bound socket with its own services, routes, TLS and settings. CN builds three; BN builds one
  per port.
- Config objects are plain immutable Java builders (no Helidon config blueprints, no annotation processing).
- Defaults follow standard gRPC/Netty choices, and are documented per setting. Any setting both nodes care about must
  be configurable.

### 7.2 Threads and event loops
- Netty 4.2 `MultiThreadIoEventLoopGroup` with an `IoHandlerFactory` picked by `NettyTransport` = `AUTO` (io_uring →
  epoll → kqueue → NIO, by availability), or fixed `NIO`/`EPOLL`/`IO_URING`/`KQUEUE`. Acceptor and worker thread
  counts are configurable (0 = Netty default).
- Event loop groups can be **shared** between listeners, servers and clients (CN runs three servers and several
  clients). Groups passed in by the caller are not shut down by `stop()`.
- Allocator: Netty's default pooled allocator (4.2 adaptive), overridable.

### 7.3 Where application callbacks run (per service, overridable per listener)
- `DIRECT`: all `Pipeline` calls into the app happen on the connection's event loop. Lowest latency. The app must not
  block. **CN uses this.**
- `OFFLOAD(Executor)`: calls for each stream are serialized onto the given executor (a per-stream serial queue; never
  two callbacks for one stream at once, always in order). Blocking is allowed. **BN uses this.**
- **Default: `OFFLOAD` on a PBJ-owned platform-thread pool, one per server, shared by all its listeners, services,
  plain routes and gRPC-Web** (my call: safe for code written for Helidon, which allows blocking). The pool grows on
  demand (cached, idle threads retire) so a stream that parks holds one thread without stalling others, with a
  configurable cap (default: large, e.g. 4096). Past the cap, callbacks queue in their stream's serial queue; a
  `GrpcMetrics` event reports saturation. Callers can pass their own `Executor` per server, listener or service.
  Virtual threads are not used by default (Hiero has had problems with them), but any `Executor` can be passed in.
  `DIRECT` is opt-in.

### 7.4 Request path, backpressure and cancellation
- Inbound DATA → per-stream `GrpcDeframer` working on the `ByteBuf` without copying where a whole message is in one
  buffer. Each message becomes one `Bytes` (the API requires it). Decompression, if any, goes through the bounded
  `Decompressor`.
- **Inbound flow control is tied to the app.** HTTP/2 window credit for a message (`Http2LocalFlowController
  .consumeBytes`) is returned only after the app's `onNext` for that message returns. A slow or parking app (BN's
  publisher) therefore slows the client through standard HTTP/2 flow control, without blocking the event loop or
  buffering without limit. In `DIRECT` mode this is immediate.
- **Partly received messages** (`InboundCredit` in `pbj-grpc-common`, used by both Netty modules). The bytes of a
  message still arriving are credited at once while no complete message is waiting for the app, as grpc-java does,
  so a message larger than the HTTP/2 window can arrive. While a complete message waits for the app they are held
  back too, and credited once the app catches up. Backpressure is kept, because credit for complete messages is
  returned only after `onNext`; at most about one window is buffered besides the message being assembled.
- **Outbound:** the response `Pipeline` encodes the 5-byte prefix + payload into a pooled `ByteBuf` (one copy from
  `Bytes`) and writes via the encoder. Calls from non-event-loop threads are handed to the event loop.
  - **Backpressure:** if the stream's pending outbound bytes are above a high-water mark, `onNext` from a
    **non-event-loop thread blocks** until writable or until `writeTimeout` passes, then fails that stream only
    (RST_STREAM CANCELLED, app notified). `onNext` on the event loop never blocks; it queues, and fails the stream if
    the queue exceeds a hard limit. (BN's subscriber writes from its own thread, so this gives it real backpressure.)
- **Cancellation reaches the app.** On RST_STREAM from the client, connection close (including idle/age), GOAWAY
  covering the stream, or deadline expiry:
  - if the request side is still open, the app request pipeline gets `onError(GrpcException(CANCELLED or
    DEADLINE_EXCEEDED))`;
  - the `Flow.Subscription` the app handed to the response pipeline via `onSubscribe` is `cancel()`led;
  - further `onNext` calls on the response pipeline are ignored (not thrown), as in Helidon.
  This fixes BN #3825 for half-closed server-streaming calls.
- Resets affect only their own stream; the connection stays up (§3).

### 7.5 Connection management
- HTTP/2 settings from config: `initialWindowSize`, `maxFrameSize`, `maxHeaderListSize`, `maxConcurrentStreams`
  (excess streams get `REFUSED_STREAM`), connection-level window.
- Netty's built-in decoder limits: `decoderEnforceMaxRstFramesPerWindow` (rapid reset),
  `decoderEnforceMaxConsecutiveEmptyDataFrames`, max header size, SETTINGS limits.
- Keepalive: server sends PINGs every `keepAliveTime`, closes after `keepAliveTimeout` with no ACK. Client pings more
  often than `permitKeepAliveTime` (and pings with no active calls, unless permitted) get GOAWAY
  `ENHANCE_YOUR_CALM`, as in grpc-java.
- `maxConnectionAge` (+ jitter) → graceful GOAWAY, then force close after `maxConnectionAgeGrace`.
  `maxConnectionIdle` → GOAWAY after no active streams for that long. Both default to off (infinite), so BN's
  long-lived subscribers are safe by default.
- `maxConnections` per listener: excess accepted sockets are closed immediately.
- Socket: backlog, `TCP_NODELAY`, `SO_KEEPALIVE`, `SO_RCVBUF` set on the **listening** socket (so it is inherited),
  `SO_SNDBUF` on child sockets, write-buffer water marks.

### 7.6 TLS and protocol detection
- `SslContextBuilder.forServer` from PEM files or a `KeyManagerFactory`; protocols and cipher list; ALPN `h2` and
  `http/1.1`; client auth NONE/OPTIONAL/REQUIRE with trust from PEM or a `TrustManagerFactory`. The peer certificate
  chain goes into `RequestOptions.remoteCertificateChain()`.
- Handshake timeout (configurable).
- Each listener is either plaintext or TLS (CN runs separate ports; no mixed port).
- **Plaintext:** check the first bytes. HTTP/2 preface → HTTP/2 (prior knowledge). Otherwise HTTP/1.1, with h2c
  upgrade support (`HttpServerUpgradeHandler`) for clients that upgrade (BN's client default).
- **TLS:** ALPN picks `h2` or `http/1.1`.

### 7.7 HTTP/1.1, plain routes and gRPC-Web
- **Plain routes** (for BN health): `httpRoute(pathOrPrefix, handler)` where the handler gets a small read-only
  request view (method, path, protocol version, headers) and returns status + content type + body. Served on HTTP/1.1
  and HTTP/2. On HTTP/1.1 the response may set `Connection: close`; on HTTP/2 connection headers are dropped, never
  thrown. Unknown paths: 404 `text/plain`. gRPC paths with a GET: 404 (BN tests check this). Handlers run on the
  listener's offload executor unless marked non-blocking.
- **gRPC-Web** over HTTP/1.1 and HTTP/2 using the shared core (§6.2): binary and text modes, CORS/preflight, origin
  allow-list, cookie forwarding opt-in, admission limit (`maxConcurrentCalls`), `defaultTimeout`/`maxTimeout`,
  trailers as a final `0x80` frame. Same defaults as Helidon's `PbjGrpcWebService`. Event-driven (no thread per
  call), using the same inbound/outbound flow control as §7.4.

### 7.8 Metrics
A `GrpcMetrics` listener SPI in common with no dependencies: call started (transport, service, method, metadata
view), message received/sent (bytes), call completed (status, duration), connection opened/closed, rejected (reason).
No-op by default. Called on the event loop, so implementations must be cheap. The Helidon server keeps its existing
Helidon metrics counters (unchanged behaviour). Whether it also calls this SPI is the builder's call.

## 8. Netty client (`pbj-grpc-client-netty`)

```java
PbjNettyGrpcClient client = PbjNettyGrpcClient.builder()
    .target(host, port)
    .tls(PbjClientTls.disabled() | .system() | .of(SSLContext / TrustManager) | .insecureTrustAll())
    .hostnameVerification(boolean)
    .priorKnowledge(true|false)                 // false = HTTP/1.1 → h2c upgrade (plaintext only)
    .authority(...).contentType(...)
    .encoding("zstd").acceptEncodings(...)
    .connectTimeout(...)
    .idleTimeout(...)                           // optional: fail a call after this long with no inbound data; default off
    .http2(window, maxFrameSize, maxHeaderListSize)
    .keepAlive(pingInterval, pingTimeout)
    .maxIncomingMessageSize(...)
    .eventLoops(shared or owned)
    .build();                                   // implements GrpcClient
```

- **Helidon `readTimeout` mapping:** in Helidon it only triggers a PING and never fails a call. In the Netty client
  liveness is the keepalive ping (`keepAlive(interval, timeout)`; a missing ACK fails the connection with
  UNAVAILABLE). `idleTimeout` is a separate, opt-in setting, off by default so quiet long-lived streams (BN subscribe,
  CN publish) are not killed.
- **One HTTP/2 connection per client**, opened lazily and reopened on next use after it fails. (Helidon's client
  connects once and never reconnects; this difference is client-transport-specific and stays.) Many concurrent
  calls are streams on it. Netty's single-threaded event loop owns HPACK, so the client is **safe to use from any
  number of threads**.
- `GrpcCall` is event-driven. `sendRequest` frames into a pooled `ByteBuf` and writes. From a non-event-loop thread it
  blocks while the stream is above the high-water mark (same rule as the server, bounded by a write timeout). Replies
  are deframed on the event loop and delivered to the caller's `Pipeline` on the event loop (`DIRECT`) or on an
  executor (`OFFLOAD`), configurable. **Default `OFFLOAD`** (same reasoning as the server).
- Trailers → `onComplete` (status OK) or `onError(GrpcException(status, message))`. Server END_STREAM →
  `clientEndStreamReceived()`. Connection loss → `onError(UNAVAILABLE)`.
- `close()` cancels every open call (RST_STREAM), then closes the connection; pipelines get `onError(CANCELLED)`.
- Also implements the `GrpcCall.cancel()` and deadline additions (§9).

## 9. Small runtime API additions (part 1)

Needed by CN's CLPR client; source- and binary-compatible (default methods):
- `GrpcCall.cancel()` — RST_STREAM CANCELLED, reply pipeline gets `onError(GrpcException(CANCELLED))`. Default
  implementation in the interface: `throw new UnsupportedOperationException()`. Implemented by both Netty and
  Helidon clients.
- **Per-call deadline:** add `GrpcClient.createCall(..., Duration deadline)` overload (default: no deadline,
  delegates to the existing method). Sends `grpc-timeout` and fails the call with `DEADLINE_EXCEEDED` locally when it
  expires. Implemented by both clients.

Nothing else in the runtime API or generated code changes in part 1. Generated client stubs keep their `GrpcCall`
private, so callers needing `cancel()` or a deadline (CN's CLPR client) call `GrpcClient.createCall` directly. BN's
subscribe client already does this, and CLPR today uses a hand-written raw-bytes method descriptor, so this matches
how it works now. Wiring cancel/deadline through generated stubs is deferred (my call).

## 10. Allocation and latency (part 1), and what is left for part 2

Part 1 rules:
- No thread per call or per connection; no blocking on the event loop.
- Pooled `ByteBuf` for all network I/O. Release discipline is checked in tests with Netty's
  `ResourceLeakDetector` at `PARANOID`.
- No per-frame objects (approach B). Per-stream state is one object, plus the deframer.
- Header names and common values are pre-built `AsciiString` constants. Status trailers for common codes are
  pre-built.
- Fewest copies: inbound copies once into a `Bytes` per message (required by the API). Outbound copies once from
  `Bytes` into a `ByteBuf`.
- Batched flushes: flush once per event-loop read batch / write burst (`FlushConsolidationHandler` or our own
  flush-on-read-complete), not once per message.
- `RequestOptions.metadata()` map is built lazily, only if the app asks for it.

Part 2 (separate PR, not designed here): API paths that avoid the per-message `Bytes` and per-call objects, e.g. a
raw handler that reads from and writes into reusable `BufferedData`/`ByteBuf` (what CN does today with ThreadLocal
buffers). **Part 1 must keep the shared server/client cores' transport interfaces narrow enough that a buffer-level
API can be added without redesign.**

## 11. Testing and verification
- **Unit tests** in common for the moved state machines (port existing Helidon tests: `PbjProtocolHandlerTest`,
  `GrpcTimeoutTest`, `SerializedRequestPipelineTest`, `PbjMethodRouteTest`, gRPC-Web hardening/lifecycle tests,
  `PbjGrpcCallTest`), and in each Netty module using `EmbeddedChannel` and a real loopback server.
- **All existing Helidon tests pass unchanged** after the refactor.
- **Integration tests** (`pbj-integration-tests`): parameterize the existing gRPC suites (`GrpcClientComprehensiveTest`,
  `GrpcMethodTypeTest`, `GrpcCompressionTest`, `PbjGrpcMetadataTest`, `GrpcCloseClientConnectionTest`,
  `DyingServerTest`, TCP info) over the matrix **server ∈ {Helidon, Netty} × client ∈ {Helidon, Netty, io.grpc}**,
  plus the Google io.grpc server with the Netty client. (io.grpc is used only in tests, to check wire
  compatibility.)
- **Netty-specific tests:** cancellation reaching the app (half-closed server stream, RST, disconnect, idle/age
  GOAWAY); reset isolation (helidon#12771 scenario); inbound backpressure with a parking handler; outbound blocking
  with a slow reader; keepalive and ping abuse; max connections; h2c upgrade and prior knowledge; ALPN; mTLS peer
  certificates; plain routes over HTTP/1.1 and HTTP/2 with `Connection: close`; gRPC-Web over both.
- **Benchmarks:** extend `PbjGrpcBench` / `TestBlockGrpcBench` with a Netty transport, and compare Netty vs Helidon vs
  io.grpc for latency (p50/p99), throughput and `-prof gc` bytes/op. Run on the EPYC benchmark host.
- `./gradlew qualityGate` in `pbj-core`; `./gradlew build` in `pbj-integration-tests`.

## 12. Documentation
New READMEs for both modules; update `docs/architecture.md` (gRPC section, module graph, "No `io.grpc` dependency"),
`docs/usage-guide.md` (Netty server/client examples, choosing a transport), and a BN/CN migration guide mapping each
Helidon / grpc-netty setting to its Netty-transport equivalent.

## 13. Delivery
Developed on `feature/netty-grpc` in stages, each building and passing tests:
1. Runtime API additions (§9) and extracting the shared code into `pbj-grpc-common`, with Helidon refactored onto it.
2. Netty server: native gRPC.
3. Netty client.
4. Netty server: plain HTTP routes and gRPC-Web.
5. Integration test matrix, benchmarks, docs.
Stage 1 is the riskiest and could be its own PR if the reviewers prefer.

## 14. Decisions made in design (please check)
- Decided with the user: Helidon adopts the new cancel/close behaviour (§6.3).
- Default callback mode is `OFFLOAD` on a PBJ-owned, on-demand platform pool (one per server, capped, queue past the
  cap) for both server and client; `DIRECT` is opt-in (§7.3, §8).
- Client liveness is keepalive PING; idle-call timeout is opt-in and off by default (§8).
- Generated stubs don't change; `cancel()`/deadline are reached via `GrpcClient.createCall` (§9).
- Idle/age connection limits off by default (§7.5).
- Response `onNext` after cancel is ignored, not thrown (matches Helidon).
- Client keeps one HTTP/2 connection per client, reconnecting lazily; no connection pool (§8).
- `GrpcCall.cancel()` default throws `UnsupportedOperationException` for third-party implementations (§9).
- Plain configuration builders, no Helidon-style config blueprints.
- Inbound credit for a partly received message is returned while no complete message is waiting for the app, so
  messages larger than the HTTP/2 window can arrive; credit for complete messages still waits for `onNext`, so
  backpressure is kept (§7.4, `InboundCredit`).

## 15. Left to the builder
Class and package names; exact default values not fixed above (following gRPC/Netty conventions); internal
structure of the shared cores; how the Helidon adapters call the metrics SPI; test organisation.
