/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.mcp.McpCallResult;
import io.github.kongweiguang.ja.agent.mcp.McpExtension;
import io.github.kongweiguang.ja.agent.mcp.McpPromptResult;
import io.github.kongweiguang.ja.agent.mcp.McpRequestContext;
import io.github.kongweiguang.ja.agent.mcp.McpResourceContent;
import io.github.kongweiguang.ja.agent.mcp.McpServerConfig;
import io.github.kongweiguang.ja.agent.mcp.McpServerStatus;
import io.github.kongweiguang.ja.agent.mcp.McpToolAdapter;
import io.github.kongweiguang.ja.agent.mcp.McpToolDescriptor;
import io.github.kongweiguang.ja.agent.mcp.support.McpTestSupport;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.provider.MockModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Real child-process tests for stdio protocol composition, dispatch safety, drift, and lifecycle.
 *
 * @author kongweiguang
 */
class StdioMcpClientTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(3L);

    /** Verifies a model-driven stdio tool call completes and owned close destroys the child PID. */
    @Test
    void realRuntimeExecutesStdioToolAndCloseDestroysSubprocess(@TempDir Path tempDir)
            throws Exception {
        AtomicLong childPid = new AtomicLong();
        try (McpExtension extension = McpExtension.stdio(
                config(TIMEOUT), command(tempDir, "normal"))) {
            assertEquals(ResourceOwnership.OWNED, extension.ownership());
            List<AgentTool> discovered = extension.tools();
            assertEquals(1, discovered.size());
            assertEquals("mcp_stdio_test_echo", discovered.getFirst().definition().name());
            childPid.set(readLatestPid(tempDir));

            MockModelProvider provider = new MockModelProvider()
                    .enqueueToolCall(
                            "call-stdio-1",
                            discovered.getFirst().definition().name(),
                            JsonObject.builder().put("text", "hello").build());
            try (AgentRuntime runtime = AgentRuntime.builder()
                    .model(ModelRef.mock("test-model"))
                    .providerRegistry(new ProviderRegistry(List.of(provider)))
                    .extension(extension)
                    .build()) {
                AgentSession session = runtime.openSession();
                AgentResult<String> result = session
                        .prompt("start")
                        .result()
                        .toCompletableFuture()
                        .get(10L, TimeUnit.SECONDS);

                assertEquals(RunState.COMPLETED, result.state());
                List<ToolResultMessage> toolResults = session.readActive().activeEntries().stream()
                        .filter(entry -> entry.type() == EntryType.MESSAGE)
                        .map(entry -> MessageCodec.fromJson(entry.payload()))
                        .filter(ToolResultMessage.class::isInstance)
                        .map(ToolResultMessage.class::cast)
                        .toList();
                assertEquals(1, toolResults.size());
                assertFalse(toolResults.getFirst().isError());
                assertEquals("stdio-ok", McpTestSupport.text(toolResults.getFirst()));
            }
        }

        assertTrue(ProcessHandle.of(childPid.get())
                .map(handle -> !handle.isAlive())
                .orElse(true));
    }

    /** Verifies twenty concurrent first discoveries share one initialize and initialized notification. */
    @Test
    void twentyConcurrentFirstCallersShareExactlyOneHandshake(@TempDir Path tempDir)
            throws Exception {
        try (StdioMcpClient client = newClient(tempDir, "normal", TIMEOUT)) {
            ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
            try {
                CountDownLatch ready = new CountDownLatch(20);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<List<McpToolDescriptor>>> callers = new ArrayList<>();
                for (int index = 0; index < 20; index++) {
                    callers.add(executor.submit(() -> {
                        ready.countDown();
                        awaitLatch(start);
                        return client.listTools(CancellationToken.none());
                    }));
                }
                assertTrue(ready.await(3L, TimeUnit.SECONDS));
                start.countDown();
                for (Future<List<McpToolDescriptor>> caller : callers) {
                    assertEquals(1, caller.get(5L, TimeUnit.SECONDS).size());
                }
            } finally {
                executor.shutdownNow();
            }
        }

        assertEquals(1, countMethod(tempDir, "initialize"));
        assertEquals(1, countMethod(tempDir, "notifications/initialized"));
        assertEquals(20, countMethod(tempDir, "tools/list"));
        assertEquals(1, launchCount(tempDir));
    }

    /** Verifies a crash after initialize response is pre-call NOT_SENT and the next call re-handshakes. */
    @Test
    void crashAfterInitializeResponseIsNotSentAndNextCallRecovers(@TempDir Path tempDir)
            throws Exception {
        McpServerConfig config = config(TIMEOUT);
        StdioMcpTransport transport = new StdioMcpTransport(
                config.id(),
                command(tempDir, "hold-initialize"),
                Map.of(),
                null,
                TIMEOUT);
        try (transport; StdioMcpClient client = new StdioMcpClient(config, transport)) {
            CompletableFuture<Throwable> first = capture(
                    () -> client.callTool("echo", JsonObject.empty(), CancellationToken.none()));
            awaitMethod(tempDir, "initialize", 1);

            // Hold the notification writer after the child publishes its initialize response.
            transport.writeLock.lock();
            try {
                Files.writeString(tempDir.resolve("release-initialize.txt"), "release");
                waitUntil(() -> transport.writeLock.hasQueuedThreads(), 3L);
                restartAndWait(client, tempDir, 1);
            } finally {
                transport.writeLock.unlock();
            }

            McpTransportException failure =
                    assertInstanceOf(McpTransportException.class, first.get(3L, TimeUnit.SECONDS));
            assertEquals(DispatchState.NOT_SENT, failure.dispatchState());
            assertEquals(0, countMethod(tempDir, "tools/call"));

            McpCallResult recovered =
                    client.callTool("echo", JsonObject.empty(), CancellationToken.none());
            assertEquals("stdio-ok", text(recovered));
            assertEquals(2, launchCount(tempDir));
            assertEquals(2, countMethod(tempDir, "initialize"));
            assertEquals(1, countMethod(tempDir, "notifications/initialized"));
        }
    }

    /** Verifies a crash after initialized but before tools/call is never outcome-unknown. */
    @Test
    void crashAfterInitializedBeforeCallIsNotSentAndNextCallRecovers(@TempDir Path tempDir)
            throws Exception {
        McpServerConfig config = config(TIMEOUT);
        StdioMcpTransport transport = new StdioMcpTransport(
                config.id(), command(tempDir, "normal"), Map.of(), null, TIMEOUT);
        try (transport; StdioMcpClient client = new StdioMcpClient(config, transport)) {
            client.initialize(CancellationToken.none());

            // Queue the call writer without dispatching it, then crash its already initialized generation.
            transport.writeLock.lock();
            CompletableFuture<Throwable> first;
            try {
                first = capture(
                        () -> client.callTool("echo", JsonObject.empty(), CancellationToken.none()));
                waitUntil(() -> transport.writeLock.hasQueuedThreads(), 3L);
                restartAndWait(client, tempDir, 1);
            } finally {
                transport.writeLock.unlock();
            }

            McpTransportException failure =
                    assertInstanceOf(McpTransportException.class, first.get(3L, TimeUnit.SECONDS));
            assertEquals(DispatchState.NOT_SENT, failure.dispatchState());
            assertEquals(0, countMethod(tempDir, "tools/call"));

            McpCallResult recovered =
                    client.callTool("echo", JsonObject.empty(), CancellationToken.none());
            assertEquals("stdio-ok", text(recovered));
            assertEquals(2, launchCount(tempDir));
            assertEquals(2, countMethod(tempDir, "initialize"));
        }
    }

    /** Verifies mid-pagination crash neither respawns implicitly nor carries a cursor into a new generation. */
    @Test
    void crashMidPaginationDoesNotRespawnOrReuseStaleCursor(@TempDir Path tempDir)
            throws Exception {
        try (StdioMcpClient client = newClient(tempDir, "crash-pagination-1", TIMEOUT)) {
            McpTransportException failure = assertThrows(
                    McpTransportException.class,
                    () -> client.listTools(CancellationToken.none()));
            assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, failure.dispatchState());
            waitUntil(() -> !client.isAlive(), 3L);
            assertEquals(1, launchCount(tempDir));

            assertEquals(1, client.listTools(CancellationToken.none()).size());
            assertEquals(2, launchCount(tempDir));
            List<String> secondGenerationLists = readLog(tempDir).stream()
                    .filter(line -> line.startsWith("g=2 method=tools/list "))
                    .toList();
            assertEquals(1, secondGenerationLists.size());
            assertFalse(secondGenerationLists.getFirst().contains("\"cursor\""));
        }
    }

    /** Verifies cancelling one handshake waiter leaves the shared handshake and its peer intact. */
    @Test
    void cancellingHandshakeWaiterDoesNotCancelPeer(@TempDir Path tempDir) throws Exception {
        try (StdioMcpClient client = newClient(tempDir, "hold-initialize", TIMEOUT);
                CancellationTokenSource firstCancellation = new CancellationTokenSource()) {
            CompletableFuture<Throwable> first = capture(
                    () -> client.initialize(firstCancellation));
            awaitMethod(tempDir, "initialize", 1);
            CountDownLatch peerStarted = new CountDownLatch(1);
            CompletableFuture<List<McpToolDescriptor>> peer = CompletableFuture.supplyAsync(() -> {
                peerStarted.countDown();
                return client.listTools(CancellationToken.none());
            }, Thread::startVirtualThread);
            assertTrue(peerStarted.await(3L, TimeUnit.SECONDS));

            firstCancellation.cancel("cancel only the first waiter");
            Throwable firstFailure = first.get(3L, TimeUnit.SECONDS);
            McpTransportException cancelled =
                    assertInstanceOf(McpTransportException.class, firstFailure);
            assertEquals(DispatchState.NOT_SENT, cancelled.dispatchState());
            assertEquals(JaErrorCode.CANCELLED, cancelled.errorCode());
            assertFalse(peer.isDone());

            Files.writeString(tempDir.resolve("release-initialize.txt"), "release");
            assertEquals(1, peer.get(5L, TimeUnit.SECONDS).size());
            assertEquals(1, countMethod(tempDir, "initialize"));
            assertEquals(1, countMethod(tempDir, "notifications/initialized"));
        }
    }

    /** Verifies a committed side effect followed by crash is outcome-unknown and never auto-replayed. */
    @Test
    void sideEffectThenCrashMapsToOutcomeUnknownWithoutReplay(@TempDir Path tempDir)
            throws Exception {
        try (StdioMcpClient client =
                newClient(tempDir, "crash-after-side-effect-1", TIMEOUT)) {
            McpToolDescriptor descriptor = client.listTools(CancellationToken.none()).getFirst();
            assertEquals("debit", descriptor.name());
            McpToolAdapter adapter = new McpToolAdapter(config(TIMEOUT), descriptor, client);

            Throwable failure = adapterFailure(adapter);
            ToolOutcomeUnknownException unknown =
                    assertInstanceOf(ToolOutcomeUnknownException.class, failure);
            McpTransportException transport =
                    assertInstanceOf(McpTransportException.class, unknown.getCause());
            assertEquals(DispatchState.MAY_HAVE_BEEN_SENT, transport.dispatchState());
            assertEquals(1, readSideEffects(tempDir).size());

            Thread.sleep(100L);
            assertEquals(1, readSideEffects(tempDir).size());
        }
    }

    /** Verifies tool errors, definitive rejection, and ambiguous JSON-RPC errors keep distinct mappings. */
    @Test
    void toolAndJsonRpcErrorsPreserveOutcomeClassification(@TempDir Path tempDir)
            throws Exception {
        try (StdioMcpClient client = newClient(tempDir, "errors", TIMEOUT)) {
            List<McpToolDescriptor> descriptors = client.listTools(CancellationToken.none());
            McpServerConfig config = config(TIMEOUT);

            ToolResult toolError = executeAdapter(
                    new McpToolAdapter(config, tool(descriptors, "toolError"), client));
            assertTrue(toolError.isError());
            assertEquals("remote-error", toolError.text());

            Throwable invalid = adapterFailure(
                    new McpToolAdapter(config, tool(descriptors, "invalid"), client));
            assertFalse(invalid instanceof ToolOutcomeUnknownException);
            McpTransportException definitive = assertInstanceOf(McpTransportException.class, invalid);
            assertEquals(DispatchState.RESPONSE_RECEIVED, definitive.dispatchState());
            assertTrue(definitive.definitiveRejection());

            for (String name : List.of("internal", "serverError")) {
                Throwable failure = adapterFailure(
                        new McpToolAdapter(config, tool(descriptors, name), client));
                ToolOutcomeUnknownException unknown =
                        assertInstanceOf(ToolOutcomeUnknownException.class, failure);
                McpTransportException ambiguous =
                        assertInstanceOf(McpTransportException.class, unknown.getCause());
                assertEquals(DispatchState.RESPONSE_RECEIVED, ambiguous.dispatchState());
                assertFalse(ambiguous.definitiveRejection());
            }
        }
    }

    /** Verifies inputSchema and description drift after restart are NOT_SENT and notify asynchronously. */
    @Test
    void schemaAndDescriptionDriftAfterRestartAreNotSent(@TempDir Path tempDir)
            throws Exception {
        assertDriftRejected(tempDir.resolve("schema"), "schema-drift");
        assertDriftRejected(tempDir.resolve("description"), "description-drift");
    }

    /** Verifies a tool that vanishes after restart is NOT_SENT, has no side effect, and notifies. */
    @Test
    void vanishedToolAfterRestartIsNotSentAndNotifies(@TempDir Path tempDir) throws Exception {
        assertDriftRejected(tempDir, "tool-vanishes");
    }

    /** Verifies semantically identical reordered schema succeeds on the replacement generation. */
    @Test
    void identicalCanonicalSchemaAfterRestartSucceeds(@TempDir Path tempDir) throws Exception {
        try (StdioMcpClient client = newClient(tempDir, "identical-restart", TIMEOUT)) {
            assertEquals("debit", client.listTools(CancellationToken.none()).getFirst().name());
            restartAndWait(client, tempDir, 1);

            McpCallResult result =
                    client.callTool("debit", JsonObject.empty(), CancellationToken.none());
            assertEquals("debit-ok", text(result));
            assertEquals(2, launchCount(tempDir));
            assertEquals(1, readSideEffects(tempDir).size());
        }
    }

    /** Verifies changes to other tools notify listeners without blocking an unchanged target call. */
    @Test
    void otherToolDriftNotifiesButIdenticalTargetCallSucceeds(@TempDir Path tempDir)
            throws Exception {
        try (StdioMcpClient client = newClient(tempDir, "other-tool-drift", TIMEOUT)) {
            client.listTools(CancellationToken.none());
            CountDownLatch changed = new CountDownLatch(1);
            try (AutoCloseable ignored = client.onToolsListChanged(changed::countDown)) {
                restartAndWait(client, tempDir, 1);
                McpCallResult result =
                        client.callTool("debit", JsonObject.empty(), CancellationToken.none());
                assertEquals("debit-ok", text(result));
                assertTrue(changed.await(3L, TimeUnit.SECONDS));
                assertEquals(1, readSideEffects(tempDir).size());
            }
        }
    }

    /** Verifies a padded string response id cannot complete numeric initialize request id 1. */
    @Test
    void nonCanonicalResponseIdDoesNotCompleteInitializeRequest(@TempDir Path tempDir)
            throws Exception {
        try (StdioMcpClient client = newClient(
                tempDir, "padded-initialize-id", Duration.ofMillis(300L))) {
            McpTransportException failure = assertThrows(
                    McpTransportException.class,
                    () -> client.callTool("echo", JsonObject.empty(), CancellationToken.none()));
            assertEquals(DispatchState.NOT_SENT, failure.dispatchState());
            assertEquals(JaErrorCode.NETWORK_TIMEOUT, failure.errorCode());
            assertEquals(1, countMethod(tempDir, "initialize"));
            assertEquals(0, countMethod(tempDir, "tools/call"));
        }
    }

    /** Verifies borrowed client close detaches callbacks but leaves the caller-owned transport usable. */
    @Test
    void borrowedTransportSurvivesClientClose(@TempDir Path tempDir) throws Exception {
        McpServerConfig config = config(TIMEOUT);
        StdioMcpTransport transport = new StdioMcpTransport(
                config.id(), command(tempDir, "notify-on-ping"), Map.of(), null, TIMEOUT);
        try (transport; StdioMcpClient client = new StdioMcpClient(config, transport)) {
            CountDownLatch listener = new CountDownLatch(1);
            try (AutoCloseable ignored = client.onToolsListChanged(listener::countDown)) {
                client.initialize(CancellationToken.none());
                long pid = readLatestPid(tempDir);
                client.close();

                assertTrue(transport.isAlive());
                assertTrue(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
                JsonObject ping = JsonObject.builder()
                        .put("jsonrpc", "2.0")
                        .put("id", 99L)
                        .put("method", "ping")
                        .put("params", JsonObject.empty())
                        .build();
                JsonObject response = transport.sendRequest(
                        ping,
                        Map.of(),
                        McpRequestContext.of(config.id()),
                        CancellationToken.none());
                assertTrue(response.containsKey("result"));
                assertEquals(1L, listener.getCount());
            }
        }
        assertFalse(transport.isAlive());
    }

    /** Verifies a notification listener can re-enter listTools without deadlocking the stdout pump. */
    @Test
    void asynchronousListenerCanReenterListTools(@TempDir Path tempDir) throws Exception {
        try (StdioMcpClient client = newClient(tempDir, "notify-on-call", TIMEOUT)) {
            client.listTools(CancellationToken.none());
            CountDownLatch listenerDone = new CountDownLatch(1);
            AtomicInteger listenerLists = new AtomicInteger();
            AtomicReference<Throwable> listenerFailure = new AtomicReference<>();
            try (AutoCloseable ignored = client.onToolsListChanged(() -> {
                try {
                    listenerLists.addAndGet(client.listTools(CancellationToken.none()).size());
                } catch (Throwable error) {
                    listenerFailure.set(error);
                } finally {
                    listenerDone.countDown();
                }
            })) {
                McpCallResult result =
                        client.callTool("echo", JsonObject.empty(), CancellationToken.none());
                assertEquals("stdio-ok", text(result));
                assertTrue(listenerDone.await(3L, TimeUnit.SECONDS));
                assertNull(listenerFailure.get());
                assertEquals(1, listenerLists.get());
            }
        }
    }

    /** Verifies resources, prompts, and probe all succeed over the same real subprocess. */
    @Test
    void resourcesPromptsAndProbeRoundTrip(@TempDir Path tempDir) throws Exception {
        try (StdioMcpClient client = newClient(tempDir, "normal", TIMEOUT)) {
            assertEquals(1, client.listResources(CancellationToken.none()).size());
            McpResourceContent resource =
                    client.readResource("file:///sample.txt", CancellationToken.none());
            assertEquals("resource-ok", resource.text());

            assertEquals(1, client.listPrompts(CancellationToken.none()).size());
            McpPromptResult prompt = client.getPrompt(
                    "welcome", Map.of("topic", "test"), CancellationToken.none());
            assertEquals(1, prompt.messages().size());
            assertEquals(
                    "prompt-ok",
                    ((TextContent) prompt.messages().getFirst().content().getFirst()).text());

            McpServerStatus probe = client.probe(CancellationToken.none());
            assertTrue(probe.available());
            assertEquals(1, probe.toolCount());
            assertNull(probe.errorMessage());
            assertEquals(1, launchCount(tempDir));
        }
    }

    /** Verifies blank tool names fail before process creation with a definitive NOT_SENT state. */
    @Test
    void blankToolNameIsNotSentWithoutStartingProcess(@TempDir Path tempDir) throws Exception {
        try (StdioMcpClient client = newClient(tempDir, "normal", TIMEOUT)) {
            McpTransportException failure = assertThrows(
                    McpTransportException.class,
                    () -> client.callTool(" ", JsonObject.empty(), CancellationToken.none()));
            assertEquals(DispatchState.NOT_SENT, failure.dispatchState());
            assertEquals(JaErrorCode.INVALID_ARGUMENT, failure.errorCode());
            assertEquals(0, launchCount(tempDir));
        }
    }

    /** Exercises one drift mode and asserts notification, generation replacement, and zero side effects. */
    private static void assertDriftRejected(Path stateDirectory, String mode) throws Exception {
        try (StdioMcpClient client = newClient(stateDirectory, mode, TIMEOUT)) {
            assertEquals("debit", client.listTools(CancellationToken.none()).getFirst().name());
            CountDownLatch changed = new CountDownLatch(1);
            try (AutoCloseable ignored = client.onToolsListChanged(changed::countDown)) {
                restartAndWait(client, stateDirectory, 1);
                McpTransportException failure = assertThrows(
                        McpTransportException.class,
                        () -> client.callTool(
                                "debit", JsonObject.empty(), CancellationToken.none()));
                assertEquals(DispatchState.NOT_SENT, failure.dispatchState());
                assertTrue(failure.getMessage().contains("drifted or vanished"));
                assertTrue(changed.await(3L, TimeUnit.SECONDS));
                assertEquals(0, readSideEffects(stateDirectory).size());
                assertEquals(2, launchCount(stateDirectory));
            }
        }
    }

    /** Creates a client with an isolated child command and stdio configuration. */
    private static StdioMcpClient newClient(Path stateDirectory, String mode, Duration timeout)
            throws Exception {
        return new StdioMcpClient(config(timeout), command(stateDirectory, mode));
    }

    /** Creates a stdio configuration with approval disabled for direct client and runtime tests. */
    private static McpServerConfig config(Duration timeout) {
        return McpServerConfig.stdio("stdio-test", timeout, false, null);
    }

    /** Builds a real child-JVM command using only the test classes and JDK. */
    private static List<String> command(Path stateDirectory, String mode) throws Exception {
        String javaHome = System.getProperty("java.home");
        Assumptions.assumeTrue(javaHome != null && !javaHome.isBlank(), "java.home unavailable");
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        Path javaExecutable = Path.of(javaHome, "bin", os.contains("win") ? "java.exe" : "java");
        Assumptions.assumeTrue(Files.isRegularFile(javaExecutable), "java executable unavailable");
        Path classesDirectory = Path.of(StdioMcpTestServer.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        return List.of(
                javaExecutable.toString(),
                "-cp",
                classesDirectory.toString(),
                StdioMcpTestServer.class.getName(),
                stateDirectory.toString(),
                mode);
    }

    /** Destroys one indexed child generation and waits until the transport observes the restart boundary. */
    private static void restartAndWait(
            StdioMcpClient client, Path stateDirectory, int generation) throws Exception {
        long pid = readPid(stateDirectory.resolve("generation-" + generation + ".pid"));
        Optional<ProcessHandle> process = ProcessHandle.of(pid);
        if (process.isPresent()) {
            process.get().destroy();
            process.get().onExit().get(3L, TimeUnit.SECONDS);
        }
        waitUntil(
                () -> !client.isAlive()
                        && ProcessHandle.of(pid).map(handle -> !handle.isAlive()).orElse(true),
                5L);
    }

    /** Executes one adapter call with a minimal real tool context and a finite future bound. */
    private static ToolResult executeAdapter(McpToolAdapter adapter) throws Exception {
        SessionKey sessionKey = SessionKey.of("stdio-session");
        ToolCallContext context = new ToolCallContext(
                sessionKey,
                RunKey.of(sessionKey, "stdio-run"),
                "stdio-call",
                "stdio-execution",
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());
        return adapter.execute(
                        context, JsonObject.empty(), CancellationToken.none(), ToolUpdateSink.noop())
                .toCompletableFuture()
                .get(5L, TimeUnit.SECONDS);
    }

    /** Returns the cause of an adapter's exceptionally completed execution. */
    private static Throwable adapterFailure(McpToolAdapter adapter) {
        ExecutionException failure =
                assertThrows(ExecutionException.class, () -> executeAdapter(adapter));
        return failure.getCause();
    }

    /** Finds one discovered descriptor by its original remote name. */
    private static McpToolDescriptor tool(List<McpToolDescriptor> descriptors, String name) {
        return descriptors.stream()
                .filter(descriptor -> descriptor.name().equals(name))
                .findFirst()
                .orElseThrow();
    }

    /** Concatenates text content from a direct MCP call result. */
    private static String text(McpCallResult result) {
        StringBuilder text = new StringBuilder();
        result.content().stream()
                .filter(TextContent.class::isInstance)
                .map(TextContent.class::cast)
                .forEach(block -> text.append(block.text()));
        return text.toString();
    }

    /** Runs a blocking action on a virtual thread and captures either success or failure as a value. */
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

    /** Waits for a latch with a finite bound and preserves interruption. */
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

    /** Polls a condition at short intervals and fails with a finite deadline. */
    private static void waitUntil(BooleanSupplier condition, long timeoutSeconds)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        if (!condition.getAsBoolean()) {
            throw new AssertionError("Timed out waiting for condition");
        }
    }

    /** Waits until at least the requested number of method records appears in the child log. */
    private static void awaitMethod(Path stateDirectory, String method, int count)
            throws InterruptedException {
        waitUntil(() -> countMethod(stateDirectory, method) >= count, 3L);
    }

    /** Counts request log records for one exact MCP method. */
    private static int countMethod(Path stateDirectory, String method) {
        String marker = " method=" + method + " ";
        return (int) readLog(stateDirectory).stream().filter(line -> line.contains(marker)).count();
    }

    /** Counts atomically claimed child generation markers. */
    private static int launchCount(Path stateDirectory) {
        if (!Files.exists(stateDirectory)) {
            return 0;
        }
        try (Stream<Path> files = Files.list(stateDirectory)) {
            return (int) files.filter(path -> path.getFileName().toString().matches(
                            "generation-\\d+\\.pid"))
                    .count();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** Reads the latest child PID published at process startup. */
    private static long readLatestPid(Path stateDirectory) {
        return readPid(stateDirectory.resolve("latest-pid.txt"));
    }

    /** Reads a PID file after waiting briefly for child startup publication. */
    private static long readPid(Path pidFile) {
        try {
            waitUntil(() -> Files.exists(pidFile), 3L);
            return Long.parseLong(Files.readString(pidFile, StandardCharsets.UTF_8).trim());
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw JaException.cancelled("Interrupted waiting for child PID", error);
        }
    }

    /** Returns all request records, or an empty list before the child starts. */
    private static List<String> readLog(Path stateDirectory) {
        return readLines(stateDirectory.resolve("requests.log"));
    }

    /** Returns all durable side-effect records, or an empty list when no call was dispatched. */
    private static List<String> readSideEffects(Path stateDirectory) {
        return readLines(stateDirectory.resolve("side-effects.log"));
    }

    /** Reads UTF-8 lines without hiding an absent optional file or an actual I/O failure. */
    private static List<String> readLines(Path file) {
        if (!Files.exists(file)) {
            return List.of();
        }
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** Allows captured test actions to perform checked setup and coordination. */
    @FunctionalInterface
    private interface CheckedRunnable {
        /** Runs one test action. */
        void run() throws Exception;
    }
}
