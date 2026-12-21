/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises the JDBC store against the real PostgreSQL and MySQL servers used by release CI.
 *
 * <p>Local builds skip these checks unless a JDBC URL is supplied. Each test drops only Ja-owned
 * tables in dependency order, then installs and verifies the production schema before exercising
 * public store APIs.
 *
 * @author kongweiguang
 */
class ExternalJdbcDatabaseIT {
    private static final Instant BASE_TIME = Instant.parse("2026-12-01T00:00:00Z");

    private DataSource dataSource;
    private JdbcSessionStore store;
    private JdbcDialect expectedDialect;
    private JdbcDialect actualDialect;

    /** Skips offline runs and verifies reset permission and dialect before touching the schema. */
    @BeforeEach
    void prepareDatabase() throws SQLException {
        ExternalJdbcDatabaseSettings settings = ExternalJdbcDatabaseSettings.read();
        Assumptions.assumeTrue(
                settings.isConfigured(),
                "Skipping external DB IT: set -Dja.jdbc.it.url or JA_JDBC_IT_URL");
        settings.requireResetAllowed();
        dataSource = new DriverManagerDataSource(
                settings.url(), settings.username(), settings.password());
        expectedDialect = settings.expectedDialect();
        try (Connection connection = dataSource.getConnection()) {
            actualDialect = JdbcDialect.detect(connection);
            if (expectedDialect != null) {
                assertEquals(
                        expectedDialect,
                        actualDialect,
                        "Configured JDBC dialect does not match the connected database");
            }
        }
        ExternalJdbcDatabaseSupport.dropJaTables(dataSource);
        JdbcSessionSchema.install(dataSource);
        assertTrue(JdbcSessionSchema.verify(dataSource));
        store = new JdbcSessionStore(dataSource);
    }

    /** Checks live dialect detection and repeatable production schema installation. */
    @Test
    void schemaInstallAndVerifyIsIdempotentAndMatchesExpectedDialect() {
        if (expectedDialect != null) {
            assertEquals(expectedDialect, actualDialect);
        }
        JdbcSessionSchema.install(dataSource);
        assertTrue(JdbcSessionSchema.verify(dataSource));
    }

    /** Checks tenant isolation, branching, pagination, deletion cascades, and exact SQL identity. */
    @Test
    void multiTenantSessionTreeAndExactIdentitySemantics() throws SQLException {
        SessionKey primary = new SessionKey("tenant-pad", "user-a", "tree-a");
        SessionKey sibling = new SessionKey("tenant-pad", "user-a", "tree-b");
        SessionKey otherTenant = new SessionKey("tenant-other", "user-a", "tree-a");
        store.createSession(primary, "primary", Map.of());
        store.createSession(sibling, "sibling", Map.of());
        store.createSession(otherTenant, "other tenant", Map.of());
        SessionEntry first = JdbcTestSupport.entry("tree-a", "entry-1", null, 1);
        SessionEntry second = JdbcTestSupport.entry("tree-a", "entry-2", "entry-1", 2);
        store.appendEntries(primary, 0L, null, List.of(first, second));

        SessionSnapshot branched = store.switchTip(primary, 2L, "entry-1");
        SessionEntry branch = JdbcTestSupport.entry("tree-a", "entry-3", "entry-1", 4);
        store.appendEntries(primary, branched.version(), "entry-1", List.of(branch));
        SessionTree tree = new SessionTree(store.findSession(primary).orElseThrow(), store.loadEntries(primary));

        assertEquals(List.of("entry-1", "entry-3"), tree.activePath().stream()
                .map(SessionEntry::id)
                .toList());
        assertEquals(3, tree.allEntries().size());
        assertEquals(2, store.listSessions("tenant-pad", "user-a", 1, 0).size()
                + store.listSessions("tenant-pad", "user-a", 1, 1).size());
        assertTrue(store.findSession(otherTenant).isPresent());

        store.deleteSession(primary);
        assertTrue(store.findSession(primary).isEmpty());
        assertTrue(store.findSession(sibling).isPresent());
        assertTrue(store.findSession(otherTenant).isPresent());
        assertEquals(0, JdbcTestSupport.count(dataSource, JdbcSessionSchema.ENTRY_TABLE));
        assertEquals(2, JdbcTestSupport.count(dataSource, JdbcSessionSchema.SESSION_TABLE));
        ExternalJdbcDatabaseSupport.assertSqlIdentityValuesAreDistinct(
                dataSource, actualDialect, "tenant-pad", "tenant-pad ");
        if (actualDialect == JdbcDialect.MYSQL) {
            ExternalJdbcDatabaseSupport.assertMysqlNoPadCollation(dataSource);
        }
    }

    /** Checks owned run start, idempotent operation keys, lease renewal, finish, and durable ordering. */
    @Test
    void durableRunLifecycleLeaseHeartbeatAndListRunsOrdering() {
        SessionKey key = SessionKey.of("durable-runs");
        store.createSession(key, "runs", Map.of());
        List<String> persistedIds = new ArrayList<>();
        persistedIds.add(ExternalJdbcDatabaseSupport.finishOwnedRun(
                store, key, "run-z", BASE_TIME));
        persistedIds.add(ExternalJdbcDatabaseSupport.finishOwnedRun(
                store, key, "run-b", BASE_TIME.plusSeconds(1)));
        persistedIds.add(ExternalJdbcDatabaseSupport.finishOwnedRun(
                store, key, "run-a", BASE_TIME.plusSeconds(1)));

        JdbcSessionStore reopened = new JdbcSessionStore(dataSource);
        assertEquals(List.of("run-z", "run-a", "run-b"), reopened.listRuns(key).stream()
                .map(StoredRun::runId)
                .toList());
        assertEquals(3, persistedIds.size());
    }

    /** Checks the complete approval state machine and a binary payload's durable digest round trip. */
    @Test
    void approvalBatchAndBinaryAttachmentRoundTrip() {
        SessionKey approvalKey = SessionKey.of("approval-lifecycle");
        JdbcApprovalTestFixtures.Suspension suspension = JdbcApprovalTestFixtures.suspend(
                store,
                approvalKey,
                "approval-batch",
                "approval-run",
                1,
                BASE_TIME.plusSeconds(3_600));
        var request = suspension.batch().approvals().getFirst();
        var decision = store.recordDecision(
                approvalKey,
                new ApprovalSubmission(
                        request.approvalId(),
                        suspension.snapshot().version(),
                        ApprovalDecision.APPROVE,
                        "reviewed"),
                "reviewer",
                BASE_TIME.plusSeconds(10));
        assertTrue(decision.ready());
        var claim = store.claimReadyBatch(
                        approvalKey,
                        suspension.batch().batchId(),
                        decision.batch().batchVersion(),
                        "claim-external-db",
                        BASE_TIME.plusSeconds(20))
                .orElseThrow();
        SessionEntry toolResult = JdbcApprovalTestFixtures.toolResultEntry(
                "approval-tool-result",
                approvalKey,
                suspension.assistantEntry().id(),
                suspension.snapshot().version() + 1,
                suspension.batch().calls().getFirst().originalCall().id(),
                "refund_order",
                false,
                BASE_TIME.plusSeconds(30));
        store.completeBatch(approvalKey, claim, EntryBatch.single(toolResult));
        assertEquals(
                io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus.COMPLETED,
                store.findBatch(approvalKey, suspension.batch().batchId()).orElseThrow().state());

        SessionKey attachmentKey = SessionKey.of("binary-round-trip");
        byte[] bytes = JdbcApprovalTestFixtures.bytes(131_071, 19);
        StoredAttachment attachment = JdbcApprovalTestFixtures.imageAttachment("binary-image", bytes);
        ImageContent image = new ImageContent(Base64.getEncoder().encodeToString(bytes), "image/png");
        UserMessage message = new UserMessage(
                List.of(TextContent.of("binary payload"), image), BASE_TIME);
        JsonObject payload = MessageCodec.toJson(message, ignored -> attachment.reference());
        SessionEntry attachmentEntry = new SessionEntry(
                "binary-entry",
                attachmentKey.sessionId(),
                null,
                1L,
                EntryType.MESSAGE,
                payload,
                BASE_TIME);
        store.createSession(attachmentKey, "binary", Map.of());
        store.appendBatch(
                attachmentKey,
                0L,
                null,
                new EntryBatch(List.of(attachmentEntry), List.of(attachment)));

        StoredAttachment loaded = store.findAttachment(attachmentKey, "binary-image").orElseThrow();
        assertArrayEquals(bytes, loaded.content());
        assertEquals(JdbcApprovalTestFixtures.sha256Hex(bytes), loaded.reference().sha256());
    }

    /** Races eight independent JDBC connections against one version and counts the exact CAS result. */
    @Test
    void concurrentCasContentionProducesSingleWinnerPerVersion() throws Exception {
        SessionKey key = SessionKey.of("concurrent-cas");
        store.createSession(key, "contention", Map.of());
        int writers = 8;
        CountDownLatch ready = new CountDownLatch(writers);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        List<Future<Boolean>> outcomes = new ArrayList<>();
        try {
            for (int index = 0; index < writers; index++) {
                int writer = index;
                outcomes.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        store.appendEntries(
                                key,
                                0L,
                                null,
                                List.of(JdbcTestSupport.entry(
                                        key.sessionId(), "contender-" + writer, null, 1L)));
                        return true;
                    } catch (SessionConflictException expected) {
                        return false;
                    }
                }));
            }
            assertTrue(ready.await(20, TimeUnit.SECONDS), "CAS writers did not become ready");
            start.countDown();
            int winners = 0;
            int conflicts = 0;
            for (Future<Boolean> outcome : outcomes) {
                if (outcome.get(30, TimeUnit.SECONDS)) {
                    winners++;
                } else {
                    conflicts++;
                }
            }
            assertEquals(1, winners);
            assertEquals(writers - 1, conflicts);
            assertEquals(1, store.loadEntries(key).size());
            assertEquals(1L, store.findSession(key).orElseThrow().version());
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }
}
