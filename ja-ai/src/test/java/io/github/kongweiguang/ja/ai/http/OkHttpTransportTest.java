/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.spi.SseEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.support.StreamingSseServer;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ServerSocketFactory;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Transport-level status, Retry-After, SSE framing, and listener-failure verification.
 *
 * @author kongweiguang
 */
class OkHttpTransportTest {
    private MockWebServer server;
    private OkHttpTransport transport;

    /** Starts a fresh local server and transport. */
    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        transport = new OkHttpTransport();
    }

    /** Releases transport and server resources. */
    @AfterEach
    void tearDown() throws Exception {
        transport.close();
        server.shutdown();
    }

    /** Verifies all required HTTP status families and retryability classifications. */
    @ParameterizedTest
    @CsvSource({
        "401, A0401, false",
        "403, A0401, false",
        "429, A0429, true",
        "408, C0001, true",
        "500, C0001, true",
        "400, A0400, false"
    })
    void mapsHttpStatuses(int status, String code, boolean retryable) {
        MockResponse response = new MockResponse().setResponseCode(status).setBody("error");
        if (status == 429) {
            response.setHeader("Retry-After", "2");
        }
        server.enqueue(response);

        JaException error = assertThrows(JaException.class, () -> transport.execute(
                new HttpRequestSpec(URI.create(server.url("/").toString()), "GET", Map.of(), null),
                CancellationToken.none()));

        assertEquals(code, error.code());
        assertEquals(retryable, error.retryable());
        assertEquals(status, error.httpStatus());
        if (status == 429) {
            assertEquals(Duration.ofSeconds(2), error.retryAfter());
        }
    }

    /** Verifies 401/403 discard response bodies while other failures redact and bound diagnostics. */
    @Test
    void authenticationErrorsDiscardBodyAndOtherErrorsAreSanitized() {
        server.enqueue(new MockResponse()
                .setResponseCode(401)
                .setBody("{\"error\":\"bad credential\",\"apiKey\":\"sk-live-secret987654\"}"));
        JaException unauthorized = assertThrows(JaException.class, () -> transport.execute(
                new HttpRequestSpec(URI.create(server.url("/").toString()), "GET", Map.of(), null),
                CancellationToken.none()));
        assertEquals("HTTP 401 authentication failed", unauthorized.getMessage());
        assertTrue(!unauthorized.getMessage().contains("sk-live-secret987654"));
        assertTrue(!unauthorized.getMessage().contains("bad credential"));

        server.enqueue(new MockResponse()
                .setResponseCode(403)
                .setBody("Bearer forbidden-secret-token"));
        JaException forbidden = assertThrows(JaException.class, () -> transport.execute(
                new HttpRequestSpec(URI.create(server.url("/").toString()), "GET", Map.of(), null),
                CancellationToken.none()));
        assertEquals("HTTP 403 authentication failed", forbidden.getMessage());
        assertTrue(!forbidden.getMessage().contains("forbidden-secret-token"));

        server.enqueue(new MockResponse()
                .setResponseCode(400)
                .setBody("Authorization: Bearer bearer-secret-token api_key=plain-secret sk-live-secret987654 "
                        + "x".repeat(400)));
        JaException badRequest = assertThrows(JaException.class, () -> transport.execute(
                new HttpRequestSpec(URI.create(server.url("/").toString()), "GET", Map.of(), null),
                CancellationToken.none()));
        assertTrue(badRequest.getMessage().startsWith("HTTP 400: "));
        assertTrue(badRequest.getMessage().contains("[redacted]"));
        assertTrue(!badRequest.getMessage().contains("bearer-secret-token"));
        assertTrue(!badRequest.getMessage().contains("plain-secret"));
        assertTrue(!badRequest.getMessage().contains("sk-live-secret987654"));
        assertTrue(badRequest.getMessage().length() <= "HTTP 400: ".length() + 256);
    }

    /** Verifies I/O failure diagnostics redact URL credentials and bound external exception text. */
    @Test
    void ioFailureDiagnosticsRedactCredentialsAndTruncate() {
        IOException error = new IOException(
                "connect failed for https://alice:secret@proxy.internal/v1 " + "x".repeat(400));

        JaException mapped = HttpErrors.fromIo(error, CancellationToken.none());

        assertFalse(mapped.getMessage().contains("secret"));
        assertFalse(mapped.getMessage().contains("alice"));
        assertTrue(mapped.getMessage().contains("https://[redacted]@proxy.internal/v1"));
        assertTrue(mapped.getMessage().length() <= "HTTP transport failed: ".length() + 256);

        JaException timeout = HttpErrors.fromIo(
                new SocketTimeoutException("timeout https://bob:timeout-secret@proxy.internal/v1"),
                CancellationToken.none());
        assertFalse(timeout.getMessage().contains("timeout-secret"));
        assertTrue(timeout.getMessage().contains("https://[redacted]@proxy.internal/v1"));

        JaException interrupted = HttpErrors.fromIo(
                new InterruptedIOException("interrupted https://carol:io-secret@proxy.internal/v1"),
                CancellationToken.none());
        assertFalse(interrupted.getMessage().contains("io-secret"));
        assertTrue(interrupted.getMessage().contains("https://[redacted]@proxy.internal/v1"));
    }

    /** Verifies delta seconds, HTTP dates, past dates, and malformed Retry-After values. */
    @Test
    void parsesRetryAfterFormsAndBoundaries() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        String future = DateTimeFormatter.RFC_1123_DATE_TIME.format(
                now.plusSeconds(30).atZone(ZoneOffset.UTC));
        String past = DateTimeFormatter.RFC_1123_DATE_TIME.format(
                now.minusSeconds(30).atZone(ZoneOffset.UTC));

        assertEquals(Duration.ofSeconds(2), HttpErrors.parseRetryAfter("2", now));
        assertEquals(Duration.ofSeconds(30), HttpErrors.parseRetryAfter(future, now));
        assertEquals(Duration.ZERO, HttpErrors.parseRetryAfter(past, now));
        assertNull(HttpErrors.parseRetryAfter("not-a-date", now));
        assertNull(HttpErrors.parseRetryAfter("-1", now));
        assertNull(HttpErrors.parseRetryAfter(null, now));
    }

    /** Verifies comments, CRLF, multiline data, and terminal markers through okhttp-sse. */
    @Test
    void decodesMultilineSseFrames() {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody(": keepalive\r\ndata: first\r\ndata: second\r\n\r\n"
                        + "data: [DONE]\r\n\r\n"));
        List<String> events = new ArrayList<>();

        transport.streamSse(
                new HttpRequestSpec(URI.create(server.url("/sse").toString()), "GET", Map.of(), null),
                event -> events.add(event.data()),
                CancellationToken.none());

        assertEquals(List.of("first\nsecond", "[DONE]"), events);
    }

    /** Verifies cancelling an open SSE stream maps to CANCELLED despite okhttp-sse's 200 response. */
    @Test
    void cancellationInterruptsOpenSseWithoutLeakingProviderError() throws Exception {
        try (StreamingSseServer openServer = new StreamingSseServer("data: first\n\n");
             CancellationTokenSource cancellation = new CancellationTokenSource()) {
            CountDownLatch received = new CountDownLatch(1);
            AtomicReference<Throwable> observed = new AtomicReference<>();
            Thread caller = Thread.startVirtualThread(() -> {
                try {
                    transport.streamSse(
                            new HttpRequestSpec(openServer.uri("/sse"), "GET", Map.of(), null),
                            event -> received.countDown(),
                            cancellation);
                } catch (Throwable error) {
                    observed.set(error);
                }
            });

            assertTrue(received.await(5, TimeUnit.SECONDS));
            cancellation.cancel("test-stop");
            caller.join(5_000);

            assertTrue(!caller.isAlive(), "SSE call did not terminate after cancellation");
            assertTrue(observed.get() instanceof JaException);
            JaException error = (JaException) observed.get();
            assertEquals(JaErrorCode.CANCELLED, error.errorCode());
            assertEquals("test-stop", error.getMessage());
            openServer.verifyNoServerFailure();
        }
    }

    /** Verifies cancellation from a callback cannot be masked by stream close or socket failure. */
    @Test
    void callbackCancellationWinsOverStreamTermination() {
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: first\n\n"));
        CancellationTokenSource cancellation = new CancellationTokenSource();

        JaException error = assertThrows(JaException.class, () -> transport.streamSse(
                new HttpRequestSpec(URI.create(server.url("/sse").toString()), "GET", Map.of(), null),
                event -> cancellation.cancel("listener-stop"),
                cancellation));

        assertEquals(JaErrorCode.CANCELLED, error.errorCode());
        assertEquals("listener-stop", error.getMessage());
        cancellation.close();
    }

    /** Verifies listener exceptions are propagated rather than swallowed on OkHttp threads. */
    @Test
    void propagatesListenerFailure() {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"type\":\"bad\"}\n\ndata: {\"type\":\"later\"}\n\n"));
        AtomicInteger invocations = new AtomicInteger();

        JaException error = assertThrows(JaException.class, () -> transport.streamSse(
                new HttpRequestSpec(URI.create(server.url("/sse").toString()), "GET", Map.of(), null),
                event -> {
                    invocations.incrementAndGet();
                    throw JaException.protocolError("bad event");
                },
                CancellationToken.none()));

        assertEquals("C0200", error.code());
        assertEquals(1, invocations.get());
        assertTrue(error.getMessage().contains("bad event"));
    }

    /** Verifies production default transport options and validation invariants. */
    @Test
    void validatesOkHttpTransportOptionsAndDefaults() {
        OkHttpTransportOptions defaults = OkHttpTransportOptions.defaults();
        assertEquals(Duration.ofSeconds(10), defaults.connectTimeout());
        assertEquals(Duration.ofSeconds(120), defaults.readTimeout());
        assertEquals(Duration.ofSeconds(30), defaults.writeTimeout());
        assertNull(defaults.callTimeout());
        assertEquals(128, defaults.maxRequests());
        assertEquals(64, defaults.maxRequestsPerHost());
        assertEquals(16, defaults.maxIdleConnections());
        assertEquals(Duration.ofMinutes(5), defaults.keepAliveDuration());

        assertThrows(JaException.class, () -> OkHttpTransportOptions.builder()
                .connectTimeout(Duration.ZERO).build());
        assertThrows(JaException.class, () -> OkHttpTransportOptions.builder()
                .readTimeout(Duration.ofSeconds(-1)).build());
        assertThrows(JaException.class, () -> OkHttpTransportOptions.builder()
                .writeTimeout(Duration.ZERO).build());
        assertThrows(JaException.class, () -> OkHttpTransportOptions.builder()
                .callTimeout(Duration.ZERO).build());
        assertThrows(JaException.class, () -> OkHttpTransportOptions.builder()
                .maxRequests(0).build());
        assertThrows(JaException.class, () -> OkHttpTransportOptions.builder()
                .maxRequestsPerHost(0).build());
        assertThrows(JaException.class, () -> OkHttpTransportOptions.builder()
                .maxRequests(8).maxRequestsPerHost(9).build());
        assertThrows(JaException.class, () -> OkHttpTransportOptions.builder()
                .maxIdleConnections(-1).build());
        assertThrows(JaException.class, () -> OkHttpTransportOptions.builder()
                .keepAliveDuration(Duration.ZERO).build());
    }

    /** Verifies 64 concurrent SSE streams reach the same host simultaneously without blocking. */
    @Test
    void allowsMoreThanFiveConcurrentSseStreamsToSameHost() throws Exception {
        int concurrent = 64;
        CountDownLatch allArrived = new CountDownLatch(concurrent);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        OkHttpTransportOptions options = OkHttpTransportOptions.defaults();
        // MockWebServer.start() hardcodes a listen backlog of 50, which drops or stalls excess
        // simultaneous loopback SYNs before they reach the dispatcher barrier.
        try (MockWebServer highBacklogServer = new MockWebServer()) {
            highBacklogServer.setServerSocketFactory(new HighBacklogServerSocketFactory(256));
            highBacklogServer.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    int current = active.incrementAndGet();
                    peak.accumulateAndGet(current, Math::max);
                    allArrived.countDown();
                    try {
                        if (!allArrived.await(15, TimeUnit.SECONDS)) {
                            return new MockResponse().setResponseCode(504).setBody("barrier timeout");
                        }
                        return new MockResponse()
                                .setResponseCode(200)
                                .setHeader("Content-Type", "text/event-stream")
                                .setBody("data: ok-" + request.getPath() + "\n\n");
                    } finally {
                        active.decrementAndGet();
                    }
                }
            });
            highBacklogServer.start();

            try (OkHttpTransport tuned = new OkHttpTransport(options);
                 ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<List<String>>> futures = new ArrayList<>();
                for (int index = 0; index < concurrent; index++) {
                    String path = "/sse/" + index;
                    futures.add(pool.submit(() -> {
                        List<String> events = new ArrayList<>();
                        tuned.streamSse(
                                new HttpRequestSpec(
                                        URI.create(highBacklogServer.url(path).toString()),
                                        "GET",
                                        Map.of(),
                                        null),
                                event -> events.add(event.data()),
                                CancellationToken.none());
                        return events;
                    }));
                }

                for (int index = 0; index < concurrent; index++) {
                    assertEquals(List.of("ok-/sse/" + index), futures.get(index).get(20, TimeUnit.SECONDS));
                }
                assertEquals(concurrent, peak.get());
            }
        }
    }

    /** Raises MockWebServer's listen backlog above its hardcoded default of 50 for high-concurrency tests. */
    private static final class HighBacklogServerSocketFactory extends ServerSocketFactory {
        private final int minBacklog;

        private HighBacklogServerSocketFactory(int minBacklog) {
            this.minBacklog = minBacklog;
        }

        @Override
        public ServerSocket createServerSocket() throws IOException {
            return new ServerSocket() {
                @Override
                public void bind(SocketAddress endpoint) throws IOException {
                    super.bind(endpoint, minBacklog);
                }

                @Override
                public void bind(SocketAddress endpoint, int backlog) throws IOException {
                    super.bind(endpoint, Math.max(backlog, minBacklog));
                }
            };
        }

        @Override
        public ServerSocket createServerSocket(int port) throws IOException {
            return new ServerSocket(port, minBacklog);
        }

        @Override
        public ServerSocket createServerSocket(int port, int backlog) throws IOException {
            return new ServerSocket(port, Math.max(backlog, minBacklog));
        }

        @Override
        public ServerSocket createServerSocket(int port, int backlog, InetAddress ifAddress)
                throws IOException {
            return new ServerSocket(port, Math.max(backlog, minBacklog), ifAddress);
        }
    }

    /** Verifies closing a wrapper transport leaves a caller-owned OkHttpClient usable. */
    @Test
    void closingCallerOwnedClientTransportDoesNotShutdownClient() {
        OkHttpClient shared = new OkHttpClient();
        try {
            OkHttpTransport wrapper = new OkHttpTransport(shared);
            wrapper.close();
            assertFalse(shared.dispatcher().executorService().isShutdown());
        } finally {
            shared.dispatcher().executorService().shutdown();
            shared.connectionPool().evictAll();
        }
    }

    /**
     * Verifies P1-02: a 503 response with {@code Retry-After: 0} triggers exactly one HTTP POST
     * inside a single transport call (no silent replay by OkHttp's RetryAndFollowUpInterceptor).
     */
    @Test
    void post503WithZeroRetryAfterIsNotReplayedInternally() {
        server.enqueue(new MockResponse()
                .setResponseCode(503)
                .setHeader("Retry-After", "0")
                .setBody("unavailable"));
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setBody("{\"ok\":true}"));

        JaException error = assertThrows(JaException.class, () -> transport.execute(
                HttpRequestSpec.post(
                        URI.create(server.url("/v1/chat/completions").toString()),
                        Map.of("Content-Type", "application/json"),
                        "{\"messages\":[]}"),
                CancellationToken.none()));

        assertEquals(503, error.httpStatus());
        assertTrue(error.retryable());
        assertEquals(1, server.getRequestCount());
    }

    /**
     * Verifies P1-02: streaming SSE POSTs also use one-shot bodies so OkHttp does not replay on
     * {@code 503} with {@code Retry-After: 0}.
     */
    @Test
    void streamSsePost503WithZeroRetryAfterIsNotReplayedInternally() {
        server.enqueue(new MockResponse()
                .setResponseCode(503)
                .setHeader("Retry-After", "0")
                .setBody("unavailable"));
        server.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: should-not-run\n\n"));

        JaException error = assertThrows(JaException.class, () -> transport.streamSse(
                HttpRequestSpec.post(
                        URI.create(server.url("/v1/responses").toString()),
                        Map.of("Content-Type", "application/json"),
                        "{\"input\":\"hi\"}"),
                event -> {
                },
                CancellationToken.none()));

        assertEquals(503, error.httpStatus());
        assertTrue(error.retryable());
        assertEquals(1, server.getRequestCount());
    }

    /**
     * Verifies P1-02: framework-owned clients do not follow 302 redirects, surfacing 302 directly
     * while leaving the redirect target untouched.
     */
    @Test
    void doesNotFollowRedirectsOnFrameworkOwnedClient() {
        AtomicInteger targetHits = new AtomicInteger();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                if ("/start".equals(request.getPath())) {
                    return new MockResponse()
                            .setResponseCode(302)
                            .setHeader("Location", server.url("/target").toString())
                            .setBody("redirect");
                }
                if ("/target".equals(request.getPath())) {
                    targetHits.incrementAndGet();
                    return new MockResponse().setResponseCode(200).setBody("ok");
                }
                return new MockResponse().setResponseCode(404);
            }
        });

        JaException error = assertThrows(JaException.class, () -> transport.execute(
                HttpRequestSpec.post(
                        URI.create(server.url("/start").toString()),
                        Map.of("Authorization", "Bearer test-only"),
                        "{\"prompt\":\"hi\"}"),
                CancellationToken.none()));

        assertEquals(302, error.httpStatus());
        assertFalse(error.retryable());
        assertEquals(1, server.getRequestCount());
        assertEquals(0, targetHits.get());
    }

    /**
     * Verifies P1-02: caller-supplied {@link OkHttpClient} instances retain their redirect policy
     * when wrapped by {@link OkHttpTransport}.
     */
    @Test
    void preservesCallerOwnedClientRedirectPolicy() {
        AtomicInteger targetHits = new AtomicInteger();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                if ("/start".equals(request.getPath())) {
                    return new MockResponse()
                            .setResponseCode(302)
                            .setHeader("Location", server.url("/target").toString());
                }
                if ("/target".equals(request.getPath())) {
                    targetHits.incrementAndGet();
                    return new MockResponse().setResponseCode(200).setBody("followed");
                }
                return new MockResponse().setResponseCode(404);
            }
        });
        OkHttpClient callerClient = new OkHttpClient.Builder().followRedirects(true).build();
        try (OkHttpTransport wrapper = new OkHttpTransport(callerClient)) {
            var response = wrapper.execute(
                    new HttpRequestSpec(URI.create(server.url("/start").toString()), "GET", Map.of(), null),
                    CancellationToken.none());
            assertEquals(200, response.statusCode());
            assertEquals("followed", response.body());
            assertEquals(1, targetHits.get());
        } finally {
            callerClient.dispatcher().executorService().shutdown();
            callerClient.connectionPool().evictAll();
        }
    }
}
