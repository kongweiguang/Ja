/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Boundary tests for linked cancellation, idempotence, late registration, and callback isolation.
 *
 * @author kongweiguang
 */
class CancellationTokenTest {
    /** Verifies parent cancellation cascades through children exactly once. */
    @Test
    void cascadesFromParentToLinkedChildren() {
        CancellationTokenSource parent = new CancellationTokenSource();
        CancellationTokenSource child = parent.createLinkedChild();
        CancellationTokenSource grandchild = child.createLinkedChild();
        AtomicInteger notifications = new AtomicInteger();
        grandchild.onCancel(notifications::incrementAndGet);

        assertTrue(parent.cancel("stop"));
        assertFalse(parent.cancel("replacement"));
        assertTrue(child.isCancelled());
        assertTrue(grandchild.isCancelled());
        assertEquals(1, notifications.get());
        assertEquals("stop", parent.reason());
        assertTrue(grandchild.reason().contains("stop"));
    }

    /** Verifies the first reason wins and one broken callback cannot suppress later callbacks. */
    @Test
    void containsCallbackFailuresAndKeepsFirstReason() {
        CancellationTokenSource source = new CancellationTokenSource();
        AtomicInteger calls = new AtomicInteger();
        source.onCancel(() -> {
            throw new IllegalStateException("expected");
        });
        source.onCancel(calls::incrementAndGet);

        assertTrue(source.cancel("first"));
        assertFalse(source.cancel("second"));
        assertEquals("first", source.reason());
        assertEquals(1, calls.get());
        JaException error = assertThrows(JaException.class, source::throwIfCancelled);
        assertEquals(JaErrorCode.CANCELLED, error.errorCode());
    }

    /** Verifies immediate late callbacks and that closed registrations retain no callback. */
    @Test
    void supportsLateCallbacksAndRegistrationRemoval() throws Exception {
        CancellationTokenSource cancelled = new CancellationTokenSource();
        cancelled.cancel("done");
        AtomicInteger lateCalls = new AtomicInteger();
        cancelled.onCancel(lateCalls::incrementAndGet);
        assertEquals(1, lateCalls.get());

        CancellationTokenSource active = new CancellationTokenSource();
        AtomicInteger removedCalls = new AtomicInteger();
        AutoCloseable registration = active.onCancel(removedCalls::incrementAndGet);
        registration.close();
        active.cancel("stop");
        assertEquals(0, removedCalls.get());
    }

    /** Verifies closing a child does not cancel its parent or siblings. */
    @Test
    void closingChildIsIndependentFromParent() {
        CancellationTokenSource parent = new CancellationTokenSource();
        CancellationTokenSource child = parent.createLinkedChild();
        CancellationTokenSource sibling = parent.createLinkedChild();

        child.close();

        assertTrue(child.isCancelled());
        assertFalse(parent.isCancelled());
        assertFalse(sibling.isCancelled());
        parent.close();
        assertTrue(sibling.isCancelled());
    }

    /** Verifies the shared none token is inert and singleton-scoped. */
    @Test
    void noneTokenNeverCancels() {
        CancellationToken token = CancellationToken.none();
        AtomicInteger calls = new AtomicInteger();

        assertSame(token, CancellationToken.none());
        assertFalse(token.isCancelled());
        assertNull(token.reason());
        token.throwIfCancelled();
        token.onCancel(calls::incrementAndGet);
        assertEquals(0, calls.get());
    }
}
