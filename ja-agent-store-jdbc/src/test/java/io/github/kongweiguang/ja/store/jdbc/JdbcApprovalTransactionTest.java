/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Forces mid-transaction JDBC failures to prove atomic rollback of approvals and attachments.
 *
 * @author kongweiguang
 */
class JdbcApprovalTransactionTest {
    /** A failed approval-request insert rolls back the assistant entry, run row, and batch row. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void failedSuspendRollsBackAssistantEntryRunBatchAndRequests(String mode) throws SQLException {
        JdbcDataSource h2 = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(h2);
        AtomicReference<String> failMarker = new AtomicReference<>();
        JdbcSessionStore store = new JdbcSessionStore(failingDataSource(h2, failMarker));
        SessionKey key = new SessionKey("tenant-a", "user-a", "suspend-rollback");
        store.createSession(key, "session", Map.of());
        SessionEntry user = JdbcApprovalTestFixtures.messageEntry(
                "user-1", key, null, 1, "hello", JdbcApprovalTestFixtures.T0);
        store.appendEntries(key, 0L, null, List.of(user));
        SessionEntry assistant = JdbcApprovalTestFixtures.messageEntry(
                "assistant-1", key, "user-1", 2, "assistant", JdbcApprovalTestFixtures.T0);
        var batch = JdbcApprovalTestFixtures.suspendedBatch(
                key,
                "batch-rollback",
                "assistant-1",
                "run-rollback",
                "user-1",
                2L,
                "assistant-1",
                2,
                JdbcApprovalTestFixtures.T0,
                JdbcApprovalTestFixtures.T0.plusSeconds(3600));

        failMarker.set("INSERT INTO ja_approval_request");
        assertThrows(
                JaException.class,
                () -> store.suspendBatch(key, 1L, "user-1", assistant, batch));
        failMarker.set(null);

        SessionSnapshot snapshot = store.findSession(key).orElseThrow();
        assertEquals(1L, snapshot.version());
        assertEquals("user-1", snapshot.tipEntryId());
        assertEquals(1, store.loadEntries(key).size());
        assertEquals("user-1", store.loadEntries(key).getFirst().id());
        assertTrue(store.findOpenBatch(key).isEmpty());
        assertEquals(0, JdbcTestSupport.count(h2, JdbcSessionSchema.RUN_TABLE));
        assertEquals(0, JdbcTestSupport.count(h2, JdbcSessionSchema.APPROVAL_BATCH_TABLE));
        assertEquals(0, JdbcTestSupport.count(h2, JdbcSessionSchema.APPROVAL_REQUEST_TABLE));
        assertEquals(0, JdbcTestSupport.count(h2, JdbcSessionSchema.ATTACHMENT_TABLE));
    }

    /** A failed attachment insert rolls back previously inserted entries and session version change. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void failedAppendBatchRollsBackEntriesAndAttachments(String mode) throws SQLException {
        JdbcDataSource h2 = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(h2);
        AtomicReference<String> failMarker = new AtomicReference<>();
        JdbcSessionStore store = new JdbcSessionStore(failingDataSource(h2, failMarker));
        SessionKey key = new SessionKey("tenant-a", "user-a", "append-rollback");
        store.createSession(key, "session", Map.of());
        SessionEntry entry = JdbcApprovalTestFixtures.messageEntry(
                "entry-1", key, null, 1, "hello", JdbcApprovalTestFixtures.T0);
        StoredAttachment attachment =
                JdbcApprovalTestFixtures.imageAttachment("att-rollback", new byte[] {1, 2, 3});

        failMarker.set("INSERT INTO ja_session_attachment");
        assertThrows(
                JaException.class,
                () -> store.appendBatch(
                        key,
                        0L,
                        null,
                        new EntryBatch(List.of(entry), List.of(attachment))));
        failMarker.set(null);

        SessionSnapshot snapshot = store.findSession(key).orElseThrow();
        assertEquals(0L, snapshot.version());
        assertNull(snapshot.tipEntryId());
        assertTrue(store.loadEntries(key).isEmpty());
        assertTrue(store.findAttachment(key, "att-rollback").isEmpty());
        assertEquals(0, JdbcTestSupport.count(h2, JdbcSessionSchema.ENTRY_TABLE));
        assertEquals(0, JdbcTestSupport.count(h2, JdbcSessionSchema.ATTACHMENT_TABLE));
    }

    /** A failed terminal batch update rolls back tool results, attachments, and session version. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void failedCompleteBatchRollsBackToolResultsAttachmentsAndBatchState(String mode)
            throws SQLException {
        JdbcDataSource h2 = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(h2);
        AtomicReference<String> failMarker = new AtomicReference<>();
        JdbcSessionStore store = new JdbcSessionStore(failingDataSource(h2, failMarker));
        SessionKey key = new SessionKey("tenant-a", "user-a", "complete-rollback");
        JdbcApprovalTestFixtures.Suspension suspension = JdbcApprovalTestFixtures.suspend(
                store,
                key,
                "batch-complete-rollback",
                "run-complete-rollback",
                1,
                JdbcApprovalTestFixtures.T0.plusSeconds(3600));
        String approvalId = suspension.batch().approvals().getFirst().approvalId();
        store.recordDecision(
                key,
                new ApprovalSubmission(
                        approvalId, 2L, ApprovalDecision.APPROVE, "ok"),
                "user-1",
                JdbcApprovalTestFixtures.T0.plusSeconds(10));
        StoredApprovalBatch ready =
                store.findBatch(key, suspension.batch().batchId()).orElseThrow();
        ApprovalClaim claim = store.claimReadyBatch(
                        key,
                        ready.batch().batchId(),
                        ready.batchVersion(),
                        "claim-rollback",
                        JdbcApprovalTestFixtures.T0.plusSeconds(20))
                .orElseThrow();
        SessionEntry tool1 = JdbcApprovalTestFixtures.messageEntry(
                "tool-1",
                key,
                suspension.assistantEntry().id(),
                3,
                "result-1",
                JdbcApprovalTestFixtures.T0.plusSeconds(30));
        SessionEntry tool2 = JdbcApprovalTestFixtures.messageEntry(
                "tool-2", key, "tool-1", 4, "result-2", JdbcApprovalTestFixtures.T0.plusSeconds(31));
        StoredAttachment toolAttachment = JdbcApprovalTestFixtures.imageAttachment(
                "tool-att-rollback", JdbcApprovalTestFixtures.bytes(1024, 9));

        failMarker.set("UPDATE ja_approval_batch SET batch_state = 'COMPLETED'");
        assertThrows(
                JaException.class,
                () -> store.completeBatch(
                        key,
                        claim,
                        new EntryBatch(List.of(tool1, tool2), List.of(toolAttachment))));
        failMarker.set(null);

        SessionSnapshot snapshot = store.findSession(key).orElseThrow();
        assertEquals(2L, snapshot.version());
        assertEquals(suspension.assistantEntry().id(), snapshot.tipEntryId());
        assertEquals(2, store.loadEntries(key).size());
        assertTrue(store.findAttachment(key, "tool-att-rollback").isEmpty());
        StoredApprovalBatch executing =
                store.findBatch(key, suspension.batch().batchId()).orElseThrow();
        assertEquals(ApprovalBatchStatus.EXECUTING, executing.state());
        assertEquals(claim.batchVersion(), executing.batchVersion());
        assertEquals(claim.claimId(), executing.claimId());
        assertTrue(store.findOpenBatch(key).isPresent());
        assertEquals(0, JdbcTestSupport.count(h2, JdbcSessionSchema.ATTACHMENT_TABLE));
        assertFalse(store.loadEntries(key).stream().anyMatch(entry -> entry.id().equals("tool-1")));
    }

    /** Wraps connections and statements so one configurable SQL statement fails inside its transaction. */
    private static DataSource failingDataSource(
            JdbcDataSource delegate, AtomicReference<String> failMarker) {
        return (DataSource) Proxy.newProxyInstance(
                JdbcApprovalTransactionTest.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("getConnection")
                            && (arguments == null || arguments.length == 0)) {
                        Connection connection = delegate.getConnection();
                        return failingConnection(connection, failMarker);
                    }
                    return invoke(delegate, method, arguments);
                });
    }

    /** Wraps a connection and its prepared statements without changing transaction semantics. */
    private static Connection failingConnection(
            Connection delegate, AtomicReference<String> failMarker) {
        return (Connection) Proxy.newProxyInstance(
                JdbcApprovalTransactionTest.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("prepareStatement")
                            && arguments != null
                            && arguments.length >= 1
                            && arguments[0] instanceof String sql) {
                        PreparedStatement statement =
                                (PreparedStatement) invoke(delegate, method, arguments);
                        return failingStatement(statement, sql, failMarker);
                    }
                    return invoke(delegate, method, arguments);
                });
    }

    /** Fails selected execute methods based on the SQL text captured at prepare time. */
    private static PreparedStatement failingStatement(
            PreparedStatement delegate, String sql, AtomicReference<String> failMarker) {
        return (PreparedStatement) Proxy.newProxyInstance(
                JdbcApprovalTransactionTest.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class},
                (proxy, method, arguments) -> {
                    String name = method.getName();
                    String marker = failMarker.get();
                    if (marker != null
                            && sql.contains(marker)
                            && (name.equals("executeUpdate")
                                    || name.equals("executeLargeUpdate")
                                    || name.equals("executeBatch")
                                    || name.equals("execute"))) {
                        throw new SQLException("forced failure for " + marker);
                    }
                    return invoke(delegate, method, arguments);
                });
    }

    /** Unwraps reflective invocation so JDBC proxy exceptions keep their original type. */
    private static Object invoke(Object target, Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException error) {
            throw error.getCause();
        }
    }
}
