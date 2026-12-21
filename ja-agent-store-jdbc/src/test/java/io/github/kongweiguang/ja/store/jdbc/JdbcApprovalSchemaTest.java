/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies schema idempotency, strict structural diagnostics, and large-object capacity.
 *
 * @author kongweiguang
 */
class JdbcApprovalSchemaTest {
    /** Repeated installation stays idempotent and verification accepts every required object. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void installTwiceAndVerifyAcceptsCompletePhase8Schema(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);

        JdbcSessionSchema.install(dataSource);
        JdbcSessionSchema.install(dataSource);

        assertTrue(JdbcSessionSchema.verify(dataSource));
    }

    /** Missing explicit columns in new tables must fail with a clear column diagnostic. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void verifyRejectsMissingNewColumn(String mode) throws SQLException {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(dataSource);
        execute(dataSource, "ALTER TABLE ja_approval_request DROP COLUMN request_reason");

        SessionStorageException error = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(dataSource));

        assertTrue(error.getMessage().contains("request_reason"), error.getMessage());
        assertTrue(error.getMessage().contains("column"), error.getMessage());
    }

    /** Missing composite foreign keys and non-cascade delete rules must both fail verification. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void verifyRejectsMissingOrBrokenCompositeForeignKey(String mode) throws SQLException {
        JdbcDataSource missing = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(missing);
        execute(missing, "ALTER TABLE ja_approval_batch DROP CONSTRAINT fk_ja_approval_batch_run");
        SessionStorageException missingError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(missing));
        assertTrue(missingError.getMessage().contains("foreign key"), missingError.getMessage());

        JdbcDataSource nonCascade = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(nonCascade);
        execute(nonCascade, "ALTER TABLE ja_approval_batch DROP CONSTRAINT fk_ja_approval_batch_run");
        execute(
                nonCascade,
                "ALTER TABLE ja_approval_batch ADD CONSTRAINT fk_ja_approval_batch_run "
                        + "FOREIGN KEY (tenant_id, user_id, session_id, run_id) "
                        + "REFERENCES ja_session_run "
                        + "(tenant_id, user_id, session_id, run_id)");
        SessionStorageException cascadeError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(nonCascade));
        assertTrue(cascadeError.getMessage().contains("foreign key"), cascadeError.getMessage());
        assertTrue(cascadeError.getMessage().contains("CASCADE"), cascadeError.getMessage());

        JdbcDataSource requestMissing = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(requestMissing);
        execute(
                requestMissing,
                "ALTER TABLE ja_approval_request DROP CONSTRAINT fk_ja_approval_request_batch");
        SessionStorageException requestError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(requestMissing));
        assertTrue(requestError.getMessage().contains("foreign key"), requestError.getMessage());
    }

    /** Dropping any unique tenant-scoped constraint must fail verification as a missing unique index. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void verifyRejectsMissingUniqueIndexes(String mode) throws SQLException {
        for (String[] spec : List.of(
                new String[] {"ja_approval_batch", "uk_ja_approval_run_turn"},
                new String[] {"ja_approval_request", "uk_ja_approval_batch_call"},
                new String[] {"ja_session_attachment", "uk_ja_attachment_entry_block"})) {
            JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
            JdbcSessionSchema.install(dataSource);
            execute(
                    dataSource,
                    "ALTER TABLE " + spec[0] + " DROP CONSTRAINT " + spec[1]);

            SessionStorageException error = assertThrows(
                    SessionStorageException.class, () -> JdbcSessionSchema.verify(dataSource));

            assertTrue(error.getMessage().contains("unique index"), error.getMessage());
            assertTrue(error.getMessage().contains(spec[0]), error.getMessage());
        }
    }

    /** Small VARCHAR/TEXT replacements for large JSON and binary columns must fail capacity checks. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void verifyRejectsSmallReplacementColumnTypes(String mode) throws SQLException {
        JdbcDataSource jsonDataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(jsonDataSource);
        execute(
                jsonDataSource,
                "ALTER TABLE ja_approval_request "
                        + "ALTER COLUMN argument_summary_json SET DATA TYPE VARCHAR(100)");
        SessionStorageException jsonError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(jsonDataSource));
        assertTrue(jsonError.getMessage().contains("large JSON"), jsonError.getMessage());
        assertTrue(jsonError.getMessage().contains("argument_summary_json"), jsonError.getMessage());

        JdbcDataSource binaryDataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionSchema.install(binaryDataSource);
        execute(
                binaryDataSource,
                "ALTER TABLE ja_session_attachment "
                        + "ALTER COLUMN content_data SET DATA TYPE VARCHAR(100)");
        SessionStorageException binaryError = assertThrows(
                SessionStorageException.class, () -> JdbcSessionSchema.verify(binaryDataSource));
        assertTrue(binaryError.getMessage().contains("binary attachment"), binaryError.getMessage());
        assertTrue(binaryError.getMessage().contains("content_data"), binaryError.getMessage());
    }

    /** Payloads above 64 KiB round-trip through every large JSON and binary attachment column. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void storesLargeJsonAndBinaryPayloadsAbove64KiB(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        String huge = JdbcApprovalTestFixtures.text(100_000, 'x');
        SessionKey jsonKey = new SessionKey("tenant-a", "user-a", "large-json");
        store.createSession(jsonKey, "large-json", Map.of());
        SessionEntry userEntry = JdbcApprovalTestFixtures.messageEntry(
                "user-large", jsonKey, null, 1, huge, JdbcApprovalTestFixtures.T0);
        store.appendEntries(jsonKey, 0L, null, List.of(userEntry));
        Message decoded = MessageCodec.fromJson(store.loadEntries(jsonKey).getFirst().payload());
        assertEquals(
                huge,
                ((TextContent) ((UserMessage) decoded).content().getFirst()).text());

        SessionEntry assistant = JdbcApprovalTestFixtures.messageEntry(
                "assistant-large",
                jsonKey,
                "user-large",
                2,
                "assistant",
                JdbcApprovalTestFixtures.T0);
        JsonObject hugeArguments = JsonObject.builder().put("payload", huge).build();
        String batchId = "batch-large";
        String runId = "run-large";
        String approvalId = batchId + "-approval-1";
        ApprovalRequest request = new ApprovalRequest(
                approvalId,
                batchId,
                jsonKey,
                runId,
                0,
                0,
                "call-large",
                "refund_order",
                hugeArguments,
                "requires approval",
                2L,
                "assistant-large",
                JdbcApprovalTestFixtures.T0,
                JdbcApprovalTestFixtures.T0.plusSeconds(3600));
        FrozenToolCall call = new FrozenToolCall(
                0,
                ToolCall.of("call-large", "refund_order", hugeArguments),
                hugeArguments,
                FrozenCallDisposition.REQUIRE_APPROVAL,
                approvalId,
                null,
                "fp-large",
                "rev-large");
        RunContinuation continuation = new RunContinuation(
                runId,
                "op-" + runId,
                "user-large",
                1,
                Usage.ZERO,
                Duration.ZERO,
                "route",
                ThinkingLevel.OFF,
                null,
                null,
                0,
                0,
                List.of(),
                List.of());
        SuspendedToolBatch batch = new SuspendedToolBatch(
                batchId,
                jsonKey,
                "assistant-large",
                2L,
                "assistant-large",
                "policy-large",
                continuation,
                List.of(call),
                List.of(request),
                JdbcApprovalTestFixtures.T0);
        store.suspendBatch(jsonKey, 1L, "user-large", assistant, batch);

        StoredApprovalBatch stored = store.findOpenBatch(jsonKey).orElseThrow();
        assertEquals(batch, stored.batch());
        assertEquals(hugeArguments, stored.approvals().getFirst().request().argumentSummary());

        SessionKey binaryKey = new SessionKey("tenant-a", "user-a", "large-binary");
        store.createSession(binaryKey, "large-binary", Map.of());
        byte[] hugeBytes = JdbcApprovalTestFixtures.bytes(100_000, 5);
        StoredAttachment attachment =
                JdbcApprovalTestFixtures.imageAttachment("large-attachment", hugeBytes);
        SessionEntry entry = JdbcApprovalTestFixtures.messageEntry(
                "entry-large-binary",
                binaryKey,
                null,
                1,
                "payload",
                JdbcApprovalTestFixtures.T0);
        store.appendBatch(
                binaryKey,
                0L,
                null,
                new EntryBatch(List.of(entry), List.of(attachment)));

        StoredAttachment loaded = store.findAttachment(binaryKey, "large-attachment").orElseThrow();
        assertEquals(attachment.reference(), loaded.reference());
        assertArrayEquals(hugeBytes, loaded.content());
    }

    /** Executes one DDL statement against a test database. */
    private static void execute(JdbcDataSource dataSource, String sql) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
