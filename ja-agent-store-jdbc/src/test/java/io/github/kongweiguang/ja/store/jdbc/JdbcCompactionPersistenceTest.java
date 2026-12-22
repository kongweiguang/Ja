/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.session.CompactionDetails;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies backward-compatible persistence of legacy and v2 {@code COMPACTION} payloads and
 * optimistic CAS conflict rejection under concurrent writers with no schema migration.
 *
 * @author kongweiguang
 */
class JdbcCompactionPersistenceTest {

    private static final JacksonJsonCodec CODEC = new JacksonJsonCodec();

    /** Verifies a legacy 4-field COMPACTION JSON row deserializes cleanly with null details. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void legacyFourFieldCompactionJsonDeserializesWithNullDetails(String mode) throws Exception {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = SessionKey.of("legacy-compact");
        store.createSession(key, "legacy", Map.of());
        store.appendEntries(
                key, 0L, null, List.of(JdbcTestSupport.entry("legacy-compact", "e1", null, 1L)));

        String legacyJson = """
                {
                  "firstKeptEntryId": "e1",
                  "summary": "earlier turns summarized",
                  "tokensBefore": 12000,
                  "tokensAfter": 2400
                }
                """;
        try (Connection connection = dataSource.getConnection();
                PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO ja_session_entry (tenant_id, user_id, id, session_id, "
                                + "parent_id, revision, entry_type, payload_json, created_at_ms) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, key.tenantId());
            insert.setString(2, key.userId());
            insert.setString(3, "cmp-legacy");
            insert.setString(4, key.sessionId());
            insert.setString(5, "e1");
            insert.setLong(6, 2L);
            insert.setString(7, EntryType.COMPACTION.name());
            insert.setString(8, legacyJson);
            insert.setLong(9, 1_700_000_000_002L);
            assertEquals(1, insert.executeUpdate());
        }

        List<SessionEntry> entries = store.loadEntries(key);
        assertEquals(2, entries.size());
        SessionEntry compactionEntry = entries.get(1);
        assertEquals(EntryType.COMPACTION, compactionEntry.type());

        CompactionPayload decoded = CompactionPayload.fromJson(compactionEntry.payload());
        assertEquals("e1", decoded.firstKeptEntryId());
        assertEquals("earlier turns summarized", decoded.summary());
        assertEquals(12_000L, decoded.tokensBefore());
        assertEquals(2_400L, decoded.tokensAfter());
        assertNull(decoded.details());

        JsonValue reparsed = CODEC.parse(legacyJson);
        assertEquals(decoded, CompactionPayload.fromJson(reparsed));
    }

    /** Verifies a 5-field COMPACTION payload with full CompactionDetails round-trips identically. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void fiveFieldCompactionWithFullDetailsRoundTripsIdentically(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = SessionKey.of("v2-compact");
        store.createSession(key, "v2", Map.of());
        store.appendEntries(
                key, 0L, null, List.of(JdbcTestSupport.entry("v2-compact", "e1", null, 1L)));

        CompactionDetails details = new CompactionDetails(
                CompactionDetails.CURRENT_VERSION,
                "MANUAL",
                "model",
                "cmp-0",
                true,
                8,
                3,
                "PROVIDER_PLUS_DELTA",
                275L,
                "keep open SQL migrations verbatim",
                new Usage(1_500L, 350L, 200L, 50L, 80L, 1_850L));
        CompactionPayload original = new CompactionPayload(
                "e1", "structured compaction summary", 32_000L, 6_400L, details);
        SessionEntry compactionEntry = SessionEntry.compaction(
                "cmp-1",
                key.sessionId(),
                "e1",
                2L,
                original,
                Instant.ofEpochMilli(1_700_000_000_002L));

        SessionSnapshot saved = store.appendEntries(key, 1L, "e1", List.of(compactionEntry));
        assertEquals(2L, saved.version());
        assertEquals("cmp-1", saved.tipEntryId());

        SessionEntry reloaded = store.loadEntries(key).get(1);
        assertEquals(EntryType.COMPACTION, reloaded.type());
        CompactionPayload decoded = CompactionPayload.fromJson(reloaded.payload());
        assertEquals(original, decoded);
        assertEquals(details, decoded.details());
        assertEquals("keep open SQL migrations verbatim", decoded.details().customInstructions());
        assertEquals("cmp-0", decoded.details().previousCompactionId());
        assertTrue(decoded.details().splitTurn());
        assertEquals(new Usage(1_500L, 350L, 200L, 50L, 80L, 1_850L), decoded.details().summaryUsage());
    }

    /** Verifies stale-version and stale-tip compaction appends fail with SessionConflictException. */
    @ParameterizedTest
    @ValueSource(strings = {"", ";MODE=PostgreSQL"})
    void compactionCasConflictThrowsWhenConcurrentWriterAdvancesSession(String mode) {
        JdbcDataSource dataSource = JdbcTestSupport.dataSource(mode);
        JdbcSessionStore store = JdbcTestSupport.store(dataSource);
        SessionKey key = SessionKey.of("cas-compact");
        store.createSession(key, "cas", Map.of());
        SessionSnapshot base = store.appendEntries(
                key, 0L, null, List.of(JdbcTestSupport.entry("cas-compact", "e1", null, 1L)));

        // Concurrent writer advances session version from 1 -> 2 and tip from e1 -> e2 while compaction runs.
        SessionSnapshot advanced = store.appendEntries(
                key,
                base.version(),
                base.tipEntryId(),
                List.of(JdbcTestSupport.entry("cas-compact", "e2", "e1", 2L)));
        assertEquals(2L, advanced.version());
        assertEquals("e2", advanced.tipEntryId());

        CompactionPayload payload = new CompactionPayload(
                "e1",
                "stale summary",
                10_000L,
                2_000L,
                new CompactionDetails(
                        CompactionDetails.CURRENT_VERSION,
                        "THRESHOLD",
                        "default",
                        null,
                        false,
                        1,
                        1,
                        "HEURISTIC",
                        50L,
                        null,
                        null));
        SessionEntry staleCompaction = SessionEntry.compaction(
                "cmp-stale",
                key.sessionId(),
                base.tipEntryId(),
                base.version() + 1L,
                payload,
                Instant.ofEpochMilli(1_700_000_000_010L));

        SessionConflictException versionConflict = assertThrows(
                SessionConflictException.class,
                () -> store.appendEntries(
                        key, base.version(), base.tipEntryId(), List.of(staleCompaction)));
        assertEquals(base.version(), versionConflict.expectedVersion());
        assertEquals(advanced.version(), versionConflict.actualVersion());

        SessionConflictException tipConflict = assertThrows(
                SessionConflictException.class,
                () -> store.appendEntries(
                        key, advanced.version(), base.tipEntryId(), List.of(staleCompaction)));
        assertEquals(advanced.version(), tipConflict.actualVersion());
        assertTrue(tipConflict.getMessage().contains("Session tip conflict"));

        List<SessionEntry> persisted = store.loadEntries(key);
        assertEquals(List.of("e1", "e2"), persisted.stream().map(SessionEntry::id).toList());
        assertEquals(2L, store.findSession(key).orElseThrow().version());
    }
}
