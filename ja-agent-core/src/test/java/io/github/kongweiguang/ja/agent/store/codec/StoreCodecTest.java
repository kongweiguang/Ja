/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.governance.CostPolicy;
import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.profile.RunFingerprints;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.CancellationIntent;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.store.local.JsonlAgentStore;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.Usage;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests verifying Wave 2A JSON codec round-trips and legacy-JSON backward compatibility.
 *
 * @author kongweiguang
 */
class StoreCodecTest {
    private static final Instant T0 = Instant.parse("2026-12-22T12:00:00Z");

    /** Verifies {@code ToolCall.thoughtSignature} round-trips and is omitted when null. */
    @Test
    void messageCodecThoughtSignatureRoundTripAndLegacyOmission() {
        ToolCall signed = new ToolCall(
                "tc-1", "search", JsonObject.builder().put("q", "ja").build(), null, "sig-opaque-123");
        AssistantMessage withSig = new AssistantMessage(
                List.of(signed),
                "google-gemini",
                "google",
                "gemini-2.5-pro",
                "resp-1",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                T0,
                Duration.ofMillis(120));

        JsonObject encoded = MessageCodec.toJson(withSig);
        JsonObject block = (JsonObject) encoded.getArray("content").values().getFirst();
        assertEquals("sig-opaque-123", block.getString("thoughtSignature"));

        AssistantMessage decoded = (AssistantMessage) MessageCodec.fromJson(encoded);
        ToolCall decodedCall = (ToolCall) decoded.content().getFirst();
        assertEquals("sig-opaque-123", decodedCall.thoughtSignature());

        ToolCall unsigned = ToolCall.of("tc-2", "search", JsonObject.empty());
        AssistantMessage withoutSig = new AssistantMessage(
                List.of(unsigned),
                "openai",
                "openai",
                "gpt-4o",
                "resp-2",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                T0,
                Duration.ofMillis(80));
        JsonObject encodedUnsigned = MessageCodec.toJson(withoutSig);
        JsonObject unsignedBlock = (JsonObject) encodedUnsigned.getArray("content").values().getFirst();
        assertFalse(unsignedBlock.containsKey("thoughtSignature"));

        AssistantMessage decodedUnsigned = (AssistantMessage) MessageCodec.fromJson(encodedUnsigned);
        assertNull(((ToolCall) decodedUnsigned.content().getFirst()).thoughtSignature());
    }

    /** Verifies {@code ToolCall.thoughtSignature} round-trips inside {@code ToolResult} content blocks. */
    @Test
    void storeRecordCodecToolResultThoughtSignatureRoundTrip() {
        ToolCall signed = new ToolCall("tc-1", "calc", JsonObject.empty(), null, "sig-res-9");
        ToolResult result = new ToolResult(List.of(signed), null, false, false, Duration.ofMillis(5));
        JsonObject json = StoreRecordCodec.toolResultToJson(result);
        JsonObject block = (JsonObject) json.getArray("content").values().getFirst();
        assertEquals("sig-res-9", block.getString("thoughtSignature"));
        ToolResult decoded = StoreRecordCodec.toolResultFromJson(json);
        assertEquals("sig-res-9", ((ToolCall) decoded.content().getFirst()).thoughtSignature());
    }

    /** Verifies {@code RunProfileSnapshot.maxTokens} and {@code temperature} round-trip and tolerate absence. */
    @Test
    void runProfileSnapshotSamplingOverridesRoundTripAndLegacyFallback() {
        SessionKey sessionKey = new SessionKey("t", "u", "s");
        ModelRef model = ModelRef.mock("mock-model");
        RunProfileSnapshot snapshot = new RunProfileSnapshot(
                "prof-1",
                "1.0",
                "fp-1",
                sessionKey,
                model,
                List.of(model),
                Set.of("tool_a"),
                Set.of("srv-1"),
                RunBudget.unlimited(),
                ToolExecutionPolicy.defaults(),
                LoopGuardPolicy.defaults(),
                PromptCachePolicy.off(),
                ThinkingLevel.MEDIUM,
                SubRunPolicy.defaults(),
                "contract-1",
                4096,
                0.35);

        JsonObject json = StoreRecordCodec.runProfileSnapshotToJson(snapshot);
        assertEquals(4096, json.getInt("maxTokens"));
        RunProfileSnapshot decoded = StoreRecordCodec.runProfileSnapshotFromJson(json);
        assertEquals(4096, decoded.maxTokens());
        assertEquals(0.35, decoded.temperature());

        // Legacy JSON omitting maxTokens and temperature decodes them as null.
        JsonObject legacy = withoutKeys(json, "maxTokens", "temperature");
        RunProfileSnapshot decodedLegacy = StoreRecordCodec.runProfileSnapshotFromJson(legacy);
        assertNull(decodedLegacy.maxTokens());
        assertNull(decodedLegacy.temperature());

        // Non-numeric temperature fails fast.
        JsonObject badTemp = withField(json, "temperature", new JsonString("hot"));
        assertThrows(JaException.class, () -> StoreRecordCodec.runProfileSnapshotFromJson(badTemp));
    }

    /** Verifies {@code RunBudget.costPolicy} round-trips and defaults to {@code TRACK_IF_AVAILABLE}. */
    @Test
    void runBudgetCostPolicyRoundTripAndDefault() {
        RunBudget budget = RunBudget.builder()
                .maxCost(new MoneyAmount(new BigDecimal("1.50"), "USD"))
                .costPolicy(CostPolicy.REQUIRE_PRICING)
                .build();
        JsonObject json = StoreRecordCodec.runBudgetToJson(budget);
        assertEquals("REQUIRE_PRICING", json.getString("costPolicy"));
        assertEquals(CostPolicy.REQUIRE_PRICING, StoreRecordCodec.runBudgetFromJson(json).costPolicy());

        JsonObject legacy = withoutKeys(json, "costPolicy");
        assertEquals(CostPolicy.TRACK_IF_AVAILABLE, StoreRecordCodec.runBudgetFromJson(legacy).costPolicy());

        JsonObject invalid = withField(json, "costPolicy", new JsonString("UNKNOWN_POLICY"));
        assertThrows(JaException.class, () -> StoreRecordCodec.runBudgetFromJson(invalid));
    }

    /** Verifies all {@code ToolOrigin} variants round-trip standalone and inside {@code ToolIntent}. */
    @Test
    void toolOriginAndToolIntentRoundTripAndLegacyFallback() {
        for (ToolOrigin origin : List.of(
                ToolOrigin.local(),
                ToolOrigin.extension("workspace-ext"),
                ToolOrigin.mcp("github-mcp", "create_issue"))) {
            JsonObject encoded = StoreRecordCodec.toolOriginToJson(origin);
            assertEquals(origin, StoreRecordCodec.toolOriginFromJson(encoded));
        }

        assertThrows(
                JaException.class,
                () -> StoreRecordCodec.toolOriginFromJson(JsonObject.builder().put("kind", "BOGUS").build()));

        RunKey runKey = RunKey.of(new SessionKey("t", "u", "s"), "r1");
        ToolOrigin mcpOrigin = ToolOrigin.mcp("billing-srv", "refund");
        ToolIntent intent = new ToolIntent(
                runKey, "b1", 0, "tc-1", "custom_alias", JsonObject.empty(), "fp-1",
                ReplayPolicy.NEVER, "ek-1", ToolIntentState.PREPARED, 0, 1L,
                null, null, null, T0, mcpOrigin);
        JsonObject encodedIntent = StoreRecordCodec.toolIntentToJson(intent);
        assertEquals(mcpOrigin, StoreRecordCodec.toolIntentFromJson(encodedIntent).origin());

        JsonObject legacyIntent = withoutKeys(encodedIntent, "origin");
        assertEquals(ToolOrigin.local(), StoreRecordCodec.toolIntentFromJson(legacyIntent).origin());
    }

    /** Verifies {@code CancellationIntent} round-trips standalone and inside {@code StoredRun}. */
    @Test
    void cancellationIntentAndStoredRunRoundTripAndLegacyFallback() {
        CancellationIntent cancel = new CancellationIntent("cancel-op-1", "alice", "stop now", T0);
        JsonObject encodedCancel = StoreRecordCodec.cancellationIntentToJson(cancel);
        assertEquals(cancel, StoreRecordCodec.cancellationIntentFromJson(encodedCancel));

        SessionKey sessionKey = new SessionKey("t", "u", "s");
        ModelRef model = ModelRef.mock("mock-model");
        RunProfileSnapshot profile = new RunProfileSnapshot(
                "prof", "1.0", "fp", sessionKey, model, List.of(model), Set.of(), Set.of(),
                RunBudget.unlimited(), ToolExecutionPolicy.defaults(), LoopGuardPolicy.defaults(),
                PromptCachePolicy.off(), ThinkingLevel.LOW, SubRunPolicy.defaults(), null);
        StoredRun run = new StoredRun(
                RunKey.of(sessionKey, "r1"), RunState.RUNNING, ExecutionPhase.CALL_MODEL, 1L, null,
                null, null, profile, RunAccounting.ZERO, null, null, null, null, 0,
                null, null, null, T0, T0, null, cancel);
        JsonObject encodedRun = StoreRecordCodec.runToJson(run);
        StoredRun decoded = StoreRecordCodec.runFromJson(encodedRun);
        assertEquals(cancel, decoded.cancellation());

        JsonObject legacyRun = withoutKeys(encodedRun, "cancellation");
        assertNull(StoreRecordCodec.runFromJson(legacyRun).cancellation());
        assertThrows(
                JaException.class,
                () -> StoreRecordCodec.cancellationIntentFromJson(withoutKeys(encodedCancel, "actor")));
    }

    /** Verifies numeric and nested extraBodyParams round-trip through JSONL and canonical fingerprints. */
    @Test
    void compatibilityProfileNumericNestedRoundTripAndFingerprint(@TempDir Path tempDir) {
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("intVal", 1);
        nested.put("longVal", 42L);
        nested.put("decVal", new BigDecimal("1.50"));
        nested.put("listVal", List.of(1, 2L, new BigDecimal("3.0"), Map.of("k", "v")));
        CompatibilityProfile originalCompat = new CompatibilityProfile(
                true,
                true,
                false,
                "reasoning_content",
                Map.of("X-Tenant", "secret-header-value"),
                nested);
        ModelRef originalModel = new ModelRef(
                "custom",
                "m1",
                ModelApi.OPENAI_COMPLETIONS,
                URI.create("https://gateway.example/v1/chat/completions"),
                "CRED_1",
                originalCompat,
                ModelCapabilities.conservative());

        JsonObject encodedModel = StoreRecordCodec.modelRefToJson(originalModel);
        ModelRef decodedModel = StoreRecordCodec.modelRefFromJson(encodedModel);
        assertEquals(originalCompat, decodedModel.compatibility());
        assertEquals(originalCompat.hashCode(), decodedModel.compatibility().hashCode());

        // Persist and reload through JsonlAgentStore to confirm disk recovery matches equality.
        JsonlAgentStore store = new JsonlAgentStore(tempDir, Clock.fixed(T0, ZoneOffset.UTC));
        SessionKey sessionKey = new SessionKey("t", "u", "s-compat");
        RunKey runKey = RunKey.of(sessionKey, "r-compat");
        store.create(sessionKey, "compat", Map.of());
        RunProfile profile = RunProfile.defaults("default", originalModel);
        String fp = RunFingerprints.profile(profile);
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(profile, "1.0", fp, sessionKey);
        ExecutionFence fence = new ExecutionFence("owner-1", 0L, T0.plusSeconds(60));
        StoredRun run = new StoredRun(
                runKey, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L, fence,
                null, null, snapshot, RunAccounting.ZERO, null, null, null, null, 0,
                null, null, null, T0, T0, null, null);
        RunCheckpoint checkpoint = new RunCheckpoint(
                runKey, 0L, ExecutionPhase.PREPARE_TURN, 0, null, null, null,
                snapshot, TurnSnapshot.initial(0), RunAccounting.ZERO,
                OutputProgress.none(), PendingQueues.empty());
        store.start(new StartRunCommand(
                sessionKey, 0L, null, EntryBatch.of(List.of()), run, checkpoint,
                "op-compat", "req-fp", fence, List.of()));

        JsonlAgentStore reloaded = new JsonlAgentStore(tempDir, Clock.fixed(T0, ZoneOffset.UTC));
        ModelRef recoveredModel = reloaded.findRun(runKey).orElseThrow().profile().defaultModel();
        assertEquals(originalCompat, recoveredModel.compatibility());
        assertEquals(originalCompat.hashCode(), recoveredModel.compatibility().hashCode());

        // Fingerprints cover header values (via SHA-256), header names, params, and capabilities.
        CompatibilityProfile sameHeaderNameDiffValue = new CompatibilityProfile(
                true, true, false, "reasoning_content",
                Map.of("X-Tenant", "different-secret-value"), nested);
        CompatibilityProfile canonicalNumericCopy = new CompatibilityProfile(
                true, true, false, "reasoning_content",
                Map.of("X-Tenant", "secret-header-value"),
                Map.of(
                        "intVal", 1L,
                        "longVal", new BigDecimal("42.0"),
                        "decVal", new BigDecimal("1.5"),
                        "listVal", List.of(1L, 2, new BigDecimal("3"), Map.of("k", "v"))));
        CompatibilityProfile differentHeaderName = new CompatibilityProfile(
                true, true, false, "reasoning_content",
                Map.of("X-Other", "secret-header-value"), nested);

        assertNotEquals(fp, RunFingerprints.profile(RunProfile.defaults(
                "default",
                new ModelRef("custom", "m1", ModelApi.OPENAI_COMPLETIONS,
                        originalModel.endpoint(), "CRED_1",
                        sameHeaderNameDiffValue, ModelCapabilities.conservative()))));
        assertEquals(fp, RunFingerprints.profile(RunProfile.defaults(
                "default",
                new ModelRef("custom", "m1", ModelApi.OPENAI_COMPLETIONS,
                        originalModel.endpoint(), "CRED_1",
                        canonicalNumericCopy, ModelCapabilities.conservative()))));
        assertNotEquals(fp, RunFingerprints.profile(RunProfile.defaults(
                "default",
                new ModelRef("custom", "m1", ModelApi.OPENAI_COMPLETIONS,
                        originalModel.endpoint(), "CRED_1",
                        differentHeaderName, ModelCapabilities.conservative()))));
        assertNotEquals(fp, RunFingerprints.profile(RunProfile.defaults(
                "default",
                new ModelRef("custom", "m1", ModelApi.OPENAI_COMPLETIONS,
                        originalModel.endpoint(), "CRED_1",
                        originalCompat, ModelCapabilities.textOnly()))));
    }

    /** Returns a copy of {@code object} omitting the specified keys. */
    private static JsonObject withoutKeys(JsonObject object, String... keysToRemove) {
        Map<String, JsonValue> copy = new LinkedHashMap<>(object.fields());
        for (String key : keysToRemove) {
            copy.remove(key);
        }
        return new JsonObject(copy);
    }

    /** Returns a copy of {@code object} with one field replaced. */
    private static JsonObject withField(JsonObject object, String key, JsonValue value) {
        Map<String, JsonValue> copy = new LinkedHashMap<>(object.fields());
        copy.put(key, value);
        return new JsonObject(copy);
    }
}
