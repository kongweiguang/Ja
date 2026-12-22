/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.workspace.Workspace;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link DockerWorkspaceProvider} container naming, limits, and lifecycle.
 *
 * @author kongweiguang
 */
class DockerWorkspaceProviderTest {
    @Test
    void hashesSessionKeysWithLengthPrefixesAndBlocksTenantLeakage() {
        List<List<String>> calls = new ArrayList<>();
        AtomicInteger ids = new AtomicInteger();
        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            String out = "cid-" + ids.incrementAndGet() + "\n";
            return new DockerCliRunner.DockerCliResult(
                    0, out.getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ofMillis(1L));
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .cpus("0.5")
                .memory("256m")
                .readOnlyRootfs(true)
                .containerUser("1000:1000")
                .putEnv("MODE", "sandbox")
                .build();

        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, fake)) {
            ToolCallContext hostile = context("../evil|tenant", "user;id", "sess/1");
            ToolCallContext collisionA = context("a|b", "c", "s");
            ToolCallContext collisionB = context("a", "b|c", "s");

            Workspace wHostile = provider.acquire(hostile, CancellationToken.none());
            Workspace wA = provider.acquire(collisionA, CancellationToken.none());
            Workspace wB = provider.acquire(collisionB, CancellationToken.none());

            assertFalse(wHostile.id().contains("evil"));
            assertFalse(wHostile.id().contains(".."));
            assertNotEquals(wA.id(), wB.id());
            assertNotEquals(
                    provider.environmentFingerprint(collisionA),
                    provider.environmentFingerprint(collisionB));

            List<String> createArgv = calls.getFirst();
            assertEquals("docker", createArgv.get(0));
            assertEquals("run", createArgv.get(1));
            assertEquals("-d", createArgv.get(2));
            String name = valueAfterFlag(createArgv, "--name");
            assertTrue(name.startsWith("ja-sandbox-" + provider.providerInstanceId() + "-"));
            assertEquals(8, provider.providerInstanceId().length());
            assertTrue(provider.providerInstanceId().matches("[0-9a-f]{8}"));
            assertFalse(name.contains("evil"));
            assertFalse(name.contains(".."));
            assertFalse(name.contains(";"));
            assertEquals("none", valueAfterFlag(createArgv, "--network"));
            assertEquals("0.5", valueAfterFlag(createArgv, "--cpus"));
            assertEquals("256m", valueAfterFlag(createArgv, "--memory"));
            assertEquals("/workspace", valueAfterFlag(createArgv, "--workdir"));
            assertTrue(createArgv.contains("--read-only"));
            assertEquals("/workspace:rw,nosuid,nodev", valueAfterFlag(createArgv, "--tmpfs"));
            assertEquals("1000:1000", valueAfterFlag(createArgv, "--user"));
            assertEquals("MODE=sandbox", valueAfterFlag(createArgv, "--env"));
            assertTrue(createArgv.contains("ja.managed=true"));
            assertTrue(createArgv.contains("ja.owner=" + provider.providerInstanceId()));
            assertTrue(createArgv.contains(
                    "ja.session.hash=" + DockerWorkspaceProvider.sessionHash(hostile.sessionKey())));
            assertTrue(createArgv.contains("alpine:3.20"));
            assertEquals(options.policy(), provider.policy());
        }
    }

    @Test
    void reuseModeCachesPerSessionAndDestroysOnlyOnProviderClose() {
        List<List<String>> calls = new ArrayList<>();
        AtomicInteger ids = new AtomicInteger();
        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                String out = "reuse-cid-" + ids.incrementAndGet() + "\n";
                return new DockerCliRunner.DockerCliResult(
                        0, out.getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ofMillis(1L));
            }
            if ("inspect".equals(argv.get(1))) {
                return new DockerCliRunner.DockerCliResult(
                        0, "true\n".getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ofMillis(1L));
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ofMillis(1L));
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .reuseContainer(true)
                .build();
        DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, fake);
        ToolCallContext ctx = context("t1", "u1", "s1");

        try (Workspace first = provider.acquire(ctx, CancellationToken.none())) {
            assertEquals("reuse-cid-1", ((DockerWorkspace) first).containerId());
        }
        try (Workspace second = provider.acquire(ctx, CancellationToken.none())) {
            assertEquals("reuse-cid-1", ((DockerWorkspace) second).containerId());
        }

        // One docker run plus one liveness inspect; no docker rm yet.
        assertEquals(2, calls.size());
        assertEquals("run", calls.getFirst().get(1));
        assertEquals(List.of("docker", "inspect", "-f", "{{.State.Running}}", "reuse-cid-1"), calls.get(1));

        provider.close();
        provider.close();

        assertEquals(3, calls.size());
        assertEquals(List.of("docker", "rm", "-f", "reuse-cid-1"), calls.get(2));
        assertThrows(IllegalStateException.class, () -> provider.acquire(ctx, CancellationToken.none()));
    }

    @Test
    void reusableContainerIsEvictedAndRecreatedWhenNotRunning() {
        List<List<String>> calls = new ArrayList<>();
        AtomicInteger ids = new AtomicInteger();
        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                String out = "cid-" + ids.incrementAndGet() + "\n";
                return new DockerCliRunner.DockerCliResult(
                        0, out.getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ofMillis(1L));
            }
            if ("inspect".equals(argv.get(1))) {
                return new DockerCliRunner.DockerCliResult(
                        0, "false\n".getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ofMillis(1L));
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ofMillis(1L));
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .reuseContainer(true)
                .build();
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, fake)) {
            ToolCallContext ctx = context("t1", "u1", "s1");
            Workspace w1 = provider.acquire(ctx, CancellationToken.none());
            Workspace w2 = provider.acquire(ctx, CancellationToken.none());
            assertEquals("cid-1", ((DockerWorkspace) w1).containerId());
            assertEquals("cid-2", ((DockerWorkspace) w2).containerId());
            assertTrue(calls.contains(List.of("docker", "rm", "-f", "cid-1")));
        }
    }

    @Test
    void createUsesDedicatedOutputCapAndCleansUpOnTruncatedCancelledOrTimedOutRun() {
        AtomicInteger capturedMaxBytes = new AtomicInteger();
        AtomicReference<String> createdName = new AtomicReference<>();
        List<List<String>> calls = new ArrayList<>();
        DockerCliRunner truncatedRunner = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                capturedMaxBytes.set(maxBytes);
                createdName.set(valueAfterFlag(argv, "--name"));
                return new DockerCliRunner.DockerCliResult(
                        0, "cid-trunc\n".getBytes(StandardCharsets.UTF_8), new byte[0], false, true, Duration.ZERO);
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(
                DockerSandboxOptions.builder("alpine:3.20").build(), truncatedRunner)) {
            assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s1"), CancellationToken.none()));
            assertEquals(4096, capturedMaxBytes.get());
            assertTrue(calls.contains(List.of("docker", "rm", "-f", createdName.get())));
            assertTrue(createdName.get().contains(provider.providerInstanceId()));
        }

        calls.clear();
        DockerCliRunner cancelledRunner = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                createdName.set(valueAfterFlag(argv, "--name"));
                throw JaException.cancelled("aborted during docker run");
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(
                DockerSandboxOptions.builder("alpine:3.20").build(), cancelledRunner)) {
            JaException err = assertThrows(
                    JaException.class,
                    () -> provider.acquire(context("t1", "u1", "s1"), CancellationToken.none()));
            assertEquals(JaErrorCode.CANCELLED, err.errorCode());
            assertTrue(calls.contains(List.of("docker", "rm", "-f", createdName.get())));
        }

        calls.clear();
        DockerCliRunner timeoutRunner = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                createdName.set(valueAfterFlag(argv, "--name"));
                return new DockerCliRunner.DockerCliResult(
                        -1, new byte[0], new byte[0], true, false, Duration.ofSeconds(1L));
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(
                DockerSandboxOptions.builder("alpine:3.20").build(), timeoutRunner)) {
            WorkspaceException err = assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s1"), CancellationToken.none()));
            assertEquals(JaErrorCode.TOOL_TIMEOUT, err.errorCode());
            assertTrue(calls.contains(List.of("docker", "rm", "-f", createdName.get())));
        }
    }

    @Test
    void distinctProvidersHaveUniqueInstanceIdsAndStrictUtf8SessionHashing() {
        DockerCliRunner noop = (argv, stdin, timeout, maxBytes, cancel) ->
                new DockerCliRunner.DockerCliResult(
                        0, new byte[0], new byte[0], false, false, Duration.ZERO);
        try (DockerWorkspaceProvider p1 = new DockerWorkspaceProvider(
                        DockerSandboxOptions.builder("alpine:3.20").build(), noop);
                DockerWorkspaceProvider p2 = new DockerWorkspaceProvider(
                        DockerSandboxOptions.builder("alpine:3.20").build(), noop)) {
            assertNotEquals(p1.providerInstanceId(), p2.providerInstanceId());
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> DockerWorkspaceProvider.sessionHash(new SessionKey("bad\uD800", "u", "s")));
    }

    @Test
    void ephemeralModeCreatesDistinctContainersAndRemovesOnWorkspaceClose() {
        List<List<String>> calls = new ArrayList<>();
        AtomicInteger ids = new AtomicInteger();
        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                String out = "eph-cid-" + ids.incrementAndGet() + "\n";
                return new DockerCliRunner.DockerCliResult(
                        0, out.getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ofMillis(1L));
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ofMillis(1L));
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .reuseContainer(false)
                .policy(WorkspacePolicy.builder().allowCommands(false).build())
                .build();

        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, fake)) {
            ToolCallContext ctx = context("t1", "u1", "s1");
            Workspace w1 = provider.acquire(ctx, CancellationToken.none());
            Workspace w2 = provider.acquire(ctx, CancellationToken.none());

            assertTrue(w1.commands().isEmpty());
            assertNotEquals(((DockerWorkspace) w1).containerId(), ((DockerWorkspace) w2).containerId());

            w1.close();
            w1.close();
            assertTrue(calls.contains(List.of("docker", "rm", "-f", "eph-cid-1")));
            assertEquals(1, calls.stream().filter(c -> c.equals(List.of("docker", "rm", "-f", "eph-cid-1"))).count());

            w2.close();
            assertTrue(calls.contains(List.of("docker", "rm", "-f", "eph-cid-2")));
        }
    }

    @Test
    void policyFingerprintTracksOptionsAndPolicyChanges() {
        DockerCliRunner noop = (argv, stdin, timeout, maxBytes, cancel) ->
                new DockerCliRunner.DockerCliResult(
                        0, new byte[0], new byte[0], false, false, Duration.ZERO);
        DockerWorkspaceProvider p1 = new DockerWorkspaceProvider(
                DockerSandboxOptions.builder("alpine:3.20").build(), noop);
        DockerWorkspaceProvider p2 = new DockerWorkspaceProvider(
                DockerSandboxOptions.builder("alpine:3.20").networkMode("bridge").build(), noop);

        assertFalse(p1.policyFingerprint().isBlank());
        assertNotEquals(p1.policyFingerprint(), p2.policyFingerprint());
        p1.close();
        p2.close();
    }

    private static String valueAfterFlag(List<String> argv, String flag) {
        int index = argv.indexOf(flag);
        assertTrue(index >= 0 && index + 1 < argv.size(), "Missing flag: " + flag);
        return argv.get(index + 1);
    }

    private static ToolCallContext context(String tenant, String user, String session) {
        SessionKey key = new SessionKey(tenant, user, session);
        return new ToolCallContext(
                key,
                RunKey.of(key, "run-1"),
                "call-1",
                "exec-1",
                0,
                CancellationToken.none(),
                ToolUpdateSink.noop());
    }
}
