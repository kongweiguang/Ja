/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.infrastructure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.mcp.domain.McpRequestContext;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Real subprocess tests verifying line-delimited JSON-RPC, stderr ring buffer sanitization,
 * {@code list_changed} notifications, timeouts, and clean teardown on {@link StdioMcpTransport}.
 *
 * @author kongweiguang
 */
class StdioMcpTransportTest {
    /** Verifies round-trip requests, notifications, bounded sanitized stderr, and clean destroy. */
    @Test
    void subprocessRoundTripStderrSanitizationAndCleanClose() throws Exception {
        Path javaExecutable = findJavaExecutable();
        Assumptions.assumeTrue(javaExecutable != null, "java executable unavailable");
        Path classesDir = Path.of(
                StdioEchoServer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> command = List.of(
                javaExecutable.toString(),
                "-cp",
                classesDir.toString(),
                StdioEchoServer.class.getName());

        try (StdioMcpTransport transport = new StdioMcpTransport(
                "stdio-test",
                command,
                Map.of(),
                null,
                Duration.ofSeconds(5L),
                new JacksonJsonCodec(),
                2,
                1024)) {
            CountDownLatch listChanged = new CountDownLatch(1);
            try (AutoCloseable ignored = transport.onToolsListChanged(listChanged::countDown)) {
                JsonObject request = JsonObject.builder()
                        .put("jsonrpc", "2.0")
                        .put("id", 1L)
                        .put("method", "ping")
                        .put("params", JsonObject.empty())
                        .build();
                JsonObject response = transport.sendRequest(
                        request, Map.of(), McpRequestContext.of("stdio-test"), CancellationToken.none());
                assertEquals("pong", response.getObject("result").getString("reply"));
                assertTrue(transport.isAlive());
                assertTrue(listChanged.await(3L, TimeUnit.SECONDS));

                // Wait briefly so stderr pump drains the three lines into the size-2 ring buffer.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
                List<String> stderr = transport.stderrDiagnostics();
                while ((stderr.size() < 2 || !"stderr-final".equals(stderr.get(1)))
                        && System.nanoTime() < deadline) {
                    Thread.sleep(15L);
                    stderr = transport.stderrDiagnostics();
                }
                assertEquals(2, stderr.size());
                assertTrue(stderr.get(0).contains("[redacted]"));
                assertFalse(stderr.get(0).contains("secret-stdio-token"));
                assertEquals("stderr-final", stderr.get(1));
            }
            transport.close();
            assertFalse(transport.isAlive());
        }
    }

    /** Verifies a stalled subprocess request fails with {@link JaErrorCode#NETWORK_TIMEOUT}. */
    @Test
    void requestTimeoutMapsToNetworkTimeout() throws Exception {
        Path javaExecutable = findJavaExecutable();
        Assumptions.assumeTrue(javaExecutable != null, "java executable unavailable");
        Path classesDir = Path.of(
                StdioEchoServer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> command = List.of(
                javaExecutable.toString(),
                "-cp",
                classesDir.toString(),
                StdioEchoServer.class.getName());

        try (StdioMcpTransport transport = new StdioMcpTransport(
                "stdio-timeout",
                command,
                Map.of(),
                null,
                Duration.ofMillis(150L))) {
            JsonObject slowRequest = JsonObject.builder()
                    .put("jsonrpc", "2.0")
                    .put("id", 7L)
                    .put("method", "hang")
                    .put("params", JsonObject.empty())
                    .build();
            JaException error = assertThrows(
                    JaException.class,
                    () -> transport.sendRequest(
                            slowRequest,
                            Map.of(),
                            McpRequestContext.of("stdio-timeout"),
                            CancellationToken.none()));
            assertEquals(JaErrorCode.NETWORK_TIMEOUT, error.errorCode());
        }
    }

    /** Resolves the current JVM launcher across Windows and Unix platforms. */
    private static Path findJavaExecutable() {
        String javaHome = System.getProperty("java.home");
        if (javaHome == null || javaHome.isBlank()) {
            return null;
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        Path candidate = Path.of(javaHome, "bin", os.contains("win") ? "java.exe" : "java");
        return Files.isRegularFile(candidate) ? candidate : null;
    }

    /**
     * Minimal dependency-free stdio JSON-RPC helper launched as a real child JVM during tests.
     *
     * @author kongweiguang
     */
    public static final class StdioEchoServer {
        /** Prevents instantiation of the test subprocess entry point. */
        private StdioEchoServer() {
        }

        /** Echoes ping responses, emits {@code tools/list_changed}, and writes test stderr lines. */
        public static void main(String[] args) throws Exception {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(System.in, StandardCharsets.UTF_8));
            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(System.out, StandardCharsets.UTF_8));
            BufferedWriter stderr = new BufferedWriter(
                    new OutputStreamWriter(System.err, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.contains("\"hang\"")) {
                    Thread.sleep(5_000L);
                    continue;
                }
                if (line.contains("\"ping\"")) {
                    stderr.write("stderr-dropped\n");
                    stderr.write("Authorization: Bearer secret-stdio-token\n");
                    stderr.write("stderr-final\n");
                    stderr.flush();
                    writer.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n");
                    writer.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"reply\":\"pong\"}}\n");
                    writer.flush();
                }
            }
        }
    }
}
