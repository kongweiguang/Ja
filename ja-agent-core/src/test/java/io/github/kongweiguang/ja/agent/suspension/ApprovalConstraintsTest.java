/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.suspension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for approval constraint merging and canonical policy tightening.
 *
 * @author kongweiguang
 */
class ApprovalConstraintsTest {
    /** Verifies validation, empty normalization, builder behavior, and effective timeout lookup. */
    @Test
    void validationBuilderAndTimeoutFor() {
        ApprovalConstraints none = ApprovalConstraints.none();
        assertSame(none, ApprovalConstraints.none());
        assertTrue(none.isEmpty());
        assertNull(none.timeout());
        assertEquals(Map.of(), none.toolTimeouts());
        assertEquals(Set.of(), none.requiredTools());

        ApprovalConstraints constraints = ApprovalConstraints.builder()
                .timeout(Duration.ofSeconds(20))
                .toolTimeout("read", Duration.ofSeconds(5))
                .requireTool("write")
                .revision(" ")
                .build();
        assertFalse(constraints.isEmpty());
        assertEquals(Duration.ofSeconds(5), constraints.timeoutFor("read"));
        assertEquals(Duration.ofSeconds(20), constraints.timeoutFor("other"));
        assertNull(constraints.revision());
        assertThrows(UnsupportedOperationException.class,
                () -> constraints.toolTimeouts().put("x", Duration.ofSeconds(1)));
        assertThrows(UnsupportedOperationException.class,
                () -> constraints.requiredTools().add("x"));
        assertThrows(IllegalArgumentException.class, () -> new ApprovalConstraints(
                Duration.ZERO, Map.of(), Set.of(), null));
        assertThrows(IllegalArgumentException.class, () -> ApprovalConstraints.builder()
                .toolTimeout("read", Duration.ofSeconds(-1))
                .build());
        assertThrows(RuntimeException.class, () -> ApprovalConstraints.builder()
                .requireTool(" ")
                .build());
    }

    /** Verifies merge resolves both layers' effective timeouts before taking the minimum. */
    @Test
    void mergeUsesEffectiveTimeoutsAndDeterministicRevision() {
        ApprovalConstraints left = ApprovalConstraints.builder()
                .timeout(Duration.ofSeconds(30))
                .toolTimeout("a", Duration.ofSeconds(40))
                .requireTool("left")
                .revision("left-rev")
                .build();
        ApprovalConstraints right = ApprovalConstraints.builder()
                .timeout(Duration.ofSeconds(10))
                .toolTimeout("b", Duration.ofSeconds(5))
                .requireTool("right")
                .revision("right-rev")
                .build();
        ApprovalConstraints merged = ApprovalConstraints.merge(left, right);

        assertEquals(Duration.ofSeconds(10), merged.timeout());
        assertEquals(Duration.ofSeconds(10), merged.toolTimeouts().get("a"));
        assertEquals(Duration.ofSeconds(5), merged.toolTimeouts().get("b"));
        assertEquals(Set.of("left", "right"), merged.requiredTools());
        assertNotEquals(null, merged.revision());
        assertTrue(merged.revision().length() <= SuspensionValidation.MAX_ID_LENGTH);
        assertEquals(merged, ApprovalConstraints.merge(right, left));
        assertSame(left, ApprovalConstraints.merge(left, null));
        assertSame(ApprovalConstraints.none(), ApprovalConstraints.merge(null, null));
        assertSame(
                ApprovalConstraints.none(),
                ApprovalConstraints.merge(
                        new ApprovalConstraints(null, null, null, null),
                        new ApprovalConstraints(null, null, null, null)));
    }

    /** Verifies tightening is a no-op for empty constraints and otherwise preserves the projector floor. */
    @Test
    void tightenComputesEffectiveMinimumAndCanonicalRevision() {
        ApprovalArgumentProjector projector = DefaultApprovalArgumentProjector.strictDefault();
        ApprovalPolicy base = new ApprovalPolicy(
                Duration.ofSeconds(30),
                projector,
                "base-v1",
                Map.of("a", Duration.ofSeconds(40)),
                Set.of("base"));
        assertSame(base, base.tighten(null));
        assertSame(base, base.tighten(ApprovalConstraints.none()));

        ApprovalConstraints constraints = ApprovalConstraints.builder()
                .timeout(Duration.ofSeconds(10))
                .toolTimeout("b", Duration.ofSeconds(5))
                .requireTool("extra")
                .build();
        ApprovalPolicy tightened = base.tighten(constraints);
        assertEquals(Duration.ofSeconds(10), tightened.timeout());
        assertEquals(Duration.ofSeconds(10), tightened.timeoutFor("a"));
        assertEquals(Duration.ofSeconds(5), tightened.timeoutFor("b"));
        assertEquals(Set.of("base", "extra"), tightened.requiredTools());
        assertSame(projector, tightened.argumentProjector());
        assertNotEquals(base.policyRevision(), tightened.policyRevision());
        assertTrue(tightened.policyRevision().startsWith("sha256:"));
        assertTrue(tightened.policyRevision().length() <= SuspensionValidation.MAX_ID_LENGTH);

        ApprovalPolicy changedTools = base.tighten(ApprovalConstraints.builder()
                .timeout(Duration.ofSeconds(10))
                .toolTimeout("b", Duration.ofSeconds(5))
                .requireTool("different")
                .build());
        assertNotEquals(tightened.policyRevision(), changedTools.policyRevision());
    }

    /** Verifies revision generation ignores map and set insertion order. */
    @Test
    void tightenRevisionIsIndependentOfCollectionOrder() {
        Map<String, Duration> firstMap = new LinkedHashMap<>();
        firstMap.put("a", Duration.ofSeconds(4));
        firstMap.put("b", Duration.ofSeconds(5));
        Map<String, Duration> secondMap = new LinkedHashMap<>();
        secondMap.put("b", Duration.ofSeconds(5));
        secondMap.put("a", Duration.ofSeconds(4));
        Set<String> firstSet = new LinkedHashSet<>(Set.of("a", "b"));
        Set<String> secondSet = new LinkedHashSet<>();
        secondSet.add("b");
        secondSet.add("a");
        ApprovalPolicy first = ApprovalPolicy.defaults().tighten(
                new ApprovalConstraints(Duration.ofSeconds(10), firstMap, firstSet, null));
        ApprovalPolicy second = ApprovalPolicy.defaults().tighten(
                new ApprovalConstraints(Duration.ofSeconds(10), secondMap, secondSet, null));
        assertEquals(first.policyRevision(), second.policyRevision());
    }
}
