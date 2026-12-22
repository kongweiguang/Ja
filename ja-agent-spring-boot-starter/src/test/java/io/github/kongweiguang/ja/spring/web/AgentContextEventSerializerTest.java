/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import static io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.kongweiguang.ja.agent.domain.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.context.EstimateSource;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.session.CompactionDetails;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import org.junit.jupiter.api.Test;

/**
 * Verifies SSE serialization for context usage and compaction lifecycle events, including backward
 * compatibility for legacy compaction payloads and credential sanitization.
 *
 * @author kongweiguang
 */
class AgentContextEventSerializerTest {
    private static final String SESSION_ID = "session-ctx";
    private static final String RUN_ID = "run-ctx";

    private final AgentEventSerializer serializer = new AgentEventSerializer(MAPPER);

    /** Serializes every field of {@link AgentEvent.ContextUsageUpdated}. */
    @Test
    void serializesContextUsageUpdatedWithAllAccountingFields() throws Exception {
        ContextUsage usage = new ContextUsage(
                100L,
                200L,
                50L,
                1_000L,
                600L,
                250L,
                2_200L,
                2_500L,
                10_000L,
                8_000L,
                5_500L,
                12_000L,
                2_000L,
                EstimateSource.PROVIDER_PLUS_DELTA,
                "cmp-7",
                2L);
        AgentEvent.ContextUsageUpdated event =
                new AgentEvent.ContextUsageUpdated(SESSION_ID, RUN_ID, usage);

        assertThat(AgentEventSerializer.eventName(event)).isEqualTo("context_usage_updated");
        JsonNode node = MAPPER.readTree(serializer.serialize(event));
        assertThat(node.path("type").asText()).isEqualTo("context_usage_updated");
        assertThat(node.path("sessionId").asText()).isEqualTo(SESSION_ID);
        assertThat(node.path("runId").asText()).isEqualTo(RUN_ID);
        assertThat(node.path("systemTokens").asLong()).isEqualTo(100L);
        assertThat(node.path("toolSchemaTokens").asLong()).isEqualTo(200L);
        assertThat(node.path("responseSchemaTokens").asLong()).isEqualTo(50L);
        assertThat(node.path("conversationTokens").asLong()).isEqualTo(1_000L);
        assertThat(node.path("toolObservationTokens").asLong()).isEqualTo(600L);
        assertThat(node.path("attachmentTokens").asLong()).isEqualTo(250L);
        assertThat(node.path("estimatedInputTokens").asLong()).isEqualTo(2_200L);
        assertThat(node.path("effectiveInputTokens").asLong()).isEqualTo(2_500L);
        assertThat(node.path("inputLimitTokens").asLong()).isEqualTo(10_000L);
        assertThat(node.path("triggerTokens").asLong()).isEqualTo(8_000L);
        assertThat(node.path("targetTokens").asLong()).isEqualTo(5_500L);
        assertThat(node.path("contextWindowTokens").asLong()).isEqualTo(12_000L);
        assertThat(node.path("outputReserveTokens").asLong()).isEqualTo(2_000L);
        assertThat(node.path("utilizationRatio").asDouble()).isEqualTo(0.25);
        assertThat(node.path("estimateSource").asText()).isEqualTo("PROVIDER_PLUS_DELTA");
        assertThat(node.path("latestCompactionEntryId").asText()).isEqualTo("cmp-7");
        assertThat(node.path("compactionCount").asLong()).isEqualTo(2L);
    }

    /** Emits JSON null for {@code latestCompactionEntryId} when no compaction boundary exists yet. */
    @Test
    void serializesNullLatestCompactionEntryIdExplicitly() throws Exception {
        ContextUsage usage = new ContextUsage(
                0L, 0L, 0L, 10L, 0L, 0L, 10L, 10L, 1_000L, 800L, 550L, 1_200L, 200L,
                EstimateSource.HEURISTIC, null, 0L);

        JsonNode node = MAPPER.readTree(
                serializer.serialize(new AgentEvent.ContextUsageUpdated(SESSION_ID, RUN_ID, usage)));
        assertThat(node.has("latestCompactionEntryId")).isTrue();
        assertThat(node.get("latestCompactionEntryId").isNull()).isTrue();
    }

    /** Serializes compaction start trigger and pre-compaction token estimate. */
    @Test
    void serializesContextCompactionStarted() throws Exception {
        AgentEvent.ContextCompactionStarted event = new AgentEvent.ContextCompactionStarted(
                SESSION_ID, RUN_ID, CompactionTrigger.THRESHOLD, 9_500L);

        assertThat(AgentEventSerializer.eventName(event)).isEqualTo("context_compaction_started");
        JsonNode node = MAPPER.readTree(serializer.serialize(event));
        assertThat(node.path("type").asText()).isEqualTo("context_compaction_started");
        assertThat(node.path("trigger").asText()).isEqualTo("THRESHOLD");
        assertThat(node.path("tokensBefore").asLong()).isEqualTo(9_500L);
    }

    /** Serializes compaction failure with sanitized diagnostics and explicit recoverability. */
    @Test
    void serializesContextCompactionFailedWithSanitizedReason() throws Exception {
        AgentEvent.ContextCompactionFailed event = new AgentEvent.ContextCompactionFailed(
                SESSION_ID,
                RUN_ID,
                CompactionTrigger.OVERFLOW,
                "provider failed with Authorization: Bearer secret.jwt.token",
                true);

        assertThat(AgentEventSerializer.eventName(event)).isEqualTo("context_compaction_failed");
        String json = serializer.serialize(event);
        assertThat(json).doesNotContain("secret.jwt.token");
        JsonNode node = MAPPER.readTree(json);
        assertThat(node.path("type").asText()).isEqualTo("context_compaction_failed");
        assertThat(node.path("trigger").asText()).isEqualTo("OVERFLOW");
        assertThat(node.path("reason").asText()).contains("[redacted]");
        assertThat(node.path("recoverable").asBoolean()).isTrue();
    }

    /** Keeps legacy {@code context_compacted} fields intact while adding {@code savedTokens} and sanitized details. */
    @Test
    void serializesEnrichedContextCompactedPreservingLegacyFields() throws Exception {
        CompactionDetails details = new CompactionDetails(
                CompactionDetails.CURRENT_VERSION,
                "MANUAL",
                "model",
                "cmp-1",
                true,
                8,
                3,
                "CALIBRATED",
                42L,
                "focus on apiKey=raw-secret-123",
                Usage.ZERO);
        CompactionPayload payload = new CompactionPayload(
                "entry-10", "summary Bearer abc.def.ghi", 8_000L, 3_000L, details);
        AgentEvent.ContextCompacted event =
                new AgentEvent.ContextCompacted(SESSION_ID, RUN_ID, payload);

        assertThat(AgentEventSerializer.eventName(event)).isEqualTo("context_compacted");
        String json = serializer.serialize(event);
        assertThat(json).doesNotContain("abc.def.ghi", "raw-secret-123");
        JsonNode node = MAPPER.readTree(json);
        assertThat(node.path("type").asText()).isEqualTo("context_compacted");
        assertThat(node.path("firstKeptEntryId").asText()).isEqualTo("entry-10");
        assertThat(node.path("summary").asText()).contains("[redacted]");
        assertThat(node.path("tokensBefore").asLong()).isEqualTo(8_000L);
        assertThat(node.path("tokensAfter").asLong()).isEqualTo(3_000L);
        assertThat(node.path("savedTokens").asLong()).isEqualTo(5_000L);
        JsonNode detailsNode = node.path("details");
        assertThat(detailsNode.path("trigger").asText()).isEqualTo("MANUAL");
        assertThat(detailsNode.path("strategy").asText()).isEqualTo("model");
        assertThat(detailsNode.path("splitTurn").asBoolean()).isTrue();
        assertThat(detailsNode.path("removedMessages").asInt()).isEqualTo(8);
        assertThat(detailsNode.path("retainedMessages").asInt()).isEqualTo(3);
        assertThat(detailsNode.path("durationMillis").asLong()).isEqualTo(42L);
        assertThat(detailsNode.path("estimateSource").asText()).isEqualTo("CALIBRATED");
        assertThat(detailsNode.path("customInstructions").asText()).contains("[redacted]");
    }

    /** Omits {@code details} cleanly for legacy compaction payloads while still emitting {@code savedTokens}. */
    @Test
    void serializesLegacyContextCompactedWithoutDetails() throws Exception {
        CompactionPayload legacy = new CompactionPayload("entry-2", "compact summary", 5_000L, 2_200L);
        JsonNode node = MAPPER.readTree(
                serializer.serialize(new AgentEvent.ContextCompacted(SESSION_ID, RUN_ID, legacy)));

        assertThat(node.path("firstKeptEntryId").asText()).isEqualTo("entry-2");
        assertThat(node.path("summary").asText()).isEqualTo("compact summary");
        assertThat(node.path("tokensBefore").asLong()).isEqualTo(5_000L);
        assertThat(node.path("tokensAfter").asLong()).isEqualTo(2_200L);
        assertThat(node.path("savedTokens").asLong()).isEqualTo(2_800L);
        assertThat(node.has("details")).isFalse();
    }
}
