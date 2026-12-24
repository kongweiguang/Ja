/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for atomic profile registration, historical recovery, and tenant tombstones.
 *
 * @author kongweiguang
 */
class InMemoryRunProfileRegistryTest {
    private static final SessionKey TENANT_SESSION = new SessionKey("tenant-a", "user", "session");
    private static final SessionKey OTHER_SESSION = new SessionKey("tenant-b", "user", "session");

    /** Verifies upgrades retain history and removal revokes only active lookup. */
    @Test
    void globalUpgradeAndRemoveRetainRecoveryHistory() {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        RunProfile v1 = profile("p", "v1", "one");
        RunProfile v2 = profile("p", "v2", "two");
        registry.register(v1);
        assertSame(v1, registry.findActive(TENANT_SESSION, "p").orElseThrow());
        registry.register(v2);
        assertSame(v2, registry.resolve(TENANT_SESSION, "p").orElseThrow());

        assertSame(v1, registry.resolveForRecovery(
                TENANT_SESSION, "p", "v1", RunFingerprints.profile(v1)).orElseThrow());
        assertSame(v1, registry.resolveForRecovery(
                TENANT_SESSION, "p", "v1", RunFingerprints.profileV2(v1)).orElseThrow());
        registry.remove("p");
        assertTrue(registry.resolve(TENANT_SESSION, "p").isEmpty());
        assertSame(v2, registry.resolveForRecovery(
                TENANT_SESSION, "p", "v2", RunFingerprints.profile(v2)).orElseThrow());
    }

    /** Verifies version fingerprint immutability and idempotent re-registration. */
    @Test
    void sameVersionRequiresSameFingerprint() {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        RunProfile original = profile("p", "v1", "one");
        registry.register(original);
        registry.register(profile("p", "v1", "one"));
        assertSame(original, registry.resolve(TENANT_SESSION, "p").orElseThrow());
        assertThrows(JaException.class, () -> registry.register(profile("p", "v1", "changed")));
        assertSame(original, registry.resolve(TENANT_SESSION, "p").orElseThrow());
    }

    /** Verifies tenant overrides and explicit tombstones never fall back to global active state. */
    @Test
    void tenantTombstoneBlocksGlobalFallbackButHistoryRemainsAuditable() {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        RunProfile global = profile("p", "v1", "global");
        RunProfile tenant = profile("p", "v2", "tenant");
        registry.register(global);
        registry.registerForTenant("tenant-a", tenant);
        assertSame(tenant, registry.resolve(TENANT_SESSION, "p").orElseThrow());
        assertSame(global, registry.resolve(OTHER_SESSION, "p").orElseThrow());

        registry.removeForTenant("tenant-a", "p");
        assertTrue(registry.resolve(TENANT_SESSION, "p").isEmpty());
        assertSame(global, registry.resolve(OTHER_SESSION, "p").orElseThrow());
        assertSame(tenant, registry.resolveForRecovery(
                TENANT_SESSION, "p", "v2", RunFingerprints.profile(tenant)).orElseThrow());
        assertSame(global, registry.resolveForRecovery(
                TENANT_SESSION, "p", "v1", RunFingerprints.profile(global)).orElseThrow());

        registry.registerForTenant("tenant-a", tenant);
        assertSame(tenant, registry.resolve(TENANT_SESSION, "p").orElseThrow());
    }

    /** Verifies concurrent CAS writers and readers never observe partially applied state. */
    @Test
    void concurrentReadersAndWritersSeeCompleteSnapshots() throws Exception {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        int versions = 24;
        ExecutorService executor = Executors.newFixedThreadPool(6);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int index = 0; index < versions; index++) {
                int version = index;
                tasks.add(() -> {
                    RunProfile profile = profile("p", "v" + version, "body-" + version);
                    registry.register(profile);
                    Optional<RunProfile> active = registry.resolve(TENANT_SESSION, "p");
                    assertTrue(active.isPresent());
                    assertEquals(profile.id(), active.orElseThrow().id());
                    assertFalse(active.orElseThrow().version().isBlank());
                    return null;
                });
            }
            List<Future<Void>> results = executor.invokeAll(tasks);
            for (Future<Void> result : results) {
                result.get();
            }
            for (int index = 0; index < versions; index++) {
                RunProfile profile = profile("p", "v" + index, "body-" + index);
                assertTrue(registry.resolveForRecovery(
                        TENANT_SESSION,
                        "p",
                        "v" + index,
                        RunFingerprints.profile(profile)).isPresent());
            }
        } finally {
            executor.shutdownNow();
        }
    }

    /** Verifies public arguments fail before any registry state is changed. */
    @Test
    void validatesIdentifiersAndNullInputs() {
        InMemoryRunProfileRegistry registry = new InMemoryRunProfileRegistry();
        assertThrows(JaException.class, () -> registry.registerForTenant(" ", profile("p", "v1", "x")));
        assertThrows(NullPointerException.class, () -> registry.register(null));
        assertThrows(NullPointerException.class, () -> registry.resolve(null, "p"));
        assertThrows(JaException.class, () -> registry.resolve(TENANT_SESSION, " "));
        assertThrows(JaException.class, () -> registry.resolveForRecovery(
                TENANT_SESSION, "p", " ", "fp"));
    }

    /** Creates a profile whose prompt provides a stable fingerprint-changing test dimension. */
    private static RunProfile profile(String id, String version, String prompt) {
        return RunProfile.builder(id, ModelRef.mock("model"))
                .version(version)
                .systemPrompt(prompt)
                .build();
    }
}
