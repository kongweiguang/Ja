/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.agent.mcp.McpRequestContext;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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

    /** Verifies a child process that stops reading stdin times out cleanly instead of hanging forever. */
    @Test
    void blockedStdinWriteTimesOutWithinDeadline() throws Exception {
        Path javaExecutable = findJavaExecutable();
        Assumptions.assumeTrue(javaExecutable != null, "java executable unavailable");
        Path classesDir = Path.of(
                StdioEchoServer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> command = List.of(
                javaExecutable.toString(),
                "-cp",
                classesDir.toString(),
                StdioEchoServer.class.getName(),
                "ignore-stdin");

        try (StdioMcpTransport transport = new StdioMcpTransport(
                "stdio-blocked-stdin",
                command,
                Map.of(),
                null,
                Duration.ofMillis(200L))) {
            JsonObject hugeRequest = JsonObject.builder()
                    .put("jsonrpc", "2.0")
                    .put("id", 9L)
                    .put("method", "bulk")
                    .put("params", JsonObject.builder().put("payload", "x".repeat(512 * 1024)).build())
                    .build();
            long start = System.nanoTime();
            McpTransportException error = assertThrows(
                    McpTransportException.class,
                    () -> transport.sendRequest(
                            hugeRequest,
                            Map.of(),
                            McpRequestContext.of("stdio-blocked-stdin"),
                            CancellationToken.none()));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertEquals(JaErrorCode.NETWORK_TIMEOUT, error.errorCode());
            assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, error.dispatchState());
            assertTrue(elapsedMillis < 3_000L, "Expected bounded write timeout, took " + elapsedMillis + "ms");
        }
    }

    /** Verifies oversized newline-less stdout frames fail fast without unbounded allocation. */
    @Test
    void hugeNewlineLessStdoutFrameIsRejectedWithoutOom() throws Exception {
        Path javaExecutable = findJavaExecutable();
        Assumptions.assumeTrue(javaExecutable != null, "java executable unavailable");
        Path classesDir = Path.of(
                StdioEchoServer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> command = List.of(
                javaExecutable.toString(),
                "-cp",
                classesDir.toString(),
                StdioEchoServer.class.getName(),
                "flood-stdout");

        try (StdioMcpTransport transport = new StdioMcpTransport(
                "stdio-flood",
                command,
                Map.of(),
                null,
                Duration.ofSeconds(3L),
                new JacksonJsonCodec(),
                8,
                1024,
                512,
                256)) {
            JsonObject request = JsonObject.builder()
                    .put("jsonrpc", "2.0")
                    .put("id", 1L)
                    .put("method", "ping")
                    .put("params", JsonObject.empty())
                    .build();
            McpTransportException error = assertThrows(
                    McpTransportException.class,
                    () -> transport.sendRequest(
                            request,
                            Map.of(),
                            McpRequestContext.of("stdio-flood"),
                            CancellationToken.none()));
            assertEquals(JaErrorCode.PROTOCOL_ERROR, error.errorCode());
            assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, error.dispatchState());
            assertTrue(error.getMessage().contains("exceeds maximum allowed size"));
        }
    }

    /** Verifies unexpected subprocess exit while a request is in flight reports {@link DispatchState#MAY_HAVE_BEEN_SENT}. */
    @Test
    void subprocessCrashMidCallReportsMaybeSent() throws Exception {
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
                "stdio-crash",
                command,
                Map.of(),
                null,
                Duration.ofSeconds(3L))) {
            JsonObject request = JsonObject.builder()
                    .put("jsonrpc", "2.0")
                    .put("id", 4L)
                    .put("method", "crash")
                    .put("params", JsonObject.empty())
                    .build();
            McpTransportException error = assertThrows(
                    McpTransportException.class,
                    () -> transport.sendRequest(
                            request,
                            Map.of(),
                            McpRequestContext.of("stdio-crash"),
                            CancellationToken.none()));
            assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, error.dispatchState());
            assertInstanceOf(JaException.class, error);
        }
    }

    /**
     * Verifies a queued writer that times out waiting for {@code writeLock} never writes to stdin
     * after the lock holder unblocks.
     */
    @Test
    void queuedWriteTimeoutNeverDispatchesAfterLockUnblocks(@TempDir Path tempDir) throws Exception {
        Path javaExecutable = findJavaExecutable();
        Assumptions.assumeTrue(javaExecutable != null, "java executable unavailable");
        Path classesDir = Path.of(
                StdioEchoServer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path logFile = tempDir.resolve("received-ids.log");
        List<String> command = List.of(
                javaExecutable.toString(),
                "-cp",
                classesDir.toString(),
                StdioEchoServer.class.getName(),
                "record-pings",
                logFile.toString());

        try (StdioMcpTransport transport = new StdioMcpTransport(
                "stdio-queued-timeout",
                command,
                Map.of(),
                null,
                Duration.ofMillis(250L))) {
            JsonObject requestA = pingRequest(1L);
            JsonObject responseA = transport.sendRequest(
                    requestA, Map.of(), McpRequestContext.of("stdio-queued-timeout"), CancellationToken.none());
            assertEquals("pong", responseA.getObject("result").getString("reply"));
            assertTrue(transport.isAlive());

            // Hold writeLock to simulate request A stalling before request B can acquire the write gate.
            transport.writeLock.lock();
            try {
                CompletableFuture<Throwable> outcomeB = CompletableFuture.supplyAsync(() -> {
                    try {
                        transport.sendRequest(
                                pingRequest(2L),
                                Map.of(),
                                McpRequestContext.of("stdio-queued-timeout"),
                                CancellationToken.none());
                        return null;
                    } catch (Throwable error) {
                        return error;
                    }
                });
                Throwable failureB = outcomeB.get(3L, TimeUnit.SECONDS);
                McpTransportException transportError =
                        assertInstanceOf(McpTransportException.class, failureB);
                assertEquals(JaErrorCode.NETWORK_TIMEOUT, transportError.errorCode());
                assertEquals(DispatchState.NOT_SENT, transportError.dispatchState());
                assertTrue(transportError.definitiveRejection());
            } finally {
                transport.writeLock.unlock();
            }

            // Give the cancelled/timed-out writer thread ample time to misbehave if it could still dispatch.
            Thread.sleep(250L);
            JsonObject responseC = transport.sendRequest(
                    pingRequest(3L),
                    Map.of(),
                    McpRequestContext.of("stdio-queued-timeout"),
                    CancellationToken.none());
            assertEquals("pong", responseC.getObject("result").getString("reply"));
            assertTrue(transport.isAlive());

            List<String> receivedIds = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            assertTrue(receivedIds.contains("1"));
            assertTrue(receivedIds.contains("3"));
            assertFalse(receivedIds.contains("2"), "Timed-out request B must never reach stdin: " + receivedIds);
        }
    }

    /**
     * Verifies an oversized stdout frame invalidates and terminates the subprocess generation so
     * the next request spawns a fresh subprocess instead of reusing the desynchronized process.
     */
    @Test
    void oversizedStdoutFrameInvalidatesAndRestartsSubprocessGeneration(@TempDir Path tempDir)
            throws Exception {
        Path javaExecutable = findJavaExecutable();
        Assumptions.assumeTrue(javaExecutable != null, "java executable unavailable");
        Path classesDir = Path.of(
                StdioEchoServer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path markerFile = tempDir.resolve("first-pid.txt");
        List<String> command = List.of(
                javaExecutable.toString(),
                "-cp",
                classesDir.toString(),
                StdioEchoServer.class.getName(),
                "flood-once-then-ping",
                markerFile.toString());

        try (StdioMcpTransport transport = new StdioMcpTransport(
                "stdio-restart",
                command,
                Map.of(),
                null,
                Duration.ofSeconds(3L),
                new JacksonJsonCodec(),
                8,
                1024,
                512,
                256)) {
            McpTransportException overflow = assertThrows(
                    McpTransportException.class,
                    () -> transport.sendRequest(
                            pingRequest(1L),
                            Map.of(),
                            McpRequestContext.of("stdio-restart"),
                            CancellationToken.none()));
            assertEquals(JaErrorCode.PROTOCOL_ERROR, overflow.errorCode());
            assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, overflow.dispatchState());
            assertFalse(transport.isAlive());

            long firstPid = Long.parseLong(Files.readString(markerFile, StandardCharsets.UTF_8).trim());
            JsonObject response = transport.sendRequest(
                    pingRequest(2L),
                    Map.of(),
                    McpRequestContext.of("stdio-restart"),
                    CancellationToken.none());
            assertEquals("pong", response.getObject("result").getString("reply"));
            long secondPid = Long.parseLong(response.getObject("result").getString("pid"));
            assertTrue(secondPid != firstPid, "Expected fresh subprocess generation after stdout overflow");
            assertTrue(transport.isAlive());
        }
    }

    /** Verifies twenty concurrent callers share exactly one generation handshake. */
    @Test
    void concurrentEnsureInitializedRunsExactlyOneHandshake() throws Exception {
        try (StdioMcpTransport transport = new StdioMcpTransport(
                "stdio-single-flight", echoCommand(), Map.of(), null, Duration.ofSeconds(5L))) {
            StdioMcpTransport.StdioSession session = transport.acquireSession(CancellationToken.none());
            AtomicInteger handshakes = new AtomicInteger();
            CountDownLatch ready = new CountDownLatch(20);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            StdioMcpTransport.CheckedInitAction action = (ignored, cancellation) -> {
                handshakes.incrementAndGet();
                entered.countDown();
                awaitLatch(release);
            };
            List<CompletableFuture<Throwable>> callers = new ArrayList<>();
            for (int index = 0; index < 20; index++) {
                callers.add(capture(() -> {
                    ready.countDown();
                    awaitLatch(start);
                    session.ensureInitialized(action, CancellationToken.none());
                }));
            }
            assertTrue(ready.await(3L, TimeUnit.SECONDS));
            start.countDown();
            assertTrue(entered.await(3L, TimeUnit.SECONDS));
            Thread.sleep(100L);
            release.countDown();
            for (CompletableFuture<Throwable> caller : callers) {
                assertNull(caller.get(5L, TimeUnit.SECONDS));
            }
            assertEquals(1, handshakes.get());

            session.ensureInitialized(
                    (ignored, cancellation) -> handshakes.incrementAndGet(), CancellationToken.none());
            assertEquals(1, handshakes.get());
        }
    }

    /** Verifies cancelling the first waiter does not cancel the shared handshake or its peers. */
    @Test
    void cancellingFirstWaiterLeavesPeerHandshakeRunning() throws Exception {
        try (StdioMcpTransport transport = new StdioMcpTransport(
                "stdio-cancel-waiter", echoCommand(), Map.of(), null, Duration.ofSeconds(5L));
                CancellationTokenSource firstCancellation = new CancellationTokenSource()) {
            StdioMcpTransport.StdioSession session = transport.acquireSession(CancellationToken.none());
            AtomicInteger handshakes = new AtomicInteger();
            AtomicBoolean initTokenCancelled = new AtomicBoolean(true);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            StdioMcpTransport.CheckedInitAction action = (ignored, cancellation) -> {
                handshakes.incrementAndGet();
                entered.countDown();
                awaitLatch(release);
                initTokenCancelled.set(cancellation.isCancelled());
            };
            CompletableFuture<Throwable> first = capture(
                    () -> session.ensureInitialized(action, firstCancellation));
            assertTrue(entered.await(3L, TimeUnit.SECONDS));
            CompletableFuture<Throwable> peer = capture(
                    () -> session.ensureInitialized(action, CancellationToken.none()));
            try {
                Thread.sleep(100L);
                firstCancellation.cancel("cancel only first waiter");
                Throwable firstFailure = first.get(3L, TimeUnit.SECONDS);
                McpTransportException cancelled =
                        assertInstanceOf(McpTransportException.class, firstFailure);
                assertEquals(DispatchState.NOT_SENT, cancelled.dispatchState());
                assertEquals(JaErrorCode.CANCELLED, cancelled.errorCode());
                assertFalse(peer.isDone());
                release.countDown();
                assertNull(peer.get(5L, TimeUnit.SECONDS));
                assertEquals(1, handshakes.get());
                assertFalse(initTokenCancelled.get());
            } finally {
                release.countDown();
            }
        }
    }

    /** Verifies handshake failure invalidates the generation and wakes every waiter. */
    @Test
    void handshakeFailureInvalidatesGenerationAndFailsWaiters() throws Exception {
        try (StdioMcpTransport transport = new StdioMcpTransport(
                "stdio-init-failure", echoCommand(), Map.of(), null, Duration.ofSeconds(5L))) {
            StdioMcpTransport.StdioSession session = transport.acquireSession(CancellationToken.none());
            long staleGeneration = session.generationId();
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            StdioMcpTransport.CheckedInitAction action = (ignored, cancellation) -> {
                entered.countDown();
                awaitLatch(release);
                throw JaException.protocolError("intentional handshake failure");
            };
            List<CompletableFuture<Throwable>> callers = new ArrayList<>();
            for (int index = 0; index < 2; index++) {
                callers.add(capture(() -> {
                    ready.countDown();
                    awaitLatch(start);
                    session.ensureInitialized(action, CancellationToken.none());
                }));
            }
            assertTrue(ready.await(3L, TimeUnit.SECONDS));
            start.countDown();
            assertTrue(entered.await(3L, TimeUnit.SECONDS));
            Thread.sleep(100L);
            release.countDown();
            for (CompletableFuture<Throwable> caller : callers) {
                assertInstanceOf(McpTransportException.class, caller.get(5L, TimeUnit.SECONDS));
            }
            assertFalse(session.isAlive());
            assertFalse(transport.isAlive());
            StdioMcpTransport.StdioSession replacement =
                    transport.acquireSession(CancellationToken.none());
            assertNotEquals(staleGeneration, replacement.generationId());
        }
    }

    /** Verifies close completes shared initialization exceptionally instead of leaving waiters blocked. */
    @Test
    void closeWakesInitializationWaiters() throws Exception {
        StdioMcpTransport transport = new StdioMcpTransport(
                "stdio-close-init", echoCommand(), Map.of(), null, Duration.ofSeconds(5L));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            StdioMcpTransport.StdioSession session = transport.acquireSession(CancellationToken.none());
            StdioMcpTransport.CheckedInitAction action = (ignored, cancellation) -> {
                entered.countDown();
                awaitLatch(release);
            };
            CompletableFuture<Throwable> waiter = capture(
                    () -> session.ensureInitialized(action, CancellationToken.none()));
            assertTrue(entered.await(3L, TimeUnit.SECONDS));
            transport.close();
            Throwable failure = waiter.get(3L, TimeUnit.SECONDS);
            assertEquals(JaErrorCode.CANCELLED, ((JaException) failure).errorCode());
            assertFalse(session.isAlive());
        } finally {
            release.countDown();
            transport.close();
        }
    }

    /** Verifies stdio preserves response-received rejection certainty for JSON-RPC errors. */
    @Test
    void stdioJsonRpcErrorsPreserveRejectionClassification() throws Exception {
        for (int code : new int[] {-32602, -32603}) {
            try (StdioMcpTransport transport = new StdioMcpTransport(
                    "stdio-rpc-error",
                    echoCommand("rpc-error", Integer.toString(code)),
                    Map.of(),
                    null,
                    Duration.ofSeconds(3L))) {
                StdioMcpTransport.StdioSession session =
                        transport.acquireSession(CancellationToken.none());
                McpTransportException failure = assertThrows(
                        McpTransportException.class,
                        () -> session.sendRequest("fail", JsonObject.empty(), CancellationToken.none()));
                assertEquals(DispatchState.RESPONSE_RECEIVED, failure.dispatchState());
                assertEquals(code == -32602, failure.definitiveRejection());
                assertEquals(JaErrorCode.PROTOCOL_ERROR, failure.errorCode());
            }
        }
    }

    /** Verifies a non-canonical string id is not allowed to complete numeric request id 1. */
    @Test
    void nonCanonicalStringIdNeverResolvesRequest() throws Exception {
        List<String> command = echoCommand("padded-id");
        try (StdioMcpTransport transport = new StdioMcpTransport(
                "stdio-padded-id", command, Map.of(), null, Duration.ofMillis(400L))) {
            McpTransportException failure = assertThrows(
                    McpTransportException.class,
                    () -> transport.sendRequest(
                            pingRequest(1L),
                            Map.of(),
                            McpRequestContext.of("stdio-padded-id"),
                            CancellationToken.none()));
            assertEquals(JaErrorCode.NETWORK_TIMEOUT, failure.errorCode());
            assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, failure.dispatchState());
        }
    }

    /** Verifies a stale pinned session fails instead of spawning a replacement process. */
    @Test
    void pinnedSessionNeverRespawnsAfterGenerationInvalidation(@TempDir Path tempDir) throws Exception {
        Path marker = tempDir.resolve("generation.pid");
        List<String> command = echoCommand("flood-once-then-ping", marker.toString());
        try (StdioMcpTransport transport = new StdioMcpTransport(
                "stdio-pinned",
                command,
                Map.of(),
                null,
                Duration.ofSeconds(3L),
                new JacksonJsonCodec(),
                8,
                1024,
                512,
                256)) {
            StdioMcpTransport.StdioSession session = transport.acquireSession(CancellationToken.none());
            assertThrows(
                    McpTransportException.class,
                    () -> session.sendRequest("ping", JsonObject.empty(), CancellationToken.none()));
            assertFalse(session.isAlive());

            McpTransportException stale = assertThrows(
                    McpTransportException.class,
                    () -> session.sendRequest("ping", JsonObject.empty(), CancellationToken.none()));
            assertEquals(DispatchState.NOT_SENT, stale.dispatchState());
            assertFalse(transport.isAlive());
        }
    }

    /** Verifies fingerprints are stable, drift-sensitive, and independent of process/timeout state. */
    @Test
    void environmentFingerprintIsDeterministicAndDriftSensitive(@TempDir Path tempDir) {
        String secret = "plain-text-environment-secret";
        String baseline = fingerprint(
                "one", List.of("java", "a b"), Map.of("Z", "last", "A", secret),
                tempDir, Duration.ofSeconds(1L), null);
        String same = fingerprint(
                "two", List.of("java", "a b"), Map.of("A", secret, "Z", "last"),
                tempDir.resolve(".").normalize(), Duration.ofSeconds(99L), null);
        assertEquals(baseline, same);
        assertTrue(baseline.matches("[0-9a-f]{64}"));
        assertFalse(baseline.contains(secret));

        assertNotEquals(baseline, fingerprint(
                "one", List.of("java", "a", "b"), Map.of("Z", "last", "A", secret),
                tempDir, Duration.ofSeconds(1L), null));
        assertNotEquals(baseline, fingerprint(
                "one", List.of("java", "a b"), Map.of("Z", "last", "A", "changed"),
                tempDir, Duration.ofSeconds(1L), null));
        assertNotEquals(baseline, fingerprint(
                "one", List.of("java", "a b"), Map.of("Z", "last", "A", secret),
                tempDir.resolve("other"), Duration.ofSeconds(1L), null));
        assertNotEquals(baseline, fingerprint(
                "one", List.of("java", "a b"), Map.of("Z", "last", "A", secret),
                tempDir, Duration.ofSeconds(1L), "revision-1"));
        assertNotEquals(
                fingerprint("one", List.of("java"), Map.of(), null, Duration.ofSeconds(1L), null),
                fingerprint("one", List.of("java"), Map.of(), null, Duration.ofSeconds(1L), ""));
    }

    /** Builds a minimal JSON-RPC ping request with the supplied numeric id. */
    private static JsonObject pingRequest(long id) {
        return JsonObject.builder()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("method", "ping")
                .put("params", JsonObject.empty())
                .build();
    }

    /** Runs a blocking test action on a virtual thread and captures its failure as a value. */
    private static CompletableFuture<Throwable> capture(CheckedRunnable action) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                action.run();
                return null;
            } catch (Throwable error) {
                return error;
            }
        }, Thread::startVirtualThread);
    }

    /** Waits for a test latch with a finite bound and preserves interruption. */
    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5L, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for test latch");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw JaException.cancelled("Test latch interrupted", error);
        }
    }

    /** Allows subprocess test actions to use checked setup operations. */
    @FunctionalInterface
    private interface CheckedRunnable {
        /** Runs one test action. */
        void run() throws Exception;
    }

    /** Builds a real child-JVM command with optional echo-server mode arguments. */
    private static List<String> echoCommand(String... arguments) throws Exception {
        Path javaExecutable = findJavaExecutable();
        Assumptions.assumeTrue(javaExecutable != null, "java executable unavailable");
        Path classesDir = Path.of(
                StdioEchoServer.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> command = new ArrayList<>();
        command.add(javaExecutable.toString());
        command.add("-cp");
        command.add(classesDir.toString());
        command.add(StdioEchoServer.class.getName());
        command.addAll(List.of(arguments));
        return List.copyOf(command);
    }

    /** Computes a fingerprint without starting a subprocess. */
    private static String fingerprint(
            String serverId,
            List<String> command,
            Map<String, String> environment,
            Path workingDirectory,
            Duration timeout,
            String environmentRevision) {
        try (StdioMcpTransport transport = new StdioMcpTransport(
                serverId, command, environment, workingDirectory, timeout, environmentRevision)) {
            return transport.environmentFingerprint();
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

        /** Echoes ping responses, simulates hangs/crashes/floods, and writes test stderr lines. */
        public static void main(String[] args) throws Exception {
            if (args.length > 0 && "ignore-stdin".equals(args[0])) {
                Thread.sleep(10_000L);
                return;
            }
            if (args.length > 0 && "flood-stdout".equals(args[0])) {
                byte[] chunk = new byte[1024];
                java.util.Arrays.fill(chunk, (byte) 'a');
                for (int i = 0; i < 64; i++) {
                    System.out.write(chunk);
                }
                System.out.flush();
                Thread.sleep(5_000L);
                return;
            }
            if (args.length > 0 && "flood-once-then-ping".equals(args[0])) {
                Path marker = Path.of(args[1]);
                if (!Files.exists(marker)) {
                    Files.writeString(
                            marker,
                            Long.toString(ProcessHandle.current().pid()),
                            StandardCharsets.UTF_8);
                    byte[] chunk = new byte[1024];
                    java.util.Arrays.fill(chunk, (byte) 'a');
                    for (int i = 0; i < 64; i++) {
                        System.out.write(chunk);
                    }
                    System.out.flush();
                    Thread.sleep(5_000L);
                    return;
                }
            }
            Path recordLog = args.length > 1 && "record-pings".equals(args[0])
                    ? Path.of(args[1])
                    : null;
            boolean paddedId = args.length > 0 && "padded-id".equals(args[0]);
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
                if (line.contains("\"crash\"")) {
                    System.exit(2);
                    return;
                }
                if (line.contains("\"fail\"") && args.length > 1 && "rpc-error".equals(args[0])) {
                    String id = extractNumericId(line);
                    writer.write("{\"jsonrpc\":\"2.0\",\"id\":" + id
                            + ",\"error\":{\"code\":" + args[1]
                            + ",\"message\":\"requested failure\"}}\n");
                    writer.flush();
                    continue;
                }
                if (line.contains("\"ping\"")) {
                    String id = extractNumericId(line);
                    if (recordLog != null) {
                        Files.writeString(
                                recordLog,
                                id + "\n",
                                StandardCharsets.UTF_8,
                                StandardOpenOption.CREATE,
                                StandardOpenOption.APPEND);
                    }
                    stderr.write("stderr-dropped\n");
                    stderr.write("Authorization: Bearer secret-stdio-token\n");
                    stderr.write("stderr-final\n");
                    stderr.flush();
                    writer.write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n");
                    writer.write("{\"jsonrpc\":\"2.0\",\"id\":"
                            + (paddedId ? "\"01\"" : id)
                            + ",\"result\":{\"reply\":\"pong\",\"pid\":\""
                            + ProcessHandle.current().pid()
                            + "\"}}\n");
                    writer.flush();
                }
            }
        }

        /** Extracts the numeric id field from a compact JSON-RPC line without external dependencies. */
        private static String extractNumericId(String line) {
            int start = line.indexOf("\"id\":");
            if (start < 0) {
                return "1";
            }
            int index = start + 5;
            while (index < line.length() && Character.isWhitespace(line.charAt(index))) {
                index++;
            }
            int end = index;
            while (end < line.length() && Character.isDigit(line.charAt(end))) {
                end++;
            }
            return end > index ? line.substring(index, end) : "1";
        }
    }
}
