/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.subrun;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for sub-run depth, concurrency, and tool permission policy boundaries.
 *
 * @author kongweiguang
 */
class SubRunPolicyTest {
    /** Verifies documented defaults and both inclusive boundaries of depth and concurrency checks. */
    @Test
    void defaultsExposeDocumentedLimitsAndSpawnBoundaries() {
        SubRunPolicy policy = SubRunPolicy.defaults();

        assertEquals(2, policy.maxDepth());
        assertEquals(4, policy.maxConcurrentChildren());
        assertFalse(policy.inheritAttachments());
        assertTrue(policy.allowedTools().isEmpty());
        assertTrue(policy.isToolAllowed("delegate_subtask"));
        assertTrue(policy.isToolAllowed("any_parent_tool"));

        assertDoesNotThrow(() -> policy.validateSpawn(1, 0));
        assertDoesNotThrow(() -> policy.validateSpawn(2, 3));
        assertInvalidArgument(() -> policy.validateSpawn(3, 0));
        assertInvalidArgument(() -> policy.validateSpawn(1, 4));
        assertInvalidArgument(() -> policy.validateSpawn(2, 4));
        assertInvalidArgument(() -> policy.validateSpawn(0, 0));
        assertInvalidArgument(() -> policy.validateSpawn(1, -1));
    }

    /** Verifies the disabled policy blocks all child runs while keeping valid record values. */
    @Test
    void disabledPolicyRejectsEverySpawn() {
        SubRunPolicy policy = SubRunPolicy.disabled();

        assertEquals(0, policy.maxDepth());
        assertEquals(0, policy.maxConcurrentChildren());
        assertFalse(policy.inheritAttachments());
        assertTrue(policy.allowedTools().isEmpty());
        assertTrue(policy.isToolAllowed("any_tool"));
        assertInvalidArgument(() -> policy.validateSpawn(1, 0));
        assertInvalidArgument(() -> policy.validateSpawn(0, 0));
    }

    /** Verifies constructor bounds reject negative limits and zero concurrency for enabled depth. */
    @Test
    void constructorRejectsInvalidBounds() {
        assertInvalidArgument(() -> new SubRunPolicy(-1, 1, false, Set.of()));
        assertInvalidArgument(() -> new SubRunPolicy(1, -1, false, Set.of()));
        assertInvalidArgument(() -> new SubRunPolicy(1, 0, false, Set.of()));
        assertInvalidArgument(() -> new SubRunPolicy(2, 0, true, Set.of()));
        assertThrows(NullPointerException.class, () -> new SubRunPolicy(1, 1, false, null));

        assertDoesNotThrow(() -> new SubRunPolicy(0, 0, false, Set.of()));
        assertDoesNotThrow(() -> new SubRunPolicy(0, 3, true, Set.of("read")));
        assertDoesNotThrow(() -> new SubRunPolicy(1, 1, true, Set.of("read")));
    }

    /** Verifies explicit allowlists filter tools and defensive copying prevents caller mutation. */
    @Test
    void allowedToolsFilterAndDefensivelyCopy() {
        Set<String> mutable = new HashSet<>();
        mutable.add("read");
        mutable.add("search");
        SubRunPolicy policy = new SubRunPolicy(2, 4, false, mutable);

        mutable.add("write");
        mutable.remove("read");

        assertEquals(Set.of("read", "search"), policy.allowedTools());
        assertTrue(policy.isToolAllowed("read"));
        assertTrue(policy.isToolAllowed("search"));
        assertFalse(policy.isToolAllowed("write"));
        assertFalse(policy.isToolAllowed("delete"));
        assertThrows(NullPointerException.class, () -> policy.isToolAllowed(null));
        assertThrows(
                UnsupportedOperationException.class,
                () -> policy.allowedTools().add("write"));
        assertThrows(
                NullPointerException.class,
                () -> new SubRunPolicy(2, 4, false, Set.of("read", null)));
    }

    /** Verifies custom depth and concurrency limits are enforced independently. */
    @Test
    void customPolicyEnforcesBothLimits() {
        SubRunPolicy policy = new SubRunPolicy(1, 2, true, Set.of("read"));

        assertTrue(policy.inheritAttachments());
        assertDoesNotThrow(() -> policy.validateSpawn(1, 0));
        assertDoesNotThrow(() -> policy.validateSpawn(1, 1));
        assertInvalidArgument(() -> policy.validateSpawn(2, 0));
        assertInvalidArgument(() -> policy.validateSpawn(1, 2));
    }

    /** Asserts an invalid argument failure carries the stable Ja error category. */
    private static void assertInvalidArgument(org.junit.jupiter.api.function.Executable executable) {
        JaException exception = assertThrows(JaException.class, executable);
        assertEquals(JaErrorCode.INVALID_ARGUMENT, exception.errorCode());
    }
}
