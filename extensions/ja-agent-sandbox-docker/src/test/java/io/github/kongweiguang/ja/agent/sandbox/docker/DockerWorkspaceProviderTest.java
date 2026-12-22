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
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.workspace.Workspace;
import io.github.kongweiguang.ja.agent.workspace.WorkspaceException;
import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import io.github.kongweiguang.ja.agent.workspace.command.CommandRequest;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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
            assertTrue(createArgv.contains("--cap-drop=ALL"));
            assertTrue(createArgv.contains("--security-opt=no-new-privileges:true"));
            assertTrue(createArgv.contains("--pids-limit=256"));
            assertEquals("/workspace", valueAfterFlag(createArgv, "--workdir"));
            assertTrue(createArgv.contains("--read-only"));
            List<String> tmpfsMounts = valuesAfterFlag(createArgv, "--tmpfs");
            assertEquals(
                    List.of(
                            "/workspace:rw,nosuid,nodev,size=" + DockerSecurityPolicy.DEFAULT_WORKSPACE_TMPFS_BYTES,
                            "/tmp:rw,nosuid,nodev,size=" + DockerSecurityPolicy.DEFAULT_TEMPORARY_DIRECTORY_BYTES),
                    tmpfsMounts);
            assertEquals("1000:1000", valueAfterFlag(createArgv, "--user"));
            assertEquals("MODE=sandbox", valueAfterFlag(createArgv, "--env"));
            assertTrue(createArgv.contains("ja.managed=true"));
            assertTrue(createArgv.contains("ja.namespace=default"));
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
            // Active handle w1 still holds a reference, so cid-1 removal is deferred until close.
            assertFalse(calls.contains(List.of("docker", "rm", "-f", "cid-1")));
            w1.close();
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

    @Test
    void perSessionLockingAllowsConcurrentCreationAcrossDifferentSessions() throws Exception {
        CountDownLatch sessionAEnteredRun = new CountDownLatch(1);
        CountDownLatch releaseSessionA = new CountDownLatch(1);
        String hashA = DockerWorkspaceProvider.sessionHash(context("t1", "u1", "sess-a").sessionKey());
        AtomicInteger ids = new AtomicInteger();

        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            if ("run".equals(argv.get(1))) {
                if (argv.contains("ja.session.hash=" + hashA)) {
                    sessionAEnteredRun.countDown();
                    try {
                        assertTrue(releaseSessionA.await(5L, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                String out = "cid-" + ids.incrementAndGet() + "\n";
                return new DockerCliRunner.DockerCliResult(
                        0, out.getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20").build();
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, fake)) {
            CompletableFuture<Workspace> futureA = CompletableFuture.supplyAsync(
                    () -> provider.acquire(context("t1", "u1", "sess-a"), CancellationToken.none()));
            assertTrue(sessionAEnteredRun.await(5L, TimeUnit.SECONDS));

            // Session B must complete even while session A is blocked inside docker run.
            Workspace wsB = CompletableFuture.supplyAsync(
                    () -> provider.acquire(context("t1", "u1", "sess-b"), CancellationToken.none()))
                    .get(3L, TimeUnit.SECONDS);
            wsB.close();

            releaseSessionA.countDown();
            Workspace wsA = futureA.get(3L, TimeUnit.SECONDS);
            wsA.close();
            assertNotEquals(((DockerWorkspace) wsA).containerId(), ((DockerWorkspace) wsB).containerId());
        }
    }

    @Test
    void activeHandleRefCountPreventsEvictionAndEvictsOnceReleased() {
        List<List<String>> calls = new CopyOnWriteArrayList<>();
        AtomicInteger ids = new AtomicInteger();
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                String out = "ref-cid-" + ids.incrementAndGet() + "\n";
                return new DockerCliRunner.DockerCliResult(
                        0, out.getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            if ("inspect".equals(argv.get(1))) {
                return new DockerCliRunner.DockerCliResult(
                        0, "true\n".getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .maxReusableContainers(1)
                .containerIdleTtl(Duration.ofSeconds(10L))
                .build();
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, fake, clock::get)) {
            Workspace wsA = provider.acquire(context("t1", "u1", "sA"), CancellationToken.none());
            assertEquals(1, provider.activeContainerCount());
            clock.addAndGet(Duration.ofSeconds(20L).toNanos());

            // wsA is actively held, so neither TTL nor maxReusableContainers=1 may evict it,
            // and acquiring another session must be rejected cleanly without exceeding the cap.
            WorkspaceException capErr = assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "sB"), CancellationToken.none()));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, capErr.errorCode());
            assertEquals(1, ids.get());
            assertEquals(1, provider.activeContainerCount());
            assertFalse(calls.contains(List.of("docker", "rm", "-f", "ref-cid-1")));
            wsA.close();
            // Once wsA is released, it is expired and evicted immediately.
            assertTrue(calls.contains(List.of("docker", "rm", "-f", "ref-cid-1")));
            assertEquals(0, provider.activeContainerCount());
        }

        calls.clear();
        ids.set(0);
        DockerSandboxOptions twoCap = DockerSandboxOptions.builder("alpine:3.20")
                .maxReusableContainers(2)
                .containerIdleTtl(Duration.ofSeconds(10L))
                .build();
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(twoCap, fake, clock::get)) {
            Workspace wsA = provider.acquire(context("t1", "u1", "sA"), CancellationToken.none());
            clock.addAndGet(Duration.ofSeconds(20L).toNanos());
            Workspace wsB = provider.acquire(context("t1", "u1", "sB"), CancellationToken.none());
            assertEquals(2, provider.activeContainerCount());
            // wsA is actively held, so TTL expiration must not evict it while open.
            assertFalse(calls.contains(List.of("docker", "rm", "-f", "ref-cid-1")));
            wsA.close();
            assertTrue(calls.contains(List.of("docker", "rm", "-f", "ref-cid-1")));
            assertEquals(1, provider.activeContainerCount());
            wsB.close();
        }
    }

    @Test
    void capacityLimitEnforcedWhenAllContainersActiveAndRecoversOnceDaemonRecovers() {
        List<List<String>> calls = new CopyOnWriteArrayList<>();
        AtomicInteger runCount = new AtomicInteger();
        AtomicBoolean failNextRun = new AtomicBoolean(false);
        AtomicBoolean daemonDown = new AtomicBoolean(false);
        AtomicReference<String> failedRunName = new AtomicReference<>();
        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                if (failNextRun.getAndSet(false)) {
                    failedRunName.set(valueAfterFlag(argv, "--name"));
                    return new DockerCliRunner.DockerCliResult(
                            1,
                            new byte[0],
                            "image pull failed".getBytes(StandardCharsets.UTF_8),
                            false,
                            false,
                            Duration.ZERO);
                }
                String out = "cap-cid-" + runCount.incrementAndGet() + "\n";
                return new DockerCliRunner.DockerCliResult(
                        0, out.getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            if (("rm".equals(argv.get(1)) || "inspect".equals(argv.get(1)))
                    && failedRunName.get() != null
                    && argv.contains(failedRunName.get())) {
                return new DockerCliRunner.DockerCliResult(
                        1,
                        new byte[0],
                        ("Error: No such container: " + failedRunName.get()).getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ZERO);
            }
            if (("rm".equals(argv.get(1)) || "inspect".equals(argv.get(1))) && daemonDown.get()) {
                return new DockerCliRunner.DockerCliResult(
                        1,
                        new byte[0],
                        "cannot connect to the docker daemon".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ZERO);
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .maxReusableContainers(2)
                .build();
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, fake)) {
            assertEquals(0, provider.activeContainerCount());

            // Nonzero docker run releases capacity once cleanup confirms "No such container".
            failNextRun.set(true);
            assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s-fail"), CancellationToken.none()));
            assertTrue(calls.contains(List.of("docker", "rm", "-f", failedRunName.get())));
            assertEquals(0, provider.activeContainerCount());

            Workspace ws1 = provider.acquire(context("t1", "u1", "s1"), CancellationToken.none());
            Workspace ws2 = provider.acquire(context("t1", "u1", "s2"), CancellationToken.none());
            assertEquals(2, provider.activeContainerCount());
            assertEquals(2, runCount.get());

            // Both containers active -> third session rejected without invoking docker run.
            WorkspaceException exhausted = assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s3"), CancellationToken.none()));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, exhausted.errorCode());
            assertEquals(2, runCount.get());
            assertEquals(2, provider.activeContainerCount());

            // Closing ws1 makes it idle; while daemon stays down, unconfirmed removal holds capacity.
            ws1.close();
            daemonDown.set(true);
            assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s3"), CancellationToken.none()));
            assertEquals(2, runCount.get());
            assertEquals(2, provider.activeContainerCount());

            // A subsequent acquire while the daemon is still failing must keep the slot reserved.
            assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s3"), CancellationToken.none()));
            assertEquals(2, runCount.get());
            assertEquals(2, provider.activeContainerCount());

            // Once the daemon recovers, acquire() retries pendingRemovals and reclaims capacity automatically.
            daemonDown.set(false);
            Workspace ws3 = provider.acquire(context("t1", "u1", "s3"), CancellationToken.none());
            assertEquals("cap-cid-3", ((DockerWorkspace) ws3).containerId());
            assertEquals(3, runCount.get());
            assertEquals(2, provider.activeContainerCount());

            ws2.close();
            ws3.close();
            provider.close();
            assertEquals(0, provider.activeContainerCount());
        }
    }

    @Test
    void ambiguousCreateReservesCapacityForDeterministicNameUntilCleanupOrAbsenceConfirmed() {
        List<List<String>> calls = new CopyOnWriteArrayList<>();
        AtomicInteger runCount = new AtomicInteger();
        AtomicBoolean timeoutNextRun = new AtomicBoolean(true);
        AtomicBoolean daemonDown = new AtomicBoolean(true);
        AtomicReference<String> ambiguousName = new AtomicReference<>();
        DockerCliRunner timeoutFake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                runCount.incrementAndGet();
                if (timeoutNextRun.getAndSet(false)) {
                    ambiguousName.set(valueAfterFlag(argv, "--name"));
                    return new DockerCliRunner.DockerCliResult(
                            -1, new byte[0], new byte[0], true, false, Duration.ofSeconds(1L));
                }
                return new DockerCliRunner.DockerCliResult(
                        0, "recovered-cid\n".getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            if (("rm".equals(argv.get(1)) || "inspect".equals(argv.get(1))) && daemonDown.get()) {
                return new DockerCliRunner.DockerCliResult(
                        1,
                        new byte[0],
                        "cannot connect to the docker daemon".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ZERO);
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .maxReusableContainers(1)
                .build();
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, timeoutFake)) {
            WorkspaceException timeoutErr = assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s1"), CancellationToken.none()));
            assertEquals(JaErrorCode.TOOL_TIMEOUT, timeoutErr.errorCode());
            assertTrue(ambiguousName.get().startsWith("ja-sandbox-" + provider.providerInstanceId() + "-"));
            assertEquals(1, provider.activeContainerCount());
            assertTrue(calls.contains(List.of("docker", "rm", "-f", ambiguousName.get())));

            // While cleanup keeps failing, the ambiguous container name keeps capacity reserved.
            assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s2"), CancellationToken.none()));
            assertEquals(1, runCount.get());
            assertEquals(1, provider.activeContainerCount());

            // Once daemon recovers, acquire() removes the named container and reclaims capacity.
            daemonDown.set(false);
            try (Workspace ws = provider.acquire(context("t1", "u1", "s2"), CancellationToken.none())) {
                assertEquals("recovered-cid", ((DockerWorkspace) ws).containerId());
            }
            assertEquals(2, runCount.get());
            assertEquals(1, provider.activeContainerCount());
            provider.close();
            assertEquals(0, provider.activeContainerCount());
        }

        // Transport exception during docker run recovers when docker inspect confirms "No such object".
        calls.clear();
        runCount.set(0);
        ambiguousName.set(null);
        AtomicBoolean throwOnRun = new AtomicBoolean(true);
        AtomicBoolean failRm = new AtomicBoolean(true);
        AtomicBoolean inspectReportsAbsent = new AtomicBoolean(false);
        DockerCliRunner inspectFake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                runCount.incrementAndGet();
                if (throwOnRun.getAndSet(false)) {
                    ambiguousName.set(valueAfterFlag(argv, "--name"));
                    throw new UncheckedIOException(new IOException("socket reset"));
                }
                return new DockerCliRunner.DockerCliResult(
                        0, "absent-recovered-cid\n".getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            if ("rm".equals(argv.get(1)) && failRm.get()) {
                return new DockerCliRunner.DockerCliResult(
                        1,
                        new byte[0],
                        "Error response from daemon: conflict".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ZERO);
            }
            if ("inspect".equals(argv.get(1)) && inspectReportsAbsent.get()) {
                return new DockerCliRunner.DockerCliResult(
                        1,
                        new byte[0],
                        ("Error: No such object: " + argv.get(2)).getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ZERO);
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, inspectFake)) {
            assertThrows(
                    UncheckedIOException.class,
                    () -> provider.acquire(context("t1", "u1", "s1"), CancellationToken.none()));
            assertEquals(1, provider.activeContainerCount());

            // Non-absent inspect exit 0 does NOT release the reserved capacity slot.
            assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s2"), CancellationToken.none()));
            assertEquals(1, runCount.get());
            assertEquals(1, provider.activeContainerCount());

            // Positive absence confirmation from docker inspect releases capacity for s2.
            inspectReportsAbsent.set(true);
            try (Workspace ws = provider.acquire(context("t1", "u1", "s2"), CancellationToken.none())) {
                assertEquals("absent-recovered-cid", ((DockerWorkspace) ws).containerId());
            }
            assertTrue(calls.contains(List.of("docker", "inspect", ambiguousName.get())));
            assertEquals(2, runCount.get());
            failRm.set(false);
            provider.close();
            assertEquals(0, provider.activeContainerCount());
        }
    }

    @Test
    void nonzeroExitAfterCreateRetainsCapacityUntilRmSucceedsOrInspectConfirmsAbsent() {
        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .maxReusableContainers(1)
                .build();

        // Recovery path 1: docker rm -f succeeds after initial cleanup and inspect failures.
        List<List<String>> calls = new CopyOnWriteArrayList<>();
        AtomicInteger runCount = new AtomicInteger();
        AtomicBoolean failRun = new AtomicBoolean(true);
        AtomicBoolean failRm = new AtomicBoolean(true);
        AtomicBoolean failInspect = new AtomicBoolean(true);
        AtomicReference<String> failedName = new AtomicReference<>();
        DockerCliRunner rmRecoveryFake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                runCount.incrementAndGet();
                if (failRun.getAndSet(false)) {
                    failedName.set(valueAfterFlag(argv, "--name"));
                    return new DockerCliRunner.DockerCliResult(
                            127,
                            new byte[0],
                            "executable file not found".getBytes(StandardCharsets.UTF_8),
                            false,
                            false,
                            Duration.ZERO);
                }
                return new DockerCliRunner.DockerCliResult(
                        0, "rm-recovered-cid\n".getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            if ("rm".equals(argv.get(1)) && failRm.get()) {
                return new DockerCliRunner.DockerCliResult(
                        1,
                        new byte[0],
                        "Error response from daemon: cannot remove container".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ZERO);
            }
            if ("inspect".equals(argv.get(1)) && failInspect.get()) {
                return new DockerCliRunner.DockerCliResult(
                        1,
                        new byte[0],
                        "cannot connect to the docker daemon".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ZERO);
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, rmRecoveryFake)) {
            WorkspaceException runErr = assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s1"), CancellationToken.none()));
            assertTrue(runErr.getMessage().contains("exitCode=127"));
            assertTrue(calls.contains(List.of("docker", "rm", "-f", failedName.get())));
            assertTrue(calls.contains(List.of("docker", "inspect", failedName.get())));
            assertEquals(1, provider.activeContainerCount());

            // While rm and inspect both fail, pendingRemovals keeps the slot reserved across acquires.
            WorkspaceException exhausted = assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s2"), CancellationToken.none()));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, exhausted.errorCode());
            assertEquals(1, runCount.get());
            assertEquals(1, provider.activeContainerCount());

            // Once docker rm -f succeeds, capacity is reclaimed automatically.
            failRm.set(false);
            try (Workspace ws = provider.acquire(context("t1", "u1", "s2"), CancellationToken.none())) {
                assertEquals("rm-recovered-cid", ((DockerWorkspace) ws).containerId());
            }
            assertEquals(2, runCount.get());
            assertEquals(1, provider.activeContainerCount());
            provider.close();
            assertEquals(0, provider.activeContainerCount());
        }

        // Recovery path 2: docker rm -f keeps failing, then docker inspect confirms "No such object".
        calls.clear();
        runCount.set(0);
        failRun.set(true);
        failRm.set(true);
        failedName.set(null);
        AtomicBoolean inspectReportsAbsent = new AtomicBoolean(false);
        DockerCliRunner inspectRecoveryFake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                runCount.incrementAndGet();
                if (failRun.getAndSet(false)) {
                    failedName.set(valueAfterFlag(argv, "--name"));
                    return new DockerCliRunner.DockerCliResult(
                            127,
                            new byte[0],
                            "executable file not found".getBytes(StandardCharsets.UTF_8),
                            false,
                            false,
                            Duration.ZERO);
                }
                return new DockerCliRunner.DockerCliResult(
                        0,
                        "inspect-recovered-cid\n".getBytes(StandardCharsets.UTF_8),
                        new byte[0],
                        false,
                        false,
                        Duration.ZERO);
            }
            if ("rm".equals(argv.get(1)) && failRm.get()) {
                return new DockerCliRunner.DockerCliResult(
                        1,
                        new byte[0],
                        "Error response from daemon: conflict".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ZERO);
            }
            if ("inspect".equals(argv.get(1)) && inspectReportsAbsent.get()) {
                return new DockerCliRunner.DockerCliResult(
                        1,
                        new byte[0],
                        ("Error: No such object: " + argv.get(2)).getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ZERO);
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, inspectRecoveryFake)) {
            WorkspaceException runErr = assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s1"), CancellationToken.none()));
            assertTrue(runErr.getMessage().contains("exitCode=127"));
            assertEquals(1, provider.activeContainerCount());

            // Exit 0 from docker inspect does not confirm absence, so capacity stays reserved.
            WorkspaceException exhausted = assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s2"), CancellationToken.none()));
            assertEquals(JaErrorCode.INVALID_ARGUMENT, exhausted.errorCode());
            assertEquals(1, runCount.get());
            assertEquals(1, provider.activeContainerCount());

            // Positive absence confirmation from docker inspect releases capacity for s2.
            inspectReportsAbsent.set(true);
            try (Workspace ws = provider.acquire(context("t1", "u1", "s2"), CancellationToken.none())) {
                assertEquals("inspect-recovered-cid", ((DockerWorkspace) ws).containerId());
            }
            assertTrue(calls.contains(List.of("docker", "rm", "-f", failedName.get())));
            assertTrue(calls.contains(List.of("docker", "inspect", failedName.get())));
            assertEquals(2, runCount.get());
            assertEquals(1, provider.activeContainerCount());
            failRm.set(false);
            provider.close();
            assertEquals(0, provider.activeContainerCount());
        }
    }

    @Test
    void concurrentDistinctSessionCreationsCannotExceedMaxReusableContainers() throws Exception {
        int maxContainers = 2;
        int totalThreads = 6;
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch twoEnteredRun = new CountDownLatch(maxContainers);
        CountDownLatch releaseRun = new CountDownLatch(1);
        AtomicInteger inFlightRuns = new AtomicInteger();
        AtomicInteger peakInFlightRuns = new AtomicInteger();
        AtomicInteger totalRuns = new AtomicInteger();

        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            if ("run".equals(argv.get(1))) {
                int current = inFlightRuns.incrementAndGet();
                peakInFlightRuns.accumulateAndGet(current, Math::max);
                int id = totalRuns.incrementAndGet();
                twoEnteredRun.countDown();
                try {
                    releaseRun.await(5L, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    inFlightRuns.decrementAndGet();
                }
                String out = "conc-cid-" + id + "\n";
                return new DockerCliRunner.DockerCliResult(
                        0, out.getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .maxReusableContainers(maxContainers)
                .build();
        List<Workspace> acquired = new CopyOnWriteArrayList<>();
        AtomicInteger rejected = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(totalThreads);
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, fake)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < totalThreads; i++) {
                String sessionId = "sess-" + i;
                futures.add(pool.submit(() -> {
                    try {
                        startGate.await(5L, TimeUnit.SECONDS);
                        acquired.add(provider.acquire(context("t1", "u1", sessionId), CancellationToken.none()));
                    } catch (WorkspaceException error) {
                        assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
                        rejected.incrementAndGet();
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(error);
                    }
                }));
            }
            startGate.countDown();
            assertTrue(twoEnteredRun.await(5L, TimeUnit.SECONDS));
            releaseRun.countDown();
            for (Future<?> future : futures) {
                future.get(5L, TimeUnit.SECONDS);
            }

            assertEquals(maxContainers, peakInFlightRuns.get());
            assertEquals(maxContainers, totalRuns.get());
            assertEquals(maxContainers, acquired.size());
            assertEquals(totalThreads - maxContainers, rejected.get());
            assertEquals(maxContainers, provider.activeContainerCount());

            for (Workspace ws : acquired) {
                ws.close();
            }
            provider.close();
            assertEquals(0, provider.activeContainerCount());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void daemonDisconnectTaintsReusableContainerAndTracksDetachedActiveCount() {
        List<List<String>> calls = new CopyOnWriteArrayList<>();
        AtomicInteger ids = new AtomicInteger();
        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                String out = "disc-cid-" + ids.incrementAndGet() + "\n";
                return new DockerCliRunner.DockerCliResult(
                        0, out.getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            if ("exec".equals(argv.get(1))) {
                return new DockerCliRunner.DockerCliResult(
                        125,
                        new byte[0],
                        "Cannot connect to the Docker daemon".getBytes(StandardCharsets.UTF_8),
                        false,
                        false,
                        Duration.ofMillis(10L));
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .maxReusableContainers(1)
                .build();
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, fake)) {
            Workspace ws1 = provider.acquire(context("t1", "u1", "s-disc"), CancellationToken.none());
            CompletionException err = assertThrows(
                    CompletionException.class,
                    () -> ws1.commands().orElseThrow()
                            .execute(new CommandRequest(List.of("echo", "hi"), "", null, "ek-disc"),
                                    CancellationToken.none())
                            .toCompletableFuture()
                            .join());
            assertTrue(err.getCause() instanceof ToolOutcomeUnknownException);
            // Still accounted for while open even though detached from cache.
            assertEquals(1, provider.activeContainerCount());
            assertFalse(calls.contains(List.of("docker", "rm", "-f", "disc-cid-1")));
            assertThrows(
                    WorkspaceException.class,
                    () -> provider.acquire(context("t1", "u1", "s-other"), CancellationToken.none()));

            ws1.close();
            assertTrue(calls.contains(List.of("docker", "rm", "-f", "disc-cid-1")));
            assertEquals(0, provider.activeContainerCount());

            try (Workspace ws2 = provider.acquire(context("t1", "u1", "s-disc"), CancellationToken.none())) {
                assertEquals("disc-cid-2", ((DockerWorkspace) ws2).containerId());
            }
        }
    }

    @Test
    void evictsExpiredIdleContainersByTtlAndEnforcesMaxReusableContainersLru() {
        List<List<String>> calls = new CopyOnWriteArrayList<>();
        AtomicInteger ids = new AtomicInteger();
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                String out = "lru-cid-" + ids.incrementAndGet() + "\n";
                return new DockerCliRunner.DockerCliResult(
                        0, out.getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            if ("inspect".equals(argv.get(1))) {
                return new DockerCliRunner.DockerCliResult(
                        0, "true\n".getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .maxReusableContainers(2)
                .containerIdleTtl(Duration.ofSeconds(60L))
                .build();
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, fake, clock::get)) {
            provider.acquire(context("t1", "u1", "s1"), CancellationToken.none()).close();
            clock.addAndGet(Duration.ofSeconds(1L).toNanos());
            provider.acquire(context("t1", "u1", "s2"), CancellationToken.none()).close();
            clock.addAndGet(Duration.ofSeconds(1L).toNanos());
            // Touch s1 so s2 becomes the least-recently-used container.
            provider.acquire(context("t1", "u1", "s1"), CancellationToken.none()).close();
            clock.addAndGet(Duration.ofSeconds(1L).toNanos());
            provider.acquire(context("t1", "u1", "s3"), CancellationToken.none()).close();

            assertTrue(calls.contains(List.of("docker", "rm", "-f", "lru-cid-2")));
            assertFalse(calls.contains(List.of("docker", "rm", "-f", "lru-cid-1")));

            // Advance past idle TTL; acquiring s1 must evict expired s1/s3 and recreate s1.
            clock.addAndGet(Duration.ofSeconds(120L).toNanos());
            try (Workspace renewed = provider.acquire(context("t1", "u1", "s1"), CancellationToken.none())) {
                assertEquals("lru-cid-4", ((DockerWorkspace) renewed).containerId());
            }
            assertTrue(calls.contains(List.of("docker", "rm", "-f", "lru-cid-1")));
            assertTrue(calls.contains(List.of("docker", "rm", "-f", "lru-cid-3")));
        }
    }

    @Test
    void taintedContainerIsEvictedOnHandleReleaseAndNeverReused() {
        List<List<String>> calls = new CopyOnWriteArrayList<>();
        AtomicInteger ids = new AtomicInteger();
        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("run".equals(argv.get(1))) {
                String out = "taint-cid-" + ids.incrementAndGet() + "\n";
                return new DockerCliRunner.DockerCliResult(
                        0, out.getBytes(StandardCharsets.UTF_8), new byte[0], false, false, Duration.ZERO);
            }
            if ("exec".equals(argv.get(1)) && argv.contains(DockerCommandExecutor.KILL_EXECUTION_SCRIPT)) {
                // Kill confirmation fails.
                return new DockerCliRunner.DockerCliResult(
                        1, new byte[0], "kill failed".getBytes(StandardCharsets.UTF_8), false, false, Duration.ZERO);
            }
            if ("exec".equals(argv.get(1))) {
                return new DockerCliRunner.DockerCliResult(
                        -1, new byte[0], new byte[0], true, false, Duration.ofSeconds(2L));
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20").build();
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, fake)) {
            Workspace ws1 = provider.acquire(context("t1", "u1", "s-taint"), CancellationToken.none());
            assertThrows(
                    RuntimeException.class,
                    () -> {
                        try {
                            ws1.commands().orElseThrow()
                                    .execute(
                                            new io.github.kongweiguang.ja.agent.workspace.command.CommandRequest(
                                                    List.of("sleep", "60"), "", null, "ek-taint"),
                                            CancellationToken.none())
                                    .toCompletableFuture()
                                    .join();
                        } catch (java.util.concurrent.CompletionException ce) {
                            assertTrue(ce.getCause() instanceof ToolOutcomeUnknownException);
                            throw (RuntimeException) ce.getCause();
                        }
                    });
            // Not evicted while ws1 handle is still open.
            assertFalse(calls.contains(List.of("docker", "rm", "-f", "taint-cid-1")));
            ws1.close();
            // Evicted immediately on handle release.
            assertTrue(calls.contains(List.of("docker", "rm", "-f", "taint-cid-1")));

            try (Workspace ws2 = provider.acquire(context("t1", "u1", "s-taint"), CancellationToken.none())) {
                assertEquals("taint-cid-2", ((DockerWorkspace) ws2).containerId());
            }
        }
    }

    @Test
    void listManagedContainersAndRemoveOwnedContainersAreStrictlyScopedWithoutStartupDeletion() {
        List<List<String>> calls = new CopyOnWriteArrayList<>();
        DockerCliRunner fake = (argv, stdin, timeout, maxBytes, cancel) -> {
            calls.add(List.copyOf(argv));
            if ("ps".equals(argv.get(1)) && argv.contains("-q")) {
                return new DockerCliRunner.DockerCliResult(
                        0,
                        "orphan-1\norphan-2\n".getBytes(StandardCharsets.UTF_8),
                        new byte[0],
                        false,
                        false,
                        Duration.ZERO);
            }
            if ("ps".equals(argv.get(1))) {
                String line = "cid-9\tja-sandbox-abc\tns-a\towner-x\thash-1\trunning\n";
                return new DockerCliRunner.DockerCliResult(
                        0,
                        line.getBytes(StandardCharsets.UTF_8),
                        new byte[0],
                        false,
                        false,
                        Duration.ZERO);
            }
            return new DockerCliRunner.DockerCliResult(
                    0, new byte[0], new byte[0], false, false, Duration.ZERO);
        };

        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .namespace("ns-a")
                .build();
        try (DockerWorkspaceProvider provider = new DockerWorkspaceProvider(options, fake)) {
            // No blind startup docker ps/rm calls on construction.
            assertTrue(calls.isEmpty());

            List<ManagedContainerInfo> listed = provider.listManagedContainers("ns-a");
            assertEquals(1, listed.size());
            assertEquals(
                    new ManagedContainerInfo("cid-9", "ja-sandbox-abc", "ns-a", "owner-x", "hash-1", true),
                    listed.getFirst());
            List<String> listArgv = calls.getFirst();
            assertTrue(listArgv.contains("label=ja.managed=true"));
            assertTrue(listArgv.contains("label=ja.namespace=ns-a"));

            int removed = provider.removeOwnedContainers("owner-x");
            assertEquals(2, removed);
            List<String> queryArgv = calls.get(1);
            assertTrue(queryArgv.contains("label=ja.managed=true"));
            assertTrue(queryArgv.contains("label=ja.namespace=ns-a"));
            assertTrue(queryArgv.contains("label=ja.owner=owner-x"));
            assertTrue(calls.contains(List.of("docker", "rm", "-f", "orphan-1")));
            assertTrue(calls.contains(List.of("docker", "rm", "-f", "orphan-2")));
        }
    }

    private static List<String> valuesAfterFlag(List<String> argv, String flag) {
        List<String> values = new ArrayList<>();
        for (int i = 0; i < argv.size() - 1; i++) {
            if (flag.equals(argv.get(i))) {
                values.add(argv.get(i + 1));
            }
        }
        return values;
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
