// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.client.helidon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.hedera.pbj.runtime.Codec;
import com.hedera.pbj.runtime.ParseException;
import com.hedera.pbj.runtime.grpc.GrpcCompression;
import com.hedera.pbj.runtime.grpc.GrpcException;
import com.hedera.pbj.runtime.grpc.GrpcStatus;
import com.hedera.pbj.runtime.grpc.Pipeline;
import com.hedera.pbj.runtime.grpc.ServiceInterface;
import com.hedera.pbj.runtime.io.ReadableSequentialData;
import com.hedera.pbj.runtime.io.buffer.Bytes;
import io.helidon.common.buffers.BufferData;
import io.helidon.common.buffers.DataWriter;
import io.helidon.common.tls.Tls;
import io.helidon.http.Header;
import io.helidon.http.HeaderName;
import io.helidon.http.HeaderNames;
import io.helidon.http.Headers;
import io.helidon.http.Method;
import io.helidon.http.WritableHeaders;
import io.helidon.http.http2.Http2FrameData;
import io.helidon.http.http2.Http2Headers;
import io.helidon.http.http2.Http2StreamState;
import io.helidon.webclient.api.ClientConnection;
import io.helidon.webclient.api.WebClient;
import io.helidon.webclient.http2.Http2ClientConnection;
import io.helidon.webclient.http2.StreamTimeoutException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class PbjGrpcCallTest {
    private static final String METHOD_NAME = "testMethodName";
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(1);
    private static final HeaderName GRPC_STATUS = HeaderNames.createFromLowercase("grpc-status");

    private record Options(Optional<String> authority, String contentType) implements ServiceInterface.RequestOptions {}

    private static final Options OPTIONS =
            new Options(Optional.of("expected-authority"), ServiceInterface.RequestOptions.APPLICATION_GRPC);

    @Mock
    private PbjGrpcClient grpcClient;

    @Mock
    private ClientConnection clientConnection;

    @Mock
    private DataWriter dataWriter;

    @Mock
    private Http2ClientConnection connection;

    @Mock
    private PbjGrpcClientStream grpcClientStream;

    @Mock
    private Tls tls;

    @Mock
    private WebClient webClient;

    @Mock
    private ExecutorService executor;

    @Mock
    private Codec requestCodec;

    @Mock
    private Codec replyCodec;

    @Mock
    private Pipeline pipeline;

    @Mock
    private Http2Headers http2Headers;

    @Mock
    private Headers headers;

    private PbjGrpcCall createCall(final ServiceInterface.RequestOptions options) {
        return createCall(
                options, new PbjGrpcClientConfig(READ_TIMEOUT, tls, OPTIONS.authority(), OPTIONS.contentType()));
    }

    private PbjGrpcCall createCall(final ServiceInterface.RequestOptions options, final PbjGrpcClientConfig config) {
        doReturn(webClient).when(grpcClient).getWebClient();
        doReturn(executor).when(webClient).executor();
        // Only used in tests that verify timeout pings:
        lenient().doReturn(clientConnection).when(grpcClient).getClientConnection();
        lenient().doReturn(dataWriter).when(clientConnection).writer();

        // The call reads the config when it is created and in the receiving loop:
        lenient().doReturn(config).when(grpcClient).getConfig();

        return new PbjGrpcCall(grpcClient, grpcClientStream, options, METHOD_NAME, requestCodec, replyCodec, pipeline);
    }

    @ParameterizedTest
    @ValueSource(strings = {"test authority"})
    public void testConstructor(final String authority) {
        final PbjGrpcCall call = createCall(
                new Options(Optional.ofNullable(authority), ServiceInterface.RequestOptions.APPLICATION_GRPC));
        assertNotNull(call);

        final ArgumentCaptor<Http2Headers> http2HeadersCaptor = ArgumentCaptor.forClass(Http2Headers.class);
        verify(grpcClientStream, times(1)).writeHeaders(http2HeadersCaptor.capture(), eq(false));
        final Http2Headers http2Headers = http2HeadersCaptor.getValue();
        assertEquals(authority, http2Headers.authority());
        assertEquals(Method.POST, http2Headers.method());
        assertEquals("/" + METHOD_NAME, http2Headers.path());
        assertEquals("http", http2Headers.scheme());
        assertEquals(
                OPTIONS.contentType(),
                http2Headers.httpHeaders().get(HeaderNames.CONTENT_TYPE).allValues().stream()
                        .collect(Collectors.joining("|||")));
        assertEquals(
                "identity",
                http2Headers.httpHeaders().get(HeaderNames.createFromLowercase("grpc-encoding")).allValues().stream()
                        .collect(Collectors.joining("|||")));

        // It submits a private method reference, so this is the best we can do:
        verify(executor, times(1)).submit(any(Runnable.class));
    }

    @Test
    public void testConstructorReportsAClosedConnectionAsAnIoFailure() {
        final PbjGrpcClientConfig config =
                new PbjGrpcClientConfig(READ_TIMEOUT, tls, OPTIONS.authority(), OPTIONS.contentType());
        doReturn(config).when(grpcClient).getConfig();
        // Helidon 4.5.6 refuses to add a stream to a closed connection:
        final IllegalStateException closed = new IllegalStateException("Connection is closed");
        doThrow(closed).when(grpcClientStream).writeHeaders(any(Http2Headers.class), eq(false));

        final UncheckedIOException exception = assertThrows(
                UncheckedIOException.class,
                () -> new PbjGrpcCall(
                        grpcClient, grpcClientStream, OPTIONS, METHOD_NAME, requestCodec, replyCodec, pipeline));

        assertSame(closed, exception.getCause().getCause());
        verifyNoInteractions(webClient, executor);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void testSendRequest(final boolean endOfStream) {
        final PbjGrpcCall call = createCall(OPTIONS);

        final Object request = mock(Object.class);

        final Bytes bytes = Bytes.wrap("test bytes string");
        doReturn(bytes).when(requestCodec).toBytes(request);

        call.sendRequest(request, endOfStream);

        final ArgumentCaptor<BufferData> bufferDataCaptor = ArgumentCaptor.forClass(BufferData.class);
        verify(grpcClientStream, times(1)).writeData(bufferDataCaptor.capture(), eq(endOfStream));
        final BufferData bufferData = bufferDataCaptor.getValue();
        assertEquals(5 + bytes.length(), bufferData.available());
        final byte[] output = bufferData.readBytes();
        assertEquals(0, output[0]);
        assertEquals(0, output[1]);
        assertEquals(0, output[2]);
        assertEquals(0, output[3]);
        assertEquals(bytes.length(), output[4]);
        assertEquals(bytes.asUtf8String(), new String(Arrays.copyOfRange(output, 5, output.length)));
    }

    @Test
    public void testCompleteRequests() {
        final PbjGrpcCall call = createCall(OPTIONS);
        call.completeRequests();

        final ArgumentCaptor<BufferData> bufferDataCaptor = ArgumentCaptor.forClass(BufferData.class);
        verify(grpcClientStream, times(1)).writeData(bufferDataCaptor.capture(), eq(true));
        assertEquals(0, bufferDataCaptor.getValue().available());
    }

    private Runnable fetchReceiveRepliesLoop() {
        return fetchReceiveRepliesLoop(
                new PbjGrpcClientConfig(READ_TIMEOUT, tls, OPTIONS.authority(), OPTIONS.contentType()));
    }

    private Runnable fetchReceiveRepliesLoop(final PbjGrpcClientConfig config) {
        final PbjGrpcCall call = createCall(OPTIONS, config);

        lenient().doReturn(http2Headers).when(grpcClientStream).readHeaders();
        lenient().doReturn(headers).when(http2Headers).httpHeaders();

        final ArgumentCaptor<Runnable> receiveRepliesLoopCaptor = ArgumentCaptor.forClass(Runnable.class);
        verify(executor, times(1)).submit(receiveRepliesLoopCaptor.capture());

        assertNotNull(receiveRepliesLoopCaptor.getValue());
        return receiveRepliesLoopCaptor.getValue();
    }

    @ParameterizedTest
    @EnumSource(
            value = Http2StreamState.class,
            names = {"CLOSED", "HALF_CLOSED_REMOTE"})
    public void testReceiveRepliesLoopStreamClosed(final Http2StreamState closedState) {
        final Runnable runnable = fetchReceiveRepliesLoop();

        doReturn(CompletableFuture.completedFuture(headers))
                .when(grpcClientStream)
                .trailers();
        doReturn(closedState).when(grpcClientStream).streamState();

        runnable.run();

        verify(pipeline, times(1)).clientEndStreamReceived();
        verify(pipeline, times(1)).onComplete();
        verifyNoMoreInteractions(pipeline);
    }

    @Test
    public void testReceiveRepliesLoopPingAndStreamClosed() {
        final Runnable runnable = fetchReceiveRepliesLoop();

        doReturn(CompletableFuture.completedFuture(headers))
                .when(grpcClientStream)
                .trailers();
        final AtomicBoolean readHeadersCalled = new AtomicBoolean(false);
        doAnswer(invocation -> {
                    if (readHeadersCalled.compareAndSet(false, true)) {
                        throw mock(StreamTimeoutException.class);
                    }
                    return http2Headers;
                })
                .when(grpcClientStream)
                .readHeaders();

        doReturn(Http2StreamState.CLOSED).when(grpcClientStream).streamState();

        runnable.run();

        verify(grpcClientStream, times(1)).sendPing();
        verify(pipeline, times(1)).clientEndStreamReceived();
        verify(pipeline, times(1)).onComplete();
        verifyNoMoreInteractions(pipeline);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    // isTimeout = true, test readOne() throwing a timeout exception
    // isTimeout = false, test readOne() returning null
    public void testReceiveRepliesLoopSingleReply(final boolean isTimeout) throws Exception {
        final Runnable runnable = fetchReceiveRepliesLoop();

        final CompletableFuture<Headers> headersCompletableFuture = new CompletableFuture<>();
        doReturn(headersCompletableFuture).when(grpcClientStream).trailers();

        final Http2FrameData data = mock(Http2FrameData.class);
        final AtomicBoolean readOneCalled = new AtomicBoolean(false);
        doAnswer(invocation -> {
                    if (readOneCalled.compareAndSet(false, true)) {
                        if (isTimeout) {
                            throw mock(StreamTimeoutException.class);
                        } else {
                            return null;
                        }
                    }
                    return data;
                })
                .when(grpcClientStream)
                .readOne(READ_TIMEOUT);

        final AtomicInteger hasEntityCalled = new AtomicInteger(0);
        doAnswer(invocation -> hasEntityCalled.getAndIncrement() < 2)
                .when(grpcClientStream)
                .hasEntity();

        // A datagram of 1 byte length with the byte 6 as the data payload:
        final BufferData bufferData = BufferData.create(new byte[] {0, 0, 0, 0, 1, 6});
        doReturn(bufferData).when(data).data();

        final Object reply = mock(Object.class);
        doReturn(reply)
                .when(replyCodec)
                .parse(
                        any(ReadableSequentialData.class),
                        eq(false),
                        eq(false),
                        eq(Codec.DEFAULT_MAX_DEPTH),
                        eq(Codec.DEFAULT_MAX_SIZE));

        runnable.run();

        verify(pipeline, times(1)).onNext(reply);
        verify(pipeline, times(1)).onComplete();
        // A ping:
        verify(pipeline, times(1)).clientEndStreamReceived();
        if (isTimeout) verify(grpcClientStream, times(1)).sendPing();
        verifyNoMoreInteractions(pipeline);
    }

    @Test
    public void testReceiveRepliesLoopException() throws Exception {
        final Runnable runnable = fetchReceiveRepliesLoop();

        final CompletableFuture<Headers> headersCompletableFuture = new CompletableFuture<>();
        doReturn(headersCompletableFuture).when(grpcClientStream).trailers();

        final Http2FrameData data = mock(Http2FrameData.class);
        // Simulate a network failure or similar unknown exception
        doThrow(new RuntimeException("test socket exception"))
                .when(grpcClientStream)
                .readOne(READ_TIMEOUT);

        doReturn(true).when(grpcClientStream).hasEntity();

        runnable.run();

        final ArgumentCaptor<Throwable> captor = ArgumentCaptor.forClass(Throwable.class);
        verify(pipeline, times(1)).onError(captor.capture());
        final GrpcException grpcException = assertInstanceOf(GrpcException.class, captor.getValue());
        assertEquals(GrpcStatus.UNAVAILABLE, grpcException.status());
        assertEquals("test socket exception", grpcException.getCause().getMessage());
        verifyNoMoreInteractions(pipeline);
    }

    @Test
    public void testReceiveRepliesLoopParseException() throws Exception {
        final Runnable runnable = fetchReceiveRepliesLoop();

        final CompletableFuture<Headers> headersCompletableFuture = new CompletableFuture<>();
        doReturn(headersCompletableFuture).when(grpcClientStream).trailers();

        final Http2FrameData data = mock(Http2FrameData.class);
        doReturn(data).when(grpcClientStream).readOne(READ_TIMEOUT);

        final AtomicInteger hasEntityCalled = new AtomicInteger(0);
        doAnswer(invocation -> hasEntityCalled.getAndIncrement() < 1)
                .when(grpcClientStream)
                .hasEntity();

        // A datagram of 1 byte length with the byte 6 as the data payload:
        final BufferData bufferData = BufferData.create(new byte[] {0, 0, 0, 0, 1, 6});
        doReturn(bufferData).when(data).data();

        final ParseException exception = new ParseException("test");
        doThrow(exception)
                .when(replyCodec)
                .parse(
                        any(ReadableSequentialData.class),
                        eq(false),
                        eq(false),
                        eq(Codec.DEFAULT_MAX_DEPTH),
                        eq(Codec.DEFAULT_MAX_SIZE));

        runnable.run();

        final ArgumentCaptor<Throwable> captor = ArgumentCaptor.forClass(Throwable.class);
        verify(pipeline, times(1)).onError(captor.capture());
        final GrpcException grpcException = assertInstanceOf(GrpcException.class, captor.getValue());
        assertEquals(GrpcStatus.INTERNAL, grpcException.status());
        assertSame(exception, grpcException.getCause());
        verify(grpcClientStream).cancel();
        verifyNoMoreInteractions(pipeline);
    }

    @Test
    public void testReceiveRepliesLoopProcessHeadersStatusZero() {
        final Runnable runnable = fetchReceiveRepliesLoop();

        lenient()
                .doReturn(CompletableFuture.completedFuture(headers))
                .when(grpcClientStream)
                .trailers();
        // A status in the response headers ends the call before the stream state or trailers are read.
        lenient().doReturn(Http2StreamState.CLOSED).when(grpcClientStream).streamState();

        doReturn(false).when(headers).contains(any(HeaderName.class));
        doReturn(true).when(headers).contains(eq(GRPC_STATUS));
        final Header statusHeader = mock(Header.class);
        doReturn(List.of("0")).when(statusHeader).allValues();
        doReturn(statusHeader).when(headers).get(eq(GRPC_STATUS));

        runnable.run();

        verify(pipeline, times(1)).clientEndStreamReceived();
        verify(pipeline, times(1)).onComplete();
        verifyNoMoreInteractions(pipeline);
    }

    @Test
    public void testReceiveRepliesLoopProcessHeadersStatusOne() {
        final Runnable runnable = fetchReceiveRepliesLoop();

        // A status in the response headers ends the call before the stream state or trailers are read.
        lenient().doReturn(Http2StreamState.CLOSED).when(grpcClientStream).streamState();

        doReturn(false).when(headers).contains(any(HeaderName.class));
        doReturn(true).when(headers).contains(eq(GRPC_STATUS));
        final Header statusHeader = mock(Header.class);
        doReturn(List.of("1")).when(statusHeader).allValues();
        doReturn(statusHeader).when(headers).get(eq(GRPC_STATUS));

        runnable.run();

        final ArgumentCaptor<Throwable> captor = ArgumentCaptor.forClass(Throwable.class);
        verify(pipeline, times(1)).onError(captor.capture());
        final Throwable throwable = captor.getValue();
        assertInstanceOf(GrpcException.class, throwable);
        final GrpcException grpcException = (GrpcException) throwable;
        assertEquals(GrpcStatus.CANCELLED, grpcException.status());
        assertNull(grpcException.getMessage());

        verify(pipeline).clientEndStreamReceived();
        verifyNoMoreInteractions(pipeline);
    }

    @Test
    public void testReceiveRepliesLoopProcessHeadersStatusUnknown() {
        final Runnable runnable = fetchReceiveRepliesLoop();

        // A status in the response headers ends the call before the stream state or trailers are read.
        lenient().doReturn(Http2StreamState.CLOSED).when(grpcClientStream).streamState();

        doReturn(false).when(headers).contains(any(HeaderName.class));
        doReturn(true).when(headers).contains(eq(GRPC_STATUS));
        final Header statusHeader = mock(Header.class);
        doReturn(List.of("666")).when(statusHeader).allValues();
        doReturn(statusHeader).when(headers).get(eq(GRPC_STATUS));

        runnable.run();

        final ArgumentCaptor<Throwable> captor = ArgumentCaptor.forClass(Throwable.class);
        verify(pipeline, times(1)).onError(captor.capture());
        final Throwable throwable = captor.getValue();
        assertInstanceOf(GrpcException.class, throwable);
        final GrpcException grpcException = (GrpcException) throwable;
        assertEquals(GrpcStatus.UNKNOWN, grpcException.status());
        assertNull(grpcException.getMessage());

        verify(pipeline).clientEndStreamReceived();
        verifyNoMoreInteractions(pipeline);
    }

    @Test
    public void testReceiveRepliesLoopProcessHeadersStatusMalformed() {
        final Runnable runnable = fetchReceiveRepliesLoop();

        // A status in the response headers ends the call before the stream state or trailers are read.
        lenient().doReturn(Http2StreamState.CLOSED).when(grpcClientStream).streamState();

        doReturn(false).when(headers).contains(any(HeaderName.class));
        doReturn(true).when(headers).contains(eq(GRPC_STATUS));
        final Header statusHeader = mock(Header.class);
        doReturn(List.of("NotANumber")).when(statusHeader).allValues();
        doReturn(statusHeader).when(headers).get(eq(GRPC_STATUS));

        runnable.run();

        final ArgumentCaptor<Throwable> captor = ArgumentCaptor.forClass(Throwable.class);
        verify(pipeline, times(1)).onError(captor.capture());
        final GrpcException grpcException = assertInstanceOf(GrpcException.class, captor.getValue());
        assertEquals(GrpcStatus.UNKNOWN, grpcException.status());
        assertEquals("Invalid grpc-status: NotANumber", grpcException.getMessage());

        verify(pipeline).clientEndStreamReceived();
        verifyNoMoreInteractions(pipeline);
    }

    @Test
    public void testReceiveRepliesLoopTrailersStatusNonZero() throws Exception {
        final Runnable runnable = fetchReceiveRepliesLoop();

        doReturn(Http2StreamState.CLOSED).when(grpcClientStream).streamState();

        doReturn(false).when(headers).contains(any(HeaderName.class));
        doReturn(true).when(headers).contains(eq(GRPC_STATUS));
        final Header statusHeader = mock(Header.class);
        doReturn(List.of("1")).when(statusHeader).allValues();
        doReturn(statusHeader).when(headers).get(eq(GRPC_STATUS));

        doReturn(CompletableFuture.completedFuture(headers))
                .when(grpcClientStream)
                .trailers();

        doReturn(mock(Headers.class)).when(http2Headers).httpHeaders();

        runnable.run();

        final ArgumentCaptor<Throwable> captor = ArgumentCaptor.forClass(Throwable.class);
        verify(pipeline, times(1)).onError(captor.capture());
        final Throwable throwable = captor.getValue();
        assertInstanceOf(GrpcException.class, throwable);
        final GrpcException grpcException = (GrpcException) throwable;
        assertEquals(GrpcStatus.CANCELLED, grpcException.status());
        assertNull(grpcException.getMessage());

        verify(pipeline).clientEndStreamReceived();
        verifyNoMoreInteractions(pipeline);
    }

    @Test
    public void testReceiveRepliesLoopTrailersInterrupted() throws Exception {
        final Runnable runnable = fetchReceiveRepliesLoop();

        doReturn(Http2StreamState.CLOSED).when(grpcClientStream).streamState();

        final CompletableFuture<Http2FrameData> trailersFuture = mock(CompletableFuture.class);
        doReturn(trailersFuture).when(grpcClientStream).trailers();
        doThrow(InterruptedException.class)
                .when(trailersFuture)
                .get(eq(READ_TIMEOUT.toMillis()), eq(TimeUnit.MILLISECONDS));

        doReturn(mock(Headers.class)).when(http2Headers).httpHeaders();

        runnable.run();

        verify(pipeline, times(1)).clientEndStreamReceived();
        verify(pipeline, times(1)).onComplete();
        verifyNoMoreInteractions(pipeline);
    }

    @Test
    public void testReceiveRepliesLoopTrailersFailed() throws Exception {
        final Runnable runnable = fetchReceiveRepliesLoop();

        doReturn(Http2StreamState.CLOSED).when(grpcClientStream).streamState();

        final CompletableFuture<Http2FrameData> trailersFuture = mock(CompletableFuture.class);
        doReturn(trailersFuture).when(grpcClientStream).trailers();
        doThrow(new ExecutionException("test execution exception", new RuntimeException("inner")))
                .when(trailersFuture)
                .get(eq(READ_TIMEOUT.toMillis()), eq(TimeUnit.MILLISECONDS));

        doReturn(mock(Headers.class)).when(http2Headers).httpHeaders();

        runnable.run();

        final ArgumentCaptor<Throwable> captor = ArgumentCaptor.forClass(Throwable.class);
        verify(pipeline, times(1)).onError(captor.capture());
        final GrpcException grpcException = assertInstanceOf(GrpcException.class, captor.getValue());
        assertEquals(GrpcStatus.UNAVAILABLE, grpcException.status());
        final Throwable throwable = assertInstanceOf(ExecutionException.class, grpcException.getCause());
        assertEquals("test execution exception", throwable.getMessage());
        assertEquals("inner", throwable.getCause().getMessage());

        verifyNoMoreInteractions(pipeline);
    }

    @ParameterizedTest
    @ValueSource(strings = {"gzip", "identity"})
    void rejectsOversizedDecodedRepliesAndCompressedIdentityReplies(final String encoding) throws Exception {
        final PbjGrpcClientConfig config = new PbjGrpcClientConfig(
                READ_TIMEOUT,
                tls,
                OPTIONS.authority(),
                OPTIONS.contentType(),
                "identity",
                java.util.Set.of(encoding),
                1024,
                4096);
        final Runnable runnable = fetchReceiveRepliesLoop(config);
        doReturn(WritableHeaders.create().add(HeaderNames.create("grpc-encoding"), encoding))
                .when(http2Headers)
                .httpHeaders();
        doReturn(new CompletableFuture<Headers>()).when(grpcClientStream).trailers();
        doReturn(true).when(grpcClientStream).hasEntity();
        final Bytes payload = "gzip".equals(encoding)
                ? GrpcCompression.getCompressor("gzip").compress(Bytes.wrap(new byte[8192]))
                : Bytes.EMPTY;
        final BufferData frame = BufferData.create((int) payload.length() + 5);
        frame.write(1);
        frame.writeInt32((int) payload.length());
        frame.write(payload.toByteArray());
        final Http2FrameData data = mock(Http2FrameData.class);
        doReturn(frame).when(data).data();
        doReturn(data).when(grpcClientStream).readOne(READ_TIMEOUT);

        runnable.run();

        final ArgumentCaptor<Throwable> failure = ArgumentCaptor.forClass(Throwable.class);
        verify(pipeline).onError(failure.capture());
        final GrpcException grpcFailure = assertInstanceOf(GrpcException.class, failure.getValue());
        assertEquals(
                "gzip".equals(encoding) ? GrpcStatus.RESOURCE_EXHAUSTED : GrpcStatus.INTERNAL, grpcFailure.status());
        verifyNoInteractions(replyCodec);
        verifyNoMoreInteractions(pipeline);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptsReplyFieldAtCodecLimitWithProtobufOverhead(final boolean compressed) throws Exception {
        final PbjGrpcClientConfig config = new PbjGrpcClientConfig(
                READ_TIMEOUT,
                tls,
                OPTIONS.authority(),
                OPTIONS.contentType(),
                "identity",
                java.util.Set.of("gzip"),
                1024,
                4096);
        final Runnable runnable = fetchReceiveRepliesLoop(config);
        final Headers responseHeaders = WritableHeaders.create().add(HeaderNames.create("grpc-encoding"), "gzip");
        doReturn(responseHeaders).when(http2Headers).httpHeaders();
        final CompletableFuture<Headers> trailers = new CompletableFuture<>();
        doReturn(trailers).when(grpcClientStream).trailers();
        doReturn(true).when(grpcClientStream).hasEntity();
        // A length-delimited protobuf field with 1024 data bytes requires three additional bytes for its tag/length.
        final byte[] decoded = new byte[1027];
        decoded[0] = 0x0a;
        decoded[1] = (byte) 0x80;
        decoded[2] = 0x08;
        final Bytes payload =
                compressed ? GrpcCompression.getCompressor("gzip").compress(Bytes.wrap(decoded)) : Bytes.wrap(decoded);
        final BufferData frame = BufferData.create((int) payload.length() + 5);
        frame.write(compressed ? 1 : 0);
        frame.writeInt32((int) payload.length());
        frame.write(payload.toByteArray());
        final Http2FrameData data = mock(Http2FrameData.class);
        doReturn(frame).when(data).data();
        doAnswer(invocation -> {
                    trailers.complete(responseHeaders);
                    return data;
                })
                .when(grpcClientStream)
                .readOne(READ_TIMEOUT);
        final Object reply = new Object();
        doReturn(reply)
                .when(replyCodec)
                .parse(any(ReadableSequentialData.class), eq(false), eq(false), eq(Codec.DEFAULT_MAX_DEPTH), eq(1024));

        runnable.run();

        final ArgumentCaptor<ReadableSequentialData> decodedData =
                ArgumentCaptor.forClass(ReadableSequentialData.class);
        verify(replyCodec).parse(decodedData.capture(), eq(false), eq(false), eq(Codec.DEFAULT_MAX_DEPTH), eq(1024));
        final byte[] received = new byte[decoded.length];
        assertEquals(decoded.length, decodedData.getValue().readBytes(received));
        assertArrayEquals(decoded, received);
        verify(pipeline).onNext(reply);
        verify(pipeline).clientEndStreamReceived();
        verify(pipeline).onComplete();
        verifyNoMoreInteractions(pipeline);
    }

    @Test
    public void testCancelResetsStreamAndReportsCancelled() {
        final PbjGrpcCall call = createCall(OPTIONS);

        call.cancel();
        call.cancel();

        verify(grpcClientStream, times(1)).cancel();
        final ArgumentCaptor<Throwable> captor = ArgumentCaptor.forClass(Throwable.class);
        verify(pipeline, times(1)).onError(captor.capture());
        assertEquals(
                GrpcStatus.CANCELLED,
                assertInstanceOf(GrpcException.class, captor.getValue()).status());
        verifyNoMoreInteractions(pipeline);

        // Requests after cancel are not written to the reset stream.
        call.sendRequest(new Object(), false);
        verify(grpcClientStream, times(0)).writeData(any(BufferData.class), any(Boolean.class));
    }

    @Test
    public void testDeadlineIsSentAsGrpcTimeout() {
        doReturn(webClient).when(grpcClient).getWebClient();
        doReturn(executor).when(webClient).executor();
        doReturn(new PbjGrpcClientConfig(READ_TIMEOUT, tls, OPTIONS.authority(), OPTIONS.contentType()))
                .when(grpcClient)
                .getConfig();

        final PbjGrpcCall call = new PbjGrpcCall(
                grpcClient,
                grpcClientStream,
                OPTIONS,
                METHOD_NAME,
                requestCodec,
                replyCodec,
                pipeline,
                Duration.ofSeconds(30));

        final ArgumentCaptor<Http2Headers> http2HeadersCaptor = ArgumentCaptor.forClass(Http2Headers.class);
        verify(grpcClientStream, times(1)).writeHeaders(http2HeadersCaptor.capture(), eq(false));
        assertEquals(
                "30S",
                http2HeadersCaptor
                        .getValue()
                        .httpHeaders()
                        .get(HeaderNames.createFromLowercase("grpc-timeout"))
                        .get());
        call.cancel();
    }

    @Test
    public void testDeadlineExpiryCancelsTheCall() throws Exception {
        doReturn(webClient).when(grpcClient).getWebClient();
        doReturn(executor).when(webClient).executor();
        doReturn(new PbjGrpcClientConfig(READ_TIMEOUT, tls, OPTIONS.authority(), OPTIONS.contentType()))
                .when(grpcClient)
                .getConfig();
        final CompletableFuture<Throwable> error = new CompletableFuture<>();
        doAnswer(invocation -> error.complete(invocation.getArgument(0)))
                .when(pipeline)
                .onError(any());

        new PbjGrpcCall(
                grpcClient,
                grpcClientStream,
                OPTIONS,
                METHOD_NAME,
                requestCodec,
                replyCodec,
                pipeline,
                Duration.ofMillis(10));

        final GrpcException grpcException = assertInstanceOf(GrpcException.class, error.get(10, TimeUnit.SECONDS));
        assertEquals(GrpcStatus.DEADLINE_EXCEEDED, grpcException.status());
        verify(grpcClientStream).cancel();
    }

    @Test
    public void testReceiveRepliesLoopReadsTrailersOnlyStatusAfterHeaderTimeout() {
        final Runnable runnable = fetchReceiveRepliesLoop();

        final AtomicBoolean readHeadersCalled = new AtomicBoolean(false);
        doAnswer(invocation -> {
                    if (readHeadersCalled.compareAndSet(false, true)) {
                        throw mock(StreamTimeoutException.class);
                    }
                    return http2Headers;
                })
                .when(grpcClientStream)
                .readHeaders();
        // The stream ended while the loop waited for the headers.
        doReturn(Http2StreamState.HALF_CLOSED_REMOTE).when(grpcClientStream).streamState();
        doReturn(false).when(headers).contains(any(HeaderName.class));
        doReturn(true).when(headers).contains(eq(GRPC_STATUS));
        final Header statusHeader = mock(Header.class);
        doReturn(List.of("5")).when(statusHeader).allValues();
        doReturn(statusHeader).when(headers).get(eq(GRPC_STATUS));

        runnable.run();

        final ArgumentCaptor<Throwable> captor = ArgumentCaptor.forClass(Throwable.class);
        verify(pipeline, times(1)).onError(captor.capture());
        assertEquals(
                GrpcStatus.NOT_FOUND,
                assertInstanceOf(GrpcException.class, captor.getValue()).status());
        verify(pipeline).clientEndStreamReceived();
        verifyNoMoreInteractions(pipeline);
    }
}
