/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.output.JacksonStructuredOutputDecoder;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.StructuredOutputDecoder;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.agent.store.SessionStore;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.Usage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reconstructs complete terminal {@link AgentResult} instances from durable {@link StoredRun}
 * snapshots so restarted reads and cross-node reconciliations retain both {@code finalMessage} and
 * decoded structured output values.
 *
 * <p>Attachments are replaced with lightweight text markers when loading the final entry so
 * result reconstruction never pulls binary blobs into memory unnecessarily.
 *
 * @author kongweiguang
 */
public final class StoredRunResultResolver {
    private static final Logger LOGGER = LoggerFactory.getLogger(StoredRunResultResolver.class);
    private static final int MAX_DIAGNOSTIC_CHARS = 256;

    private final SessionStore sessionStore;
    private final Function<String, Optional<OutputContract<?>>> contractResolver;
    private final StructuredOutputDecoder decoder;

    /** Creates a resolver backed by the default hardened Jackson structured-output decoder. */
    public StoredRunResultResolver(
            SessionStore sessionStore,
            Function<String, Optional<OutputContract<?>>> contractResolver) {
        this(sessionStore, contractResolver, new JacksonStructuredOutputDecoder());
    }

    /** Creates a resolver with an explicit structured-output decoder port. */
    public StoredRunResultResolver(
            SessionStore sessionStore,
            Function<String, Optional<OutputContract<?>>> contractResolver,
            StructuredOutputDecoder decoder) {
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore");
        this.contractResolver = Objects.requireNonNull(contractResolver, "contractResolver");
        this.decoder = Objects.requireNonNull(decoder, "decoder");
    }

    /**
     * Resolves a registered {@link OutputContract} for {@code stored} only when both contract id
     * and fingerprint match exactly.
     */
    public Optional<OutputContract<?>> resolveContract(StoredRun stored) {
        Objects.requireNonNull(stored, "stored");
        if (stored.outputContractId() == null) {
            return Optional.empty();
        }
        return contractResolver.apply(stored.outputContractId())
                .filter(contract -> Objects.equals(
                        contract.fingerprint(), stored.outputContractFingerprint()));
    }

    /**
     * Reconstructs a full terminal {@link AgentResult} using the matching registered output
     * contract, if any.
     */
    public AgentResult<?> resolveWithRegisteredContract(StoredRun stored) {
        OutputContract<?> contract = resolveContract(stored).orElse(null);
        return resolve(stored, contract);
    }

    /**
     * Reconstructs a typed terminal {@link AgentResult} from {@code stored}, loading the final
     * assistant message via {@code finalEntryId} and decoding {@code terminalResultJson} when a
     * fingerprint-matching {@code expectedContract} is supplied.
     */
    public <T> AgentResult<T> resolve(StoredRun stored, OutputContract<T> expectedContract) {
        return resolveInternal(stored, expectedContract, false);
    }

    /**
     * Reconstructs a typed terminal {@link AgentResult} strictly enforcing structured-output
     * restoration: when {@code stored} is {@code COMPLETED} and {@code expectedContract} is
     * non-null, contract binding mismatch, missing payload, or decoding failure throws
     * {@link JaException} ({@code INTERNAL_ERROR}) instead of returning a {@code null} value.
     */
    public <T> AgentResult<T> resolveStrict(StoredRun stored, OutputContract<T> expectedContract) {
        return resolveInternal(stored, expectedContract, true);
    }

    /** Shared implementation supporting permissive history reads and strict typed restoration. */
    private <T> AgentResult<T> resolveInternal(
            StoredRun stored, OutputContract<T> expectedContract, boolean strictStructured) {
        Objects.requireNonNull(stored, "stored");
        if (!stored.state().isTerminal()) {
            throw JaException.invalidArgument(
                    "StoredRunResultResolver requires a terminal StoredRun state: " + stored.state());
        }
        AssistantMessage finalMessage = stored.state() == RunState.COMPLETED
                ? loadFinalMessage(stored)
                : null;
        T decodedValue = strictStructured
                ? decodeStructuredValueStrict(stored, expectedContract)
                : decodeStructuredValue(stored, expectedContract);
        JaException failure = buildStoredFailure(stored);
        Usage usage = stored.accounting().consumedUsage();
        String terminationReason = stored.state() == RunState.COMPLETED
                ? null
                : stored.errorMessage();
        return new AgentResult<>(
                stored.key(),
                stored.state(),
                finalMessage,
                decodedValue,
                usage,
                stored.accounting(),
                stored.accounting().turnCount(),
                stored.accounting().activeDuration(),
                failure,
                terminationReason);
    }

    /**
     * Strictly decodes {@code stored.terminalResultJson()} for a completed run carrying an
     * explicit {@code expectedContract}, throwing {@code INTERNAL_ERROR} on any mismatch, absence,
     * null result, or decoding failure.
     */
    private <T> T decodeStructuredValueStrict(StoredRun stored, OutputContract<T> expectedContract) {
        if (stored.state() != RunState.COMPLETED || expectedContract == null) {
            return null;
        }
        if (!Objects.equals(stored.outputContractId(), expectedContract.id())
                || !Objects.equals(
                        stored.outputContractFingerprint(), expectedContract.fingerprint())) {
            throw JaException.internalError(
                    "Stored run '" + stored.runId()
                            + "' output contract binding does not match expected contract '"
                            + expectedContract.id() + "'",
                    null);
        }
        if (stored.terminalResultJson() == null) {
            throw JaException.internalError(
                    "Stored run '" + stored.runId()
                            + "' is missing persisted structured payload for contract '"
                            + expectedContract.id() + "'",
                    null);
        }
        T decoded;
        try {
            decoded = decoder.decode(stored.terminalResultJson(), expectedContract.resultType());
        } catch (RuntimeException error) {
            throw JaException.internalError(
                    "Failed decoding persisted structured output for run '" + stored.runId()
                            + "' and contract '" + expectedContract.id() + "'",
                    error);
        }
        if (decoded == null) {
            throw JaException.internalError(
                    "Decoded structured output was null for run '" + stored.runId()
                            + "' and contract '" + expectedContract.id() + "'",
                    null);
        }
        return decoded;
    }

    /**
     * Decodes {@code stored.terminalResultJson()} strictly into {@code expectedContract.resultType()}
     * only when the contract fingerprint matches the persisted run binding.
     */
    private <T> T decodeStructuredValue(StoredRun stored, OutputContract<T> expectedContract) {
        if (stored.state() != RunState.COMPLETED
                || stored.terminalResultJson() == null
                || expectedContract == null) {
            return null;
        }
        if (!Objects.equals(stored.outputContractId(), expectedContract.id())
                || !Objects.equals(
                        stored.outputContractFingerprint(), expectedContract.fingerprint())) {
            return null;
        }
        try {
            return decoder.decode(stored.terminalResultJson(), expectedContract.resultType());
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Failed decoding persisted structured result for run {} with contract {}: {}",
                    stored.runId(),
                    expectedContract.id(),
                    safeMessage(error));
            return null;
        }
    }

    /**
     * Reads {@code stored.finalEntryId()} from the active path first, falling back to the full
     * session tree if later branching or compaction moved the completed entry off the active tip.
     */
    private AssistantMessage loadFinalMessage(StoredRun stored) {
        String finalEntryId = stored.finalEntryId();
        if (finalEntryId == null) {
            return null;
        }
        try {
            SessionReadView active = sessionStore.readActive(stored.sessionKey());
            AssistantMessage found = findAssistantMessage(active.activeEntries(), finalEntryId);
            if (found != null) {
                return found;
            }
            SessionTree tree = sessionStore.readTree(stored.sessionKey());
            return findAssistantMessage(tree.allEntries(), finalEntryId);
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Failed restoring finalMessage for run {}: {}",
                    stored.runId(),
                    safeMessage(error));
            return null;
        }
    }

    /** Scans entries backward because terminal messages normally sit near the end of the path. */
    private static AssistantMessage findAssistantMessage(List<SessionEntry> entries, String entryId) {
        for (int index = entries.size() - 1; index >= 0; index--) {
            SessionEntry entry = entries.get(index);
            if (!entryId.equals(entry.id()) || entry.type() != EntryType.MESSAGE) {
                continue;
            }
            Message message = MessageCodec.fromJson(omitAttachments(entry.payload()), null);
            return message instanceof AssistantMessage assistant ? assistant : null;
        }
        return null;
    }

    /** Replaces persisted binary attachment blocks with safe markers during result restoration. */
    private static JsonValue omitAttachments(JsonValue payload) {
        if (!(payload instanceof JsonObject object)) {
            return payload;
        }
        JsonValue content = object.get("content");
        if (!(content instanceof JsonArray array)) {
            return object;
        }
        boolean modified = false;
        List<JsonValue> blocks = new ArrayList<>(array.size());
        for (JsonValue value : array.values()) {
            if (value instanceof JsonObject block) {
                JsonValue typeValue = block.get("type");
                String type = typeValue instanceof JsonString s ? s.value() : null;
                if ("attachment".equals(type) || "image".equals(type) || "document".equals(type)) {
                    JsonValue mimeValue = block.get("mimeType");
                    String mime = mimeValue instanceof JsonString s ? s.value() : null;
                    String safeMime = mime == null || mime.isBlank() ? "unknown" : mime.strip();
                    blocks.add(JsonObject.builder()
                            .put("type", "text")
                            .put("text", "[omitted attachment: " + safeMime + "]")
                            .build());
                    modified = true;
                    continue;
                }
            }
            blocks.add(value);
        }
        if (!modified) {
            return object;
        }
        JsonObject.Builder builder = JsonObject.builder();
        for (Map.Entry<String, JsonValue> field : object.fields().entrySet()) {
            if ("content".equals(field.getKey())) {
                builder.put("content", JsonArray.of(blocks));
            } else {
                builder.put(field.getKey(), field.getValue());
            }
        }
        return builder.build();
    }

    /** Reconstructs a typed failure descriptor for non-completed durable terminal runs. */
    private static JaException buildStoredFailure(StoredRun stored) {
        if (stored.state() == RunState.COMPLETED) {
            return null;
        }
        String message = stored.errorMessage() == null || stored.errorMessage().isBlank()
                ? (stored.state() == RunState.CANCELLED ? "Run cancelled" : "Run failed")
                : stored.errorMessage();
        if (stored.state() == RunState.CANCELLED) {
            return JaException.cancelled(message);
        }
        String code = stored.errorCode();
        if (code != null) {
            for (JaErrorCode value : JaErrorCode.values()) {
                if (value.name().equals(code) || value.code().equals(code)) {
                    return JaException.of(value, false, null, null, message, null);
                }
            }
        }
        return JaException.internalError(message, null);
    }

    /** Sanitizes throwable diagnostics before logging. */
    private static String safeMessage(Throwable error) {
        String raw = error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
        return SensitiveDataSanitizer.sanitizeDiagnostic(raw, MAX_DIAGNOSTIC_CHARS);
    }
}
