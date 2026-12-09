# Netty Transport for PBJ gRPC — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a Netty 4.2 HTTP/2 transport (server + client) for PBJ gRPC, sharing transport-neutral logic with the
refactored Helidon transport, with everything Hiero Block Node and Consensus Node need.

**Architecture:** Move protocol logic (header handling, per-call state machine, gRPC-Web core, client call core,
metrics SPI) into `pbj-grpc-common` behind small transport interfaces. Helidon modules become adapters over it. Two
new modules, `pbj-grpc-netty` and `pbj-grpc-client-netty`, adapt the same cores onto Netty's
`Http2ConnectionHandler` + `Http2FrameListener` (one handler per connection, no child channels).

**Tech Stack:** Java 25 JPMS, Gradle 9 (hiero gradle plugins, module deps inferred from `module-info.java`), Netty
4.2.21 (`netty-bom` already in `hiero-dependency-versions`), JUnit 5, AssertJ, io.grpc (tests only).

**Spec:** `docs/superpowers/specs/2026-12-08-netty-grpc-transport-design.md` — read it before any task. Section
numbers (§) below refer to it.

## Global Constraints

- No `io.grpc` / `grpc-netty` dependency in any **main** source set. io.grpc allowed in tests only.
- Netty modules allowed in main code: `io.netty.common`, `io.netty.buffer`, `io.netty.transport`, `io.netty.resolver`,
  `io.netty.codec`, `io.netty.codec.compression`, `io.netty.codec.http`, `io.netty.handler`, `io.netty.codec.http2`;
  `requires static` only: `io.netty.transport.classes.epoll`, `io.netty.transport.classes.io_uring`,
  `io.netty.transport.classes.kqueue`.
- `pbj-grpc-common` must not depend on Helidon or Netty.
- Public Helidon API (`PbjRouting`, `PbjConfig`, `PbjGrpcServiceConfig`, `PbjGrpcWebService`, `PbjGrpcClient`,
  `PbjGrpcClientConfig`) keeps its signatures.
- Intentional behaviour change on both transports (§6.3): client RST/disconnect → app request pipeline
  `onError(GrpcException(CANCELLED))` and app response `Flow.Subscription.cancel()`; client `close()` → every open
  call gets `onError(GrpcException(CANCELLED))`. Old-behaviour Helidon tests are updated, nothing else.
- Never block a Netty event loop. Netty `ByteBuf`s are always released (tests run with
  `-Dio.netty.leakDetection.level=PARANOID` and fail on leak logs).
- Default callback mode `OFFLOAD` on a per-server cached platform pool, cap 4096, queue past cap (§7.3).
- Idle/age connection limits default off; client `idleTimeout` default off (§7.5, §8).
- Max line length 120; SPDX header `// SPDX-License-Identifier: Apache-2.0` on every file; run `./gradlew
  spotlessApply` before every commit.
- All commit messages end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Build/test from `pbj-core`: `./gradlew :<module>:test`; quality: `./gradlew qualityGate`. Integration:
  `cd pbj-integration-tests && ./gradlew build`.

## Review Focus

1. A client that resets a stream mid-way through a **server-streaming** call that already half-closed (BN subscriber):
   app must see subscription `cancel()` within 1 s and later `onNext` must be a silent no-op. → Task 8 test
   `halfClosedServerStreamCancelledOnReset`.
2. Two streams on one connection, the **older** one reset after the newer one opened (helidon#12771): the newer one must
   finish OK. → Task 8 test `resetOfOlderStreamDoesNotAffectNewer`.
3. App `onNext` that **parks** 200 ms per message on a bidi stream in `OFFLOAD` mode while another connection does
   unary calls: unary p99 must stay < 50 ms (event loop not blocked). → Task 8 test `parkingHandlerDoesNotStallOthers`.
4. Response written from an **app thread** faster than a slow client reads: writer blocks (bounded memory), then
   resumes; no OOM, no lost message. → Task 8 test `slowReaderBlocksAppWriter`.
5. One `PbjNettyGrpcClient` used by **32 threads** concurrently for 1000 unary calls each: all succeed (no HPACK
   corruption). → Task 12 test `concurrentCallsFromManyThreads`.

---

## File Structure

```
pbj-core/pbj-runtime/src/main/java/com/hedera/pbj/runtime/grpc/
  GrpcCall.java                       (modify: + cancel())
  GrpcClient.java                     (modify: + createCall(..., Duration deadline))
pbj-core/pbj-grpc-common/src/main/java/com/hedera/pbj/grpc/common/
  GrpcHeaderNames.java                (new: lower-case header name constants)
  server/GrpcTimeout.java             (moved from helidon)
  server/SerializedRequestPipeline.java (moved from helidon, public)
  server/GrpcRequestOptions.java      (moved from helidon, public record)
  server/GrpcRequestHeaders.java      (new: transport-neutral read-only header view interface)
  server/GrpcServerHeaders.java       (new: content type, encodings, metadata filtering helpers)
  server/GrpcRouter.java              (new: path → service/method lookup)
  server/ServerStreamTransport.java   (new: adapter interface)
  server/GrpcServerCall.java          (new: per-call state machine)
  server/DeadlineScheduler.java       (new: functional interface)
  metrics/GrpcMetrics.java            (new: listener SPI, NOOP)
  web/GrpcWebCors.java                (new: origin/CORS policy)
  web/GrpcWebCodec.java               (new: text/binary body + trailer frame encoding)
  web/GrpcWebLimits.java              (new: admission + lifetime config/limiter)
  client/ClientStreamTransport.java   (new: adapter interface)
  client/GrpcClientCall.java          (new: client call state machine; implements GrpcCall)
  client/GrpcClientCallConfig.java    (new: record of per-client call settings)
pbj-core/pbj-grpc-helidon/…           (refactor onto common; keep public API)
pbj-core/pbj-grpc-client-helidon/…    (refactor onto common; + cancel/deadline)
pbj-core/pbj-grpc-netty/              (new module com.hedera.pbj.grpc.netty)
  src/main/java/module-info.java
  src/main/java/com/hedera/pbj/grpc/netty/
    PbjNettyServer.java               (builder, start/stop/port)
    PbjListener.java                  (listener config + builder)
    NettyTransport.java               (enum AUTO/NIO/EPOLL/IO_URING/KQUEUE)
    NettyEventLoops.java              (shared/owned groups; transport selection)
    CallbackMode.java                 (DIRECT / OFFLOAD(Executor))
    Http2Settings.java, SocketSettings.java, ConnectionSettings.java, PbjTlsConfig.java (records + builders)
    HttpRouteHandler.java, HttpRouteRequest.java, HttpRouteResponse.java (plain routes)
    PbjGrpcWebConfig.java             (gRPC-Web options, mirrors Helidon builder)
    internal/ProtocolDetector.java    (preface vs HTTP/1.1; ALPN)
    internal/GrpcHttp2Handler.java    (Http2ConnectionHandler + Http2FrameListener)
    internal/NettyServerStream.java   (ServerStreamTransport over Http2Stream)
    internal/SerialExecutor.java      (per-stream serial queue over an Executor)
    internal/KeepAliveManager.java, internal/ConnectionLimiter.java, internal/MaxConnectionAgeHandler.java
    internal/Http1Handler.java        (plain routes + gRPC-Web over HTTP/1.1)
    internal/NettyHeaders.java        (GrpcRequestHeaders over Http2Headers/HttpHeaders)
pbj-core/pbj-grpc-client-netty/       (new module com.hedera.pbj.grpc.client.netty)
  src/main/java/com/hedera/pbj/grpc/client/netty/
    PbjNettyGrpcClient.java           (builder; implements GrpcClient)
    PbjClientTls.java                 (disabled/system/of(SSLContext)/of(TrustManagerFactory)/insecureTrustAll)
    internal/ClientConnection.java    (lazy connect, reconnect, Http2 client handler)
    internal/NettyClientStream.java   (ClientStreamTransport)
```

---

## Stage 1 — Runtime API additions and shared code

### Task 1: Runtime API: `GrpcCall.cancel()` and call deadline

**Files:**
- Modify: `pbj-core/pbj-runtime/src/main/java/com/hedera/pbj/runtime/grpc/GrpcCall.java`
- Modify: `pbj-core/pbj-runtime/src/main/java/com/hedera/pbj/runtime/grpc/GrpcClient.java`
- Test: `pbj-core/pbj-runtime/src/test/java/com/hedera/pbj/runtime/grpc/GrpcClientDefaultsTest.java`

**Interfaces:**
- Produces: `default void GrpcCall.cancel()` (throws `UnsupportedOperationException`);
  `default <Req, Rep> GrpcCall<Req, Rep> GrpcClient.createCall(String fullMethodName, Codec<Req> requestCodec,
  Codec<Rep> replyCodec, Pipeline<Rep> pipeline, Map<String,String> metadata, @Nullable Duration deadline)` — default
  delegates to the 5-arg method when `deadline == null`, otherwise throws `UnsupportedOperationException`.

- [ ] **Step 1:** Write `GrpcClientDefaultsTest`: `cancelDefaultThrows` (anonymous `GrpcCall` → `cancel()` throws
  UOE); `createCallWithNullDeadlineDelegates` (stub client records the 5-arg call); `createCallWithDeadlineDefaultThrows`.
- [ ] **Step 2:** Run `./gradlew :pbj-runtime:test --tests "*GrpcClientDefaultsTest"` → compile failure.
- [ ] **Step 3:** Add the two default methods with javadoc (cancel: "RST_STREAM CANCELLED; reply pipeline receives
  `onError(GrpcException(CANCELLED))`"; deadline: "sends `grpc-timeout`; fails locally with DEADLINE_EXCEEDED").
- [ ] **Step 4:** Re-run → PASS.
- [ ] **Step 5:** `spotlessApply`, commit `feat(runtime): add GrpcCall.cancel and per-call deadline`.

### Task 2: Move shared server helpers into `pbj-grpc-common`

**Files:**
- Move (git mv) from `pbj-grpc-helidon/src/main/java/com/hedera/pbj/grpc/helidon/` to
  `pbj-grpc-common/src/main/java/com/hedera/pbj/grpc/common/server/`: `GrpcTimeout.java`,
  `SerializedRequestPipeline.java`, `GrpcRequestOptions.java` (make each `public`).
- Move their tests (`GrpcTimeoutTest`, `SerializedRequestPipelineTest`) to `pbj-grpc-common/src/test/.../server/`.
- Create: `common/GrpcHeaderNames.java`, `common/server/GrpcRequestHeaders.java`, `common/server/GrpcServerHeaders.java`
- Test: `pbj-grpc-common/src/test/java/com/hedera/pbj/grpc/common/server/GrpcServerHeadersTest.java`
- Modify: `pbj-grpc-common/src/main/java/module-info.java` (export `…common.server`), Helidon imports.

**Interfaces:**
- Produces:
  - `GrpcHeaderNames`: `String` constants `GRPC_ENCODING="grpc-encoding"`, `GRPC_ACCEPT_ENCODING`, `GRPC_TIMEOUT`,
    `GRPC_STATUS`, `GRPC_MESSAGE`, `CONTENT_TYPE="content-type"`, `TE="te"`, `USER_AGENT`.
  - `interface GrpcRequestHeaders { @Nullable String get(String lowerCaseName); List<String> getAll(String
    lowerCaseName); void forEach(BiConsumer<String,String> action); }` (names are lower-case, pseudo-headers excluded
    from `forEach`).
  - `final class GrpcServerHeaders` static methods:
    - `String normalizeContentType(@Nullable String ct)` → `APPLICATION_GRPC_PROTO` for `application/grpc` and
      `+proto`, `APPLICATION_GRPC_JSON` for `+json`, other `application/grpc*` unchanged; otherwise throws
      `UnsupportedContentTypeException` (new, extends `RuntimeException`, maps to HTTP 415).
    - `GrpcCompression.Decompressor requestDecompressor(GrpcRequestHeaders h)` → throws
      `GrpcException(UNIMPLEMENTED, "Unsupported gRPC request encoding")`.
    - `String responseEncoding(GrpcRequestHeaders h, String preferred)`.
    - `Map<String,String> metadata(GrpcRequestHeaders h)` — same filtering as Helidon today (drops `grpc-*`), returns
      unmodifiable map; duplicates joined with `,` as Helidon `Header::values` does.
    - `String acceptEncodingHeader(Set<String> acceptEncodings)` → `"identity"` when empty, else comma-joined.

- [ ] **Step 1:** Write `GrpcServerHeadersTest` with assertions: `normalizeContentType("application/grpc")` ==
  `"application/grpc+proto"`; `"application/grpc+json"` → `"application/grpc+json"`; `"application/grpc+custom"`
  unchanged; `"text/plain"` and `null` throw `UnsupportedContentTypeException`; unknown `grpc-encoding: br` throws
  `GrpcException` with status `UNIMPLEMENTED`; metadata of `{x-user-agent:a, grpc-timeout:1S}` == `{x-user-agent:a}`;
  `acceptEncodingHeader(Set.of())` == `"identity"`.
- [ ] **Step 2:** Run `./gradlew :pbj-grpc-common:test` → fails (classes missing).
- [ ] **Step 3:** `git mv` the three classes + tests, fix packages, implement new classes, update Helidon
  `PbjProtocolHandler`/`PbjGrpcWebService` to use `GrpcServerHeaders` via a Helidon `GrpcRequestHeaders` adapter
  (`HelidonRequestHeaders`, package-private in helidon).
- [ ] **Step 4:** Run `./gradlew :pbj-grpc-common:test :pbj-grpc-helidon:test` → all PASS.
- [ ] **Step 5:** Commit `refactor(grpc): move transport-neutral server helpers to pbj-grpc-common`.

### Task 3: Server call core (`GrpcServerCall`), router and metrics SPI

**Files:**
- Create: `common/server/ServerStreamTransport.java`, `common/server/GrpcServerCall.java`,
  `common/server/GrpcRouter.java`, `common/server/DeadlineScheduler.java`, `common/metrics/GrpcMetrics.java`
- Test: `pbj-grpc-common/src/test/java/com/hedera/pbj/grpc/common/server/GrpcServerCallTest.java`,
  `GrpcRouterTest.java`, test helper `FakeServerStreamTransport.java`

**Interfaces:**
- Produces:
  ```java
  public interface ServerStreamTransport {
      void sendHeaders(String contentType, String encoding, String acceptEncoding); // :status 200 + grpc headers
      void sendMessage(Bytes framedMessage);       // already 5-byte framed; may block per transport rules
      void sendTrailers(GrpcStatus status, @Nullable String message, boolean trailersOnly, int httpStatus);
      void reset();                                // RST_STREAM CANCELLED
      void closeConnection();
      void messageConsumed(int wireBytes);         // inbound flow-control credit
      Executor callbackExecutor();                 // DIRECT → Runnable::run; OFFLOAD → per-stream SerialExecutor
  }
  public interface DeadlineScheduler { Cancellable schedule(long delayNanos, Runnable task);
      interface Cancellable { void cancel(); } }
  public interface GrpcMetrics {
      GrpcMetrics NOOP = new GrpcMetrics() {};
      default void callStarted(String transport, String service, String method) {}
      default void callRejected(String transport, String service, String method, RejectReason reason) {}
      default void callCompleted(String transport, String service, String method, GrpcStatus status, long nanos) {}
      default void messageReceived(String transport, String service, String method, int bytes) {}
      default void messageSent(String transport, String service, String method, int bytes) {}
      default void deadlineExceeded(String transport, String service, String method) {}
      default void connectionOpened(String transport) {}
      default void connectionClosed(String transport) {}
      default void executorSaturated(String transport) {}
      enum RejectReason { BAD_CONTENT_TYPE, UNSUPPORTED_ENCODING, NOT_FOUND, BAD_REQUEST, OPEN_FAILED, OVERLOADED }
  }
  public final class GrpcRouter {
      public static Builder builder();   // .service(ServiceInterface, GrpcServiceOptions)
      public @Nullable Route lookup(CharSequence path); // "/pkg.Service/Method"; zero-alloc on hit (pre-built map
                                                         // keyed by full path String; CharSequence compared via
                                                         // AsciiString-agnostic hash of a reused key holder is the
                                                         // builder's call)
      public record Route(ServiceInterface service, ServiceInterface.Method method, GrpcServiceOptions options,
                          String serviceName, String methodName) {}
  }
  public record GrpcServiceOptions(String encoding, Set<String> acceptEncodings, int maxMessageSizeBytes,
                                   Map<String,Integer> methodMaxMessageSizeBytes, // per-method override (CN jumbo)
                                   @Nullable Executor executor /* null = listener/server default;
                                                                  DIRECT_EXECUTOR = run on transport thread */) {
      public static final Executor DIRECT_EXECUTOR = Runnable::run;
      public static final GrpcServiceOptions DEFAULT; // identity, decompressor names, 10 KiB, {}, null
      public int maxMessageSizeBytesFor(String methodName);
  }
  public final class GrpcServerCall implements Pipeline<Bytes> {   // the "responses" pipeline handed to open()
      public GrpcServerCall(GrpcRouter.Route route, GrpcRequestHeaders headers, String transportName,
          @Nullable String authority, @Nullable SocketAddress remote, Optional<Certificate[]> peerCerts,
          ServerStreamTransport transport, DeadlineScheduler scheduler, GrpcMetrics metrics);
      public void start();                                 // validate headers, send headers, schedule deadline, open()
      public void onData(GrpcDeframer.Input data, boolean endOfStream);
      public void onCancel(GrpcStatus status);             // client RST, disconnect, GOAWAY: CANCELLED
      public boolean isCompleted();
  }
  ```
- Behaviour to port from `PbjProtocolHandler` (read it): content-type → 415 trailers-only with
  `INVALID_ARGUMENT`-free behaviour as today; encoding → UNIMPLEMENTED trailers-only; single-request enforcement for
  UNARY/SERVER_STREAMING; truncated message → INVALID_ARGUMENT; deadline measured from header receipt; pending deadline
  delivered after open returns; exactly one terminal trailer; `onNext` after completion ignored; `onError(GrpcException)`
  → its status + message; other `Throwable` → INTERNAL; `open()` throwing `GrpcException` → trailers-only with status;
  other exception → UNKNOWN. `RequestOptions.metadata()` is a lazy unmodifiable map computed from the headers on first
  access (spec §10). App request pipeline wrapped in `SerializedRequestPipeline`; every app callback dispatched
  via `transport.callbackExecutor()`; `messageConsumed(wireBytes)` called after the app's `onNext` returns.
  `onSubscribe(subscription)` stores the app's subscription and calls `request(Long.MAX_VALUE)`; `onCancel` cancels it
  and sends `onError(GrpcException(status))` to the request pipeline if it has not completed.

- [ ] **Step 1:** Write `GrpcServerCallTest` using `FakeServerStreamTransport` (records calls; DIRECT executor) and a
  fake scheduler. Tests (each asserts exact transport calls and app callbacks):
  `unaryHappyPath` (headers, one message, OK trailers), `badContentTypeIs415TrailersOnly`,
  `unknownEncodingIsUnimplemented`, `secondRequestOnUnaryIsInvalidArgument`, `truncatedMessageIsInvalidArgument`,
  `missingRequestOnUnaryEndOfStreamIsInvalidArgument`, `openThrowsGrpcExceptionGivesItsStatus`,
  `openThrowsRuntimeExceptionGivesUnknown`, `deadlineBeforeOpenReturnsIsDeliveredAfterOpen`,
  `deadlineSendsDeadlineExceededOnce`, `onErrorGrpcExceptionUsesItsStatus`, `onErrorOtherIsInternal`,
  `onlyOneTrailerEver` (complete + error + deadline race from 3 threads, 1000 iterations),
  `onNextAfterCompleteIsIgnored`, `cancelNotifiesRequestPipelineAndCancelsSubscription`,
  `halfClosedServerStreamCancelledOnReset` (request pipeline completed → only subscription cancel, no `onError` on
  request), `messageConsumedCalledAfterOnNextReturns`, `metricsCalledForStartAndComplete`,
  `perMethodMaxMessageSizeApplied` (method override 200 bytes: 150 ok, 250 → RESOURCE_EXHAUSTED),
  `metadataNotBuiltUnlessRequested`.
  `GrpcRouterTest`: lookup hit/miss, `/` and malformed paths miss, two services with same method name.
- [ ] **Step 2:** Run `./gradlew :pbj-grpc-common:test --tests "*GrpcServerCallTest" --tests "*GrpcRouterTest"` → fail.
- [ ] **Step 3:** Implement. Pre-build headers/status constants; no per-message allocations beyond the `Bytes` the
  deframer produces.
- [ ] **Step 4:** Re-run → PASS.
- [ ] **Step 5:** Commit `feat(grpc-common): add transport-neutral server call core, router and metrics SPI`.

### Task 4: Refactor Helidon server onto `GrpcServerCall`

**Files:**
- Modify: `pbj-grpc-helidon/.../PbjProtocolHandler.java` (becomes adapter: implements `ServerStreamTransport`,
  forwards `init/data/rstStream` to `GrpcServerCall`), `PbjMethodRoute.java` (counters fed from a
  `HelidonGrpcMetrics implements GrpcMetrics`), `PbjRouting.java` (builds a `GrpcRouter` internally),
  `PbjProtocolSelector.java`, `DeadlineDetector.java` (implements `DeadlineScheduler`).
- Create: `pbj-grpc-helidon/.../HelidonGrpcMetrics.java`
- Test: existing `PbjProtocolHandlerTest`, `PbjTest`, `PbjNativeDeadlineIntegrationTest`, `PbjMethodRouteTest`.

**Interfaces:**
- Consumes: Task 3 `GrpcServerCall`, `ServerStreamTransport`, `GrpcRouter`, `GrpcMetrics`.
- Helidon callbacks run `DIRECT` (Helidon already gives each stream its own virtual thread); `messageConsumed` is a
  no-op (Helidon manages its own window).

- [ ] **Step 1:** Change the existing test(s) asserting `onComplete()` after `rstStream` to assert
  `onError(GrpcException)` with status `CANCELLED` and subscription cancel (§6.3). Add
  `PbjProtocolHandlerTest.rstCancelsAppSubscription`.
- [ ] **Step 2:** Run `./gradlew :pbj-grpc-helidon:test` → the changed tests fail.
- [ ] **Step 3:** Refactor. Delete code now living in common; keep metric names and tags unchanged.
- [ ] **Step 4:** Run `./gradlew :pbj-grpc-helidon:test` → all PASS.
- [ ] **Step 5:** Commit `refactor(grpc-helidon): run native gRPC on shared server call core`.

### Task 5: Shared gRPC-Web core

**Files:**
- Create: `common/web/GrpcWebCors.java`, `common/web/GrpcWebCodec.java`, `common/web/GrpcWebLimits.java`
- Modify: `pbj-grpc-helidon/.../PbjGrpcWebService.java` (delegate; public builder API unchanged; keeps its thread
  model), `pbj-grpc-common/module-info.java` (export `…common.web`).
- Test: `pbj-grpc-common/src/test/.../web/GrpcWebCorsTest.java`, `GrpcWebCodecTest.java`, `GrpcWebLimitsTest.java`;
  existing `PbjGrpcWebService*Test` must pass unchanged.

**Interfaces:**
- Produces:
  - `GrpcWebCors`: `static GrpcWebCors of(Set<String> allowedOrigins)` (validates per architecture.md: serialized
    http(s) origins or `*`; rejects paths, credentials, query, fragment, `null`); `boolean isAllowed(String origin)`;
    `void preflightHeaders(String origin, BiConsumer<String,String> out)`; `void responseHeaders(String origin,
    BiConsumer<String,String> out)`; `boolean varyOrigin()`.
  - `GrpcWebCodec`: `static boolean isGrpcWeb(String contentType)`, `static boolean isText(String contentType)`,
    `static byte[] trailerFrame(GrpcStatus status, @Nullable String message)`, `static String
    responseContentType(String requestContentType)`, plus a `Decoder` wrapping `Base64ChunkDecoder` +
    `GrpcDeframer`: `Decoder(boolean text, int maxMessageSize, Decompressor d, Consumer<Bytes> onMessage)`,
    `void add(byte[] b, int off, int len)`, `void finish()` (throws `GrpcException(INVALID_ARGUMENT)` on truncation),
    and `static byte[] encodeChunk(boolean text, byte[] framed)`.
  - `GrpcWebLimits`: record `(Duration defaultTimeout, Duration maxTimeout, int maxConcurrentCalls, boolean
    forwardCookies)` with `DEFAULTS` = (5 min, 1 h, 1024, false); `boolean tryAcquire()`, `void release()`,
    `long effectiveTimeoutNanos(@Nullable String grpcTimeoutHeader)`; `static Map<String,String>
    filterMetadata(GrpcRequestHeaders h, boolean forwardCookies)` (excludes protocol, routing, hop-by-hop, `grpc-*`,
    cookies unless forwarded — move the exact list from `PbjGrpcWebService`).

- [ ] **Step 1:** Write the three test classes by moving the matching pure-logic assertions out of
  `PbjGrpcWebServiceHardeningTest` (origin validation cases, cookie filtering, timeout clamping, trailer frame bytes
  `0x80` + length + `grpc-status:0\r\n`).
- [ ] **Step 2:** Run → fail.
- [ ] **Step 3:** Implement by extracting code from `PbjGrpcWebService`; make Helidon delegate.
- [ ] **Step 4:** Run `./gradlew :pbj-grpc-common:test :pbj-grpc-helidon:test` → PASS.
- [ ] **Step 5:** Commit `refactor(grpc): extract gRPC-Web core to pbj-grpc-common`.

### Task 6: Client call core and Helidon client refactor (+ cancel, deadline, close)

**Files:**
- Create: `common/client/ClientStreamTransport.java`, `common/client/GrpcClientCall.java`,
  `common/client/GrpcClientCallConfig.java`
- Modify: `pbj-grpc-client-helidon/.../PbjGrpcCall.java`, `PbjGrpcClient.java` (track open calls; `close()` cancels
  them; implement deadline overload), `module-info` of common (export `…common.client`).
- Test: `pbj-grpc-common/src/test/.../client/GrpcClientCallTest.java` (+ `FakeClientStreamTransport`); existing
  `PbjGrpcCallTest`, `PbjGrpcClientTest` (update close-behaviour assertions per §6.3).

**Interfaces:**
- Produces:
  ```java
  public record GrpcClientCallConfig(@Nullable String authority, String contentType, String encoding,
      Set<String> acceptEncodings, int maxMessageSizeBytes) {}
  public interface ClientStreamTransport {
      void sendHeaders(Iterable<Map.Entry<String,String>> headers);  // includes :path, te, content-type, grpc-*
      void sendMessage(Bytes framed, boolean endOfStream);           // may block per transport rules
      void halfClose();
      void cancel();                                                 // RST_STREAM CANCELLED
      Executor callbackExecutor();
      void messageConsumed(int wireBytes);
  }
  public final class GrpcClientCall<Req, Rep> implements GrpcCall<Req, Rep> {
      public GrpcClientCall(String fullMethodName, Codec<Req> reqCodec, Codec<Rep> repCodec, Pipeline<Rep> replies,
          Map<String,String> metadata, GrpcClientCallConfig cfg, @Nullable Duration deadline,
          DeadlineScheduler scheduler, ClientStreamTransport transport);
      public void start();                                  // validates metadata (no "grpc-" keys → IAE), sends headers
      public void onHeaders(GrpcRequestHeaders responseHeaders);
      public void onData(GrpcDeframer.Input data, boolean endOfStream);
      public void onTrailers(GrpcRequestHeaders trailers);  // grpc-status 0 → onComplete, else onError(GrpcException)
      public void onTransportError(GrpcStatus status, @Nullable Throwable cause); // e.g. UNAVAILABLE, CANCELLED
      // GrpcCall: sendRequest, completeRequests, cancel
  }
  ```
  End-of-stream from server → `replies.clientEndStreamReceived()` before `onComplete/onError`. Deadline → sends
  `grpc-timeout` (`GrpcTimeout` format, e.g. `"1500m"`), on expiry `transport.cancel()` + `onError(DEADLINE_EXCEEDED)`.
  `cancel()` → `transport.cancel()` + `onError(GrpcException(CANCELLED))`; exactly one terminal callback.

- [ ] **Step 1:** Write `GrpcClientCallTest`: `unaryRoundTrip`, `metadataWithGrpcPrefixRejected`,
  `serverErrorStatusMapsToGrpcException` (status 5 + message "nope" → NOT_FOUND, "nope"),
  `percentEncodedMessageDecoded`, `endStreamCallsClientEndStreamReceivedFirst`, `cancelGivesCancelledOnce`,
  `deadlineSendsTimeoutHeaderAndExpires`, `transportErrorGivesUnavailable`, `sendAfterCompleteRequestsThrows`
  (`IllegalStateException`), `compressedReplyDecompressed` (gzip), `oversizeReplyIsResourceExhausted`.
- [ ] **Step 2:** Run → fail.
- [ ] **Step 3:** Implement; refactor Helidon `PbjGrpcCall` to feed its receive loop into `GrpcClientCall` and
  implement `ClientStreamTransport` over `Http2ClientStream`. `PbjGrpcClient.close()` cancels open calls first.
  Update Helidon tests for new close behaviour; add `PbjGrpcClientTest.closeCancelsOpenCalls`.
- [ ] **Step 4:** Run `./gradlew :pbj-grpc-common:test :pbj-grpc-client-helidon:test` → PASS. Then
  `cd ../pbj-integration-tests && ./gradlew test --tests "*Grpc*"` → PASS (Helidon still works end to end).
- [ ] **Step 5:** Commit `refactor(grpc-client): shared client call core; add cancel, deadline, close semantics`.

## Stage 2 — Netty server

### Task 7: `pbj-grpc-netty` module, configuration, event loops, listeners lifecycle

**Files:**
- Create module `pbj-core/pbj-grpc-netty/` (`build.gradle.kts` modelled on `pbj-grpc-helidon` minus annotation
  processors; `README.md`; `module-info.java` exporting `com.hedera.pbj.grpc.netty`), config classes listed in File
  Structure, `PbjNettyServer.java`, `NettyEventLoops.java`, `internal/ConnectionLimiter.java`.
- Modify: `pbj-core/gradle/aggregation/build.gradle.kts` (`published(project(":pbj-grpc-netty"))`).
- Test: `pbj-grpc-netty/src/test/java/com/hedera/pbj/grpc/netty/PbjNettyServerLifecycleTest.java`

**Interfaces:**
- Produces (records have `builder()` and `DEFAULT`):
  - `enum NettyTransport { AUTO, NIO, EPOLL, IO_URING, KQUEUE }`; `NettyEventLoops.owned(NettyTransport, int
    acceptorThreads, int workerThreads)`, `NettyEventLoops.shared(EventLoopGroup acceptor, EventLoopGroup worker,
    Class<? extends ServerChannel>, Class<? extends Channel>)`, `NettyTransport resolvedTransport()`, `void
    shutdownIfOwned(Duration)`. AUTO order: IO_URING, EPOLL, KQUEUE, NIO, each checked by class presence +
    `isAvailable()` via reflection-free `ModuleLayer`/`Class.forName` guarded `try`.
  - `Http2Settings(int initialWindowSize=1 MiB, int connectionWindowSize=1 MiB, int maxFrameSize=16384, int
    maxHeaderListSize=8192, int maxConcurrentStreams=Integer.MAX_VALUE, int maxRstFramesPerWindow=200, Duration
    rstWindow=30s, int maxConsecutiveEmptyDataFrames=2)`.
  - `SocketSettings(int backlog=1024, boolean tcpNoDelay=true, boolean keepAlive=true, int receiveBufferSize=0 (0 =
    OS), int sendBufferSize=0, int maxConnections=0 (0 = unlimited), int writeBufferLowWaterMark=32 KiB,
    int writeBufferHighWaterMark=64 KiB)`.
  - `ConnectionSettings(Duration keepAliveTime=null (off), Duration keepAliveTimeout=20s, Duration
    permitKeepAliveTime=5 min, boolean permitKeepAliveWithoutCalls=false, Duration maxConnectionAge=null, Duration
    maxConnectionAgeGrace=null, Duration maxConnectionIdle=null, Duration writeTimeout=10s,
    int maxPendingOutboundBytesPerStream=4 MiB)`. (TLS handshake timeout lives in `PbjTlsConfig`.)
  - `sealed interface CallbackMode permits Direct, Offload` with `CallbackMode.DIRECT`,
    `CallbackMode.offload(Executor)`, `CallbackMode.OFFLOAD_DEFAULT` (server-owned pool).
  - `PbjListener.builder(String name)`: `.bind(InetSocketAddress)`, `.service(ServiceInterface)`,
    `.service(ServiceInterface, GrpcServiceOptions)`, `.callbackMode(CallbackMode)`, `.tls(PbjTlsConfig)`,
    `.http2(Http2Settings)`, `.socket(SocketSettings)`, `.connection(ConnectionSettings)`, `.maxMessageSizeBytes(int)`
    (default `ServiceInterface.RequestOptions.DEFAULT_MAX_MESSAGE_SIZE_BYTES`), `.httpRoute(String, HttpRouteHandler)`
    (Task 13), `.grpcWeb(PbjGrpcWebConfig)` (Task 14).
  - `PbjNettyServer.builder()`: `.eventLoops(NettyEventLoops)`, `.listener(PbjListener)`, `.metrics(GrpcMetrics)`,
    `.callbackMode(CallbackMode)`, `.offloadPoolMaxThreads(int=4096)`, `.allocator(ByteBufAllocator)` (default
    `ByteBufAllocator.DEFAULT`), `.build()`; instance `start()` (binds all,
    throws `UncheckedIOException` on bind failure, unbinding any already bound), `int port(String listenerName)`,
    `boolean isRunning()`, `stop(Duration grace)` (GOAWAY, wait, force close, shut owned loops + pool).
- Defaults chosen to match grpc-java where it has one; document every default in javadoc.

- [ ] **Step 1:** Write `PbjNettyServerLifecycleTest`: `startOnEphemeralPortReportsPort`, `twoListenersTwoPorts`,
  `bindFailureUnbindsOthersAndThrows` (second listener on a port held by a `ServerSocket`), `stopReleasesPort`
  (can re-bind same port after stop), `autoTransportResolvesToAvailable` (on macOS/CI w/o natives → NIO),
  `maxConnectionsClosesExtraSockets` (maxConnections=2; third raw `Socket` reads EOF within 1 s), `sharedEventLoopsNotShutDown`.
- [ ] **Step 2:** Run `./gradlew :pbj-grpc-netty:test` → fail.
- [ ] **Step 3:** Implement. Child pipeline for now: `ConnectionLimiter` then a placeholder that closes the channel
  (replaced in Task 8). `SO_RCVBUF` via `option()` on the server bootstrap, `SO_SNDBUF`/`TCP_NODELAY` via
  `childOption()`.
- [ ] **Step 4:** Re-run → PASS.
- [ ] **Step 5:** Commit `feat(grpc-netty): add Netty server module, config, listeners and lifecycle`.

### Task 8: Native gRPC over HTTP/2 on Netty

**Files:**
- Create: `internal/ProtocolDetector.java` (plaintext: if first 24 bytes == HTTP/2 preface → HTTP/2, else HTTP/1.1
  pipeline placeholder until Task 13 → respond 505/close), `internal/GrpcHttp2Handler.java`,
  `internal/NettyServerStream.java`, `internal/SerialExecutor.java`, `internal/NettyHeaders.java`,
  `internal/ByteBufInput.java` (`GrpcDeframer.Input` over `ByteBuf`, reusable).
- Test: `pbj-grpc-netty/src/test/proto/greeter/*.proto` (copy from `pbj-grpc-helidon/src/test/proto/greeter`),
  `GreeterServiceImpl` test impl, `NettyGrpcServerTest.java` (io.grpc client, test-only), `NettyServerFlowControlTest.java`.
- Modify: `pbj-grpc-netty/build.gradle.kts` test deps (`io.grpc`, `io.grpc.stub`, `io.grpc.protobuf`, runtimeOnly
  `io.grpc.netty`, `com.google.protobuf`, assertj, junit params) — same as `pbj-grpc-helidon`.

**Interfaces:**
- Consumes: Task 3 core, Task 7 config.
- `GrpcHttp2Handler extends Http2ConnectionHandler implements Http2FrameListener`, built with
  `Http2ConnectionHandlerBuilder`-style subclass builder using `Http2Settings`
  (`initialSettings`, `decoderEnforceMaxRstFramesPerWindow`, `decoderEnforceMaxConsecutiveEmptyDataFrames`,
  `encoderEnforceMaxConcurrentStreams`). Stream state stored with `Http2Connection.PropertyKey`.
  `onHeadersRead` → `GrpcRouter.lookup(:path)`; miss → trailers-only `UNIMPLEMENTED` (HTTP 200) for `POST`, 404
  `text/plain` for non-POST; hit → `new GrpcServerCall(...)`, `start()`. `onDataRead` → `call.onData`; return `0`
  processed bytes (credit returned later through `messageConsumed` → `connection().local().flowController()
  .consumeBytes(stream, n)`, executed on the event loop). `onRstStreamRead` → `call.onCancel(CANCELLED)`;
  `channelInactive` and GOAWAY-covered streams → `onCancel(CANCELLED)` for every open call.
- `NettyServerStream implements ServerStreamTransport`: writes from non-event-loop threads use
  `eventLoop().execute`; outbound pending bytes counter per stream; non-EL `sendMessage` blocks (park with
  `LockSupport`, woken on write-complete / `channelWritabilityChanged` / `onWindowUpdate`) while pending >
  `maxPendingOutboundBytesPerStream`, failing after `writeTimeout` with `reset()` + `onCancel(CANCELLED)`;
  EL `sendMessage` never blocks and fails the stream if pending > 2× limit. Flush: write without flush, flush in
  `channelReadComplete` and at end of each executed outbound task batch.
- `SerialExecutor(Executor delegate)`: lock-free MPSC queue, runs tasks one at a time in order; reports saturation via
  `GrpcMetrics.executorSaturated` when the pool rejects (then retries on the caller's thread only if not an event
  loop, else re-queues with 1 ms delay).
- Offload pool: `ThreadPoolExecutor(0, max, 60s, SynchronousQueue)` with daemon threads named
  `pbj-grpc-<n>` and a `RejectedExecutionHandler` that puts the task on an unbounded overflow queue drained as threads
  free (queue past the cap).

- [ ] **Step 1:** Write `NettyGrpcServerTest` (io.grpc `ManagedChannel` plaintext to the Netty server, greeter from
  test protos via protoc stubs as in `pbj-grpc-helidon` tests):
  `unary`, `serverStreaming` (10 replies), `clientStreaming` (10 requests → 1 reply), `bidi` (echo 100),
  `unknownMethodIsUnimplemented`, `wrongContentTypeIs415` (raw Netty HTTP/2 client in test or `HttpClient` →
  status 415), `gzipRequestAndResponse`, `zstdRequestAndResponse` (custom io.grpc codec as helidon tests do, or
  skip if helidon tests don't — mirror what `PbjTest` covers), `metadataReachesService` (`x-user-agent`),
  `remoteAddressPresent`, `deadlineExceeded` (handler sleeps 2 s with 100 ms deadline → DEADLINE_EXCEEDED),
  `openThrowsResourceExhausted`, `largeMessageAtLimitOk_overLimitResourceExhausted`,
  `maxConcurrentStreamsRefusesExtra` (limit 1; second concurrent call fails, connection stays usable afterwards),
  `directModeRunsOnEventLoop` / `offloadModeRunsOffEventLoop` (thread name check),
  `stopDrainsInFlightCall` (stop(5s) while a 1 s unary runs → call succeeds, new calls refused),
  `metricsConnectionAndCallEvents` (recording `GrpcMetrics`: connectionOpened, callStarted, messageReceived,
  messageSent, callCompleted(OK), connectionClosed).
  Write `NettyServerFlowControlTest` with Review Focus tests: `halfClosedServerStreamCancelledOnReset`,
  `resetOfOlderStreamDoesNotAffectNewer`, `parkingHandlerDoesNotStallOthers`, `slowReaderBlocksAppWriter`
  (io.grpc client with manual flow control requesting 1 msg/100 ms; server app thread writes 2000 × 64 KiB; assert
  writer observed blocking and all 2000 received in order), `disconnectCancelsAllCalls`,
  `inboundBackpressureFromParkingHandler` (client sends 50 MiB on bidi with app parking; server heap growth bounded:
  pending inbound bytes never exceed initialWindowSize + one max message).
- [ ] **Step 2:** Run `./gradlew :pbj-grpc-netty:test` → fail.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run with `-Dio.netty.leakDetection.level=PARANOID` (set in the module's `tasks.test { jvmArgs }`)
  → PASS, no `LEAK:` in output.
- [ ] **Step 5:** Commit `feat(grpc-netty): serve native gRPC over HTTP/2 with flow control and cancellation`.

### Task 9: Connection management: keepalive, ping policy, max age, idle, rapid reset

**Files:**
- Create: `internal/KeepAliveManager.java`, `internal/MaxConnectionAgeHandler.java` (age + idle)
- Modify: `internal/GrpcHttp2Handler.java` (ping read/ack hooks, GOAWAY on ping abuse)
- Test: `pbj-grpc-netty/src/test/java/com/hedera/pbj/grpc/netty/NettyConnectionManagementTest.java`

**Interfaces:**
- Keepalive: if `keepAliveTime` set, send PING after that long without reads; close if no ACK in
  `keepAliveTimeout`. Ping policy: more than 2 pings received within `permitKeepAliveTime` (or any ping with zero
  active streams when `!permitKeepAliveWithoutCalls`) → GOAWAY `ENHANCE_YOUR_CALM` debug data `"too_many_pings"`
  (grpc-java behaviour). Max age: after `maxConnectionAge` ±10% jitter → GOAWAY(NO_ERROR, last stream id) then
  PING-based double GOAWAY as grpc-java; force close after `maxConnectionAgeGrace`. Idle: no active streams for
  `maxConnectionIdle` → GOAWAY + close.

- [ ] **Step 1:** Tests (io.grpc client configured accordingly): `serverKeepAlivePingsIdleClient` (keepAliveTime 200 ms;
  count PINGs with a frame logger ≥ 2 in 1 s), `unansweredPingClosesConnection` (raw Netty client that ignores
  PINGs → closed within keepAliveTime+timeout+500 ms), `pingAbuseGetsGoAwayEnhanceYourCalm`,
  `maxConnectionAgeGracefullyDrains` (in-flight streaming call finishes; new call opens a new connection),
  `maxConnectionIdleClosesIdleConnection`, `defaultsNeverCloseLongIdleStream` (stream open 3 s with defaults stays
  open), `rapidResetGoesAway` (send 300 HEADERS+RST in 1 s with maxRstFramesPerWindow=200 → GOAWAY).
- [ ] **Step 2:** Run → fail. **Step 3:** Implement. **Step 4:** Run → PASS.
- [ ] **Step 5:** Commit `feat(grpc-netty): keepalive, ping policy, connection age and idle limits`.

### Task 10: TLS, ALPN, mTLS, h2c upgrade

**Files:**
- Create: `PbjTlsConfig.java` (builder: `fromPem(Path certChain, Path key)`, `fromKeyManager(KeyManagerFactory)`,
  `.protocols(String...)`, `.ciphers(String...)`, `.clientAuth(ClientAuth NONE|OPTIONAL|REQUIRE)`,
  `.trustPem(Path)`, `.trustManager(TrustManagerFactory)`, `.handshakeTimeout(Duration)`), TLS branch in
  `ProtocolDetector` (`SslHandler` + `ApplicationProtocolNegotiationHandler` → `h2` → gRPC handler, `http/1.1` →
  HTTP/1.1 pipeline), h2c upgrade on the HTTP/1.1 plaintext path (`HttpServerUpgradeHandler` +
  `Http2ServerUpgradeCodec` with a fresh `GrpcHttp2Handler`).
- Test: `pbj-grpc-netty/src/test/resources/tls/{server.crt,server.key,ca.crt,client.crt,client.key}` (generate once
  with `openssl` — commands in the test class javadoc; 100-year validity, CN=localhost, SAN localhost/127.0.0.1),
  `NettyTlsTest.java`.

- [ ] **Step 1:** Tests: `tlsUnaryWithIoGrpcClient`, `cnProtocolsAndCiphersEnforced` (TLSv1.2/1.3 + CN's three ciphers;
  client offering only TLSv1.1 fails handshake), `mtlsPeerCertificateChainInRequestOptions` (subject CN of client
  cert seen in service), `mtlsRequiredRejectsClientWithoutCert`, `h2cUpgradeFromHttp1` (raw Netty HTTP/1.1 client with
  `Upgrade: h2c` then gRPC unary succeeds), `priorKnowledgeStillWorks`, `missingCertFileThrowsAtBuild`.
- [ ] **Step 2:** Run → fail. **Step 3:** Implement. **Step 4:** Run → PASS.
- [ ] **Step 5:** Commit `feat(grpc-netty): TLS with ALPN, mutual TLS and h2c upgrade`.

## Stage 3 — Netty client

### Task 11: `pbj-grpc-client-netty` module: connection and calls

**Files:**
- Create module `pbj-core/pbj-grpc-client-netty/` (`build.gradle.kts`, `README.md`, `module-info.java` exporting
  `com.hedera.pbj.grpc.client.netty`), `PbjNettyGrpcClient.java`, `PbjClientTls.java`,
  `internal/ClientConnection.java`, `internal/NettyClientStream.java`.
- Modify: `pbj-core/gradle/aggregation/build.gradle.kts` (`published(project(":pbj-grpc-client-netty"))`).
- Test: `NettyGrpcClientTest.java` — test deps: `com.hedera.pbj.grpc.netty` (server), io.grpc server (test-only) for
  interop, greeter protos as Task 8.

**Interfaces:**
- Produces: `PbjNettyGrpcClient.builder()`: `.target(String host, int port)`, `.tls(PbjClientTls)`,
  `.hostnameVerification(boolean=true)`, `.priorKnowledge(boolean=true)`, `.authority(String)`,
  `.contentType(String="application/grpc")`, `.encoding(String="identity")`, `.acceptEncodings(Set<String>)`
  (default `GrpcCompression.getDecompressorNames()`), `.connectTimeout(Duration=10s)`, `.idleTimeout(Duration=null)`,
  `.initialWindowSize(int=1 MiB)`, `.maxFrameSize(int=16384)`, `.maxHeaderListSize(int=8192)`,
  `.keepAlive(Duration interval, Duration timeout)` (default off), `.maxIncomingMessageSize(int=4 MiB)`,
  `.writeTimeout(Duration=10s)`, `.maxPendingOutboundBytesPerStream(int=4 MiB)`,
  `.callbackExecutor(@Nullable Executor)` (null = client-owned cached platform pool, cap 4096, serialized per call;
  `GrpcServiceOptions.DIRECT_EXECUTOR` = deliver on the event loop), `.eventLoopGroup(EventLoopGroup, Class<?
  extends Channel>)` (shared, not shut down by `close()`) or `.transport(ClientTransport AUTO|NIO|EPOLL|IO_URING|KQUEUE)`
  (owned), `.allocator(ByteBufAllocator)`, `.build()`. The client module must not depend on `pbj-grpc-netty`; it has
  its own small `internal/Transports.java` for transport selection and reuses `SerialExecutor` logic by copying the
  class into `internal` (both are < 100 lines; a shared Netty-utility module is not worth a 3rd artifact).
  Implements `GrpcClient` (both `createCall` overloads); `close()`.
  `PbjClientTls`: `disabled()`, `system()`, `of(SSLContext)`, `of(TrustManagerFactory)`, `insecureTrustAll()`.
- `ClientConnection`: lazy connect on first call (blocking caller until connected or `connectTimeout`; never on an
  event loop — if called on one, connect asynchronously and fail the call on error); reconnect on next use after
  failure; per-call stream via `Http2ConnectionEncoder.writeHeaders` on the event loop.

- [ ] **Step 1:** Tests against the Netty server (Task 8 module): `unary`, `serverStreaming`, `clientStreaming`, `bidi`,
  `metadataSent`, `zstdCompression`, `serverErrorBecomesGrpcException`, `endStreamReceivedCalledOnClient`;
  against an io.grpc server: `interopUnaryAndBidiWithIoGrpcServer`; TLS: `tlsSystemTrustFailsForSelfSigned`,
  `tlsWithTrustManager`, `insecureTrustAll`.
- [ ] **Step 2:** Run → fail. **Step 3:** Implement. **Step 4:** Run (PARANOID leak detection) → PASS.
- [ ] **Step 5:** Commit `feat(grpc-client-netty): add Netty gRPC client`.

### Task 12: Client cancel, deadline, close, keepalive, upgrade, reconnect, thread safety

**Files:**
- Modify: client internals.
- Test: `NettyGrpcClientLifecycleTest.java`

- [ ] **Step 1:** Tests: `cancelResetsStreamAndServerSeesCancel` (server-side app subscription cancelled),
  `deadlineExceededLocally` (deadline 100 ms, server never replies → `DEADLINE_EXCEEDED` within 300 ms, and
  `grpc-timeout` header seen by server), `closeCancelsOpenCalls`, `serverStopGivesUnavailable`,
  `reconnectsAfterServerRestart` (same port), `keepAliveDetectsDeadPeer` (server that ignores pings →
  `UNAVAILABLE`), `idleTimeoutOffByDefault` (5 s quiet stream stays open), `idleTimeoutWhenSet`,
  `h2cUpgradeWhenPriorKnowledgeFalse` (against Netty server and Helidon server — Helidon test dep only),
  `concurrentCallsFromManyThreads` (Review Focus 5), `slowServerBlocksSender` (bounded memory).
- [ ] **Step 2:** Run → fail. **Step 3:** Implement. **Step 4:** Run → PASS.
- [ ] **Step 5:** Commit `feat(grpc-client-netty): cancel, deadlines, keepalive, upgrade and reconnect`.

## Stage 4 — Plain HTTP routes and gRPC-Web on Netty

### Task 13: Plain HTTP routes over HTTP/1.1 and HTTP/2

**Files:**
- Create: `HttpRouteHandler.java` (`HttpRouteResponse handle(HttpRouteRequest req) throws Exception`),
  `HttpRouteRequest.java` (record: `String method, String path, String protocolVersion /* "HTTP/1.1" or "HTTP/2.0" */,
  GrpcRequestHeaders headers`), `HttpRouteResponse.java` (record: `int status, String contentType, byte[] body,
  boolean closeConnection`; statics `ok(String text)`, `json(byte[])`, `status(int, String text)`),
  `internal/Http1Handler.java`.
- Modify: `PbjListener` (`httpRoute(String pathOrPrefix, HttpRouteHandler)`; a path ending in `/*` is a prefix),
  `GrpcHttp2Handler` (non-gRPC requests on HTTP/2 → route), `ProtocolDetector`.
- Test: `NettyHttpRoutesTest.java` (JDK `HttpClient` for HTTP/1.1 and h2c via TLS ALPN; raw Netty for prior-knowledge
  HTTP/2).

- [ ] **Step 1:** Tests: `getOverHttp1` (`/healthz/livez` → 200 `text/plain` "OK"), `getOverHttp2`,
  `prefixRoute` (`/statusz/*` → handler sees `/statusz/inbound`), `unknownPath404TextPlain`,
  `grpcPathWithGetIs404`, `closeConnectionHonouredOnHttp1` (response has `Connection: close`, socket closed),
  `closeConnectionIgnoredOnHttp2` (no exception, connection reused), `handlerExceptionIs500`,
  `blockingHandlerRunsOffEventLoop`, `http1KeepAliveConnectionsDoNotLeak` (100 sequential requests with
  `closeConnection=true` → server open-connection count returns to 0).
- [ ] **Step 2:** Run → fail. **Step 3:** Implement. **Step 4:** Run → PASS.
- [ ] **Step 5:** Commit `feat(grpc-netty): plain HTTP routes over HTTP/1.1 and HTTP/2`.

### Task 14: gRPC-Web on Netty

**Files:**
- Create: `PbjGrpcWebConfig.java` (builder mirroring `PbjGrpcWebService.Builder`: `allowedOrigins`, `forwardCookies`,
  `defaultTimeout`, `maxTimeout`, `maxConcurrentCalls`, `serviceOptions`), `internal/GrpcWebCall.java`
  (event-driven, uses `GrpcWebCodec.Decoder`, `GrpcWebCors`, `GrpcWebLimits`, `GrpcServerCall`-equivalent
  lifecycle on a `ServerStreamTransport` that writes HTTP chunks and the `0x80` trailer frame).
- Modify: `Http1Handler`, `GrpcHttp2Handler` (route `application/grpc-web*` to gRPC-Web).
- Test: `NettyGrpcWebTest.java` — port the behavioural cases of `pbj-grpc-helidon` `PbjGrpcWebServiceTest`,
  `PbjGrpcWebServiceHardeningTest`, `PbjGrpcWebServiceLifecycleTest`, `PbjGrpcWebSlowReaderTest` (same inputs, same
  expected bytes/status) over HTTP/1.1 and HTTP/2.

- [ ] **Step 1:** Port tests (parameterized over protocol). Must include: binary unary, text unary, server streaming,
  client-streaming rejected (UNIMPLEMENTED), preflight allowed/denied, `Vary: Origin`, cookie stripped by default,
  timeout clamp to `maxTimeout`, `maxConcurrentCalls` → RESOURCE_EXHAUSTED, slow reader does not block event loop,
  client disconnect cancels app.
- [ ] **Step 2:** Run → fail. **Step 3:** Implement. **Step 4:** Run → PASS.
- [ ] **Step 5:** Commit `feat(grpc-netty): gRPC-Web over HTTP/1.1 and HTTP/2`.

## Stage 5 — Integration, benchmarks, docs

### Task 15: Integration test matrix

**Files:**
- Modify: `pbj-integration-tests/build.gradle.kts` (test requires `com.hedera.pbj.grpc.netty`,
  `com.hedera.pbj.grpc.client.netty`; `moduleNameToGA` entries for both), `src/main/java/module-info.java`,
  `src/main/java/com/hedera/pbj/integration/grpc/GrpcTestUtils.java` (`enum ClientTransport { HELIDON, NETTY }`;
  `createGrpcClient(ClientTransport, ...)`; existing signatures keep HELIDON; `sleep` works for both),
  new `src/test/java/.../grpc/NettyPbjGrpcServerGreeterHandle.java`, existing parameterized tests
  (`GrpcClientComprehensiveTest`, `GrpcCompressionTest`, `PbjGrpcMetadataTest`, `GrpcCloseClientConnectionTest`,
  `GrpcMethodTypeTest`, `TCPIPInfoProviderTest`, `specialized/dying/DyingServerTest`) to add the Netty server handle
  and Netty client to their parameter sources.

- [ ] **Step 1:** Extend parameter sources: server ∈ {PBJ-Helidon, PBJ-Netty, Google} × client ∈ {Helidon, Netty}
  wherever the test currently varies server; skip combinations a test documents as unsupported, with a comment.
- [ ] **Step 2:** Run `cd pbj-integration-tests && ./gradlew test --tests "*grpc*"` → new combos fail until wired.
- [ ] **Step 3:** Wire handles/factories; fix any real bugs found in Netty modules (each with a unit test in the owning
  module).
- [ ] **Step 4:** Run `./gradlew build` in `pbj-integration-tests` → PASS.
- [ ] **Step 5:** Commit `test(integration): run gRPC suites across Helidon and Netty transports`.

### Task 16: Benchmarks, docs, final quality gate

**Files:**
- Modify: `pbj-integration-tests/src/jmh/java/com/hedera/pbj/integration/jmh/grpc/PbjGrpcBench.java` and
  `block/TestBlockGrpcBench.java` (add `@Param transport = {"helidon","netty"}`), jmh module requires.
- Create: `pbj-core/pbj-grpc-netty/README.md`, `pbj-core/pbj-grpc-client-netty/README.md` (written in Tasks 7/11 —
  finalize here), `docs/netty-migration-guide.md` (tables: BN Helidon setting → Netty setting; CN `NettyServerBuilder`
  /`NettyConfig` setting → Netty setting; CLPR io.grpc client → `PbjNettyGrpcClient` + `createCall` with deadline +
  `cancel()`; BN `#3825` note; behaviour changes §6.3).
- Modify: `docs/architecture.md` (gRPC section: transports, shared core, module graph, "No `io.grpc` Dependency"),
  `docs/usage-guide.md` (Netty server + client examples), `CLAUDE.md` repo structure lists new modules.

- [ ] **Step 1:** Add benchmark params; run `./gradlew jmh -Pjmh.includes=PbjGrpcBench` locally with short
  iterations to check they run (full runs on the EPYC host are optional and reported in the PR if done).
- [ ] **Step 2:** Write docs.
- [ ] **Step 3:** `cd pbj-core && ./gradlew qualityGate build` → PASS; `cd ../pbj-integration-tests && ./gradlew
  build` → PASS.
- [ ] **Step 4:** Commit `docs: Netty transport docs, migration guide and benchmarks`.
