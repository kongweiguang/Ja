/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.domain.spi.SseEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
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
}
