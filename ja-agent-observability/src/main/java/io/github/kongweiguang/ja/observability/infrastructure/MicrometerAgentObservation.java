/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability.infrastructure;

import io.github.kongweiguang.ja.agent.domain.context.CompactionStatus;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.observability.JaObservabilityOptions;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Micrometer Observation tracing facade for agent runs, turns, model calls, tools, suspensions,
 * and compactions with OpenTelemetry {@code gen_ai.*} semantic convention key-values.
 *
 * <p>Parent-child links are always set explicitly on each {@link Observation.Context}; this module
 * never opens scopes and never relies on {@code ThreadLocal} propagation, so observations remain
 * correct across virtual threads and asynchronous completion stages. Unbounded span attributes
 * ({@code gen_ai.usage.input_tokens}, {@code gen_ai.usage.output_tokens},
 * {@code gen_ai.tool.call.id}) are recorded exclusively as high-cardinality key-values so they
 * never enter low-cardinality Meter tags.
 *
 * <p>This class intentionally contains zero OpenTelemetry API imports so Micrometer-only
 * deployments work cleanly when {@code opentelemetry-api} is absent.
 *
 * @author kongweiguang
 */
public final class MicrometerAgentObservation {
    private static final Logger LOGGER = LoggerFactory.getLogger(MicrometerAgentObservation.class);

    /** Observation name for one executing run segment. */
    public static final String RUN = "ja.agent.run";
    /** Observation name for one model turn. */
    public static final String TURN = "ja.agent.turn";
    /** Observation name for one logical model request. */
    public static final String MODEL = "ja.agent.model";
    /** Observation name for one tool execution. */
    public static final String TOOL = "ja.agent.tool";
    /** Observation name for one approval request batch. */
    public static final String APPROVAL = "ja.agent.approval";
    /** Observation name for one unified suspension batch. */
    public static final String SUSPENSION = "ja.agent.suspension";
    /** Observation name for one context compaction attempt. */
    public static final String COMPACTION = "ja.agent.compaction";

    private final ObservationRegistry registry;
    private final LowCardinalityTags tags;
    private final boolean tracingEnabled;

    /** Creates an observation facade using the secure default options. */
    public MicrometerAgentObservation(ObservationRegistry registry) {
        this(registry, JaObservabilityOptions.defaults());
    }

    /**
     * Creates an observation facade. Missing, NOOP, or disabled registries simply leave the facade
     * inert so the runtime keeps executing normally. Registry usability is re-checked lazily because
     * a Micrometer registry reports itself as no-op while its handler list is still empty.
     */
    public MicrometerAgentObservation(
            ObservationRegistry registry,
            JaObservabilityOptions options) {
        JaObservabilityOptions effective =
                options == null ? JaObservabilityOptions.defaults() : options;
        this.tags = new LowCardinalityTags(effective);
        this.registry = registry;
        this.tracingEnabled =
                effective.tracingEnabled() && registry != null && registry != ObservationRegistry.NOOP;
    }

    /** Safely determines whether the registry is currently usable without propagating failures. */
    private boolean isActive() {
        if (!tracingEnabled || registry == null || registry == ObservationRegistry.NOOP) {
            return false;
        }
        try {
            return !registry.isNoop();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to inspect Ja observation registry", failure);
            return false;
        }
    }

    /** Returns whether tracing observations are currently enabled and backed by handlers. */
    public boolean enabled() {
        return isActive();
    }

    /** Opens a per-run observation session with no global registry calls until the run starts. */
    public RunObservation newRunObservation() {
        return new RunObservation();
    }

    /**
     * Creates and explicitly links an observation. Passing {@code null} as the parent explicitly
     * clears any thread-local parent so root segments never inherit unrelated caller context.
     */
    private Observation startObservation(
            String name,
            Observation parent,
            Map<String, String> lowCardinalityKeyValues,
            Map<String, String> highCardinalityKeyValues) {
        try {
            if (!isActive()) {
                return null;
            }
            Observation observation = Observation.createNotStarted(name, registry);
            if (observation == null || observation == Observation.NOOP || observation.isNoop()) {
                return null;
            }
            // Explicitly sets Observation.Context.setParentObservation, overriding any
            // thread-local lookup performed while constructing the observation.
            observation.parentObservation(parent);
            if (lowCardinalityKeyValues != null) {
                for (Map.Entry<String, String> entry : lowCardinalityKeyValues.entrySet()) {
                    observation.lowCardinalityKeyValue(entry.getKey(), entry.getValue());
                }
            }
            if (highCardinalityKeyValues != null) {
                for (Map.Entry<String, String> entry : highCardinalityKeyValues.entrySet()) {
                    observation.highCardinalityKeyValue(entry.getKey(), entry.getValue());
                }
            }
            observation.start();
            return observation;
        } catch (Throwable failure) {
            LOGGER.debug("Failed to start Ja observation {}", name, failure);
            return null;
        }
    }

    /** Stops an observation and optionally attaches a normalized low-cardinality outcome tag. */
    private void stopObservation(Observation observation, String outcome) {
        try {
            if (observation == null || observation == Observation.NOOP) {
                return;
            }
            if (outcome != null) {
                observation.lowCardinalityKeyValue("outcome", tags.outcome(outcome));
            }
            observation.stop();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to stop Ja observation", failure);
        }
    }

    /** Builds low-cardinality key-values for one model observation using OTel {@code gen_ai.*}. */
    private Map<String, String> modelKeyValues(
            String provider,
            String api,
            String model) {
        String normalizedProvider = tags.provider(provider);
        String normalizedApi = tags.api(api);
        String normalizedModel = tags.model(model);
        Map<String, String> values = new HashMap<>();
        values.put("provider", normalizedProvider);
        values.put("api", normalizedApi);
        values.put("model", normalizedModel);
        values.put(LowCardinalityTags.GEN_AI_SYSTEM, normalizedProvider);
        values.put(LowCardinalityTags.GEN_AI_REQUEST_MODEL, normalizedModel);
        values.put(LowCardinalityTags.GEN_AI_OPERATION_NAME, tags.operationName("chat"));
        return values;
    }

    /** Builds low-cardinality key-values for one tool observation using OTel {@code gen_ai.*}. */
    private Map<String, String> toolKeyValues(String toolName) {
        String normalizedTool = tags.tool(toolName);
        Map<String, String> values = new HashMap<>();
        values.put("tool", normalizedTool);
        values.put(LowCardinalityTags.GEN_AI_TOOL_NAME, normalizedTool);
        values.put(LowCardinalityTags.GEN_AI_OPERATION_NAME, tags.operationName("execute_tool"));
        return values;
    }

    /** Builds low-cardinality key-values for a root run observation segment. */
    private Map<String, String> runKeyValues() {
        Map<String, String> values = new HashMap<>();
        values.put(LowCardinalityTags.GEN_AI_OPERATION_NAME, tags.operationName("invoke_agent"));
        return values;
    }

    /**
     * Per-run observation state machine. One instance belongs to one logical run while events may
     * arrive on different virtual threads.
     *
     * @author kongweiguang
     */
    public final class RunObservation {
        private final Object lock = new Object();
        private Observation runObservation;
        private Observation previousSegment;
        private Observation turnObservation;
        private Integer activeTurnIndex;
        private Observation suspensionObservation;
        private Observation compactionObservation;
        private final Map<String, Observation> modelObservations = new HashMap<>();
        private final Map<String, Observation> toolObservations = new HashMap<>();

        /** Creation is internal to {@link MicrometerAgentObservation#newRunObservation()}. */
        private RunObservation() {
        }

        /** Starts the explicit root run segment with no implicit thread-local parent. */
        public void onRunStarted() {
            try {
                synchronized (lock) {
                    if (runObservation != null) {
                        return;
                    }
                    previousSegment = null;
                    runObservation = startObservation(RUN, null, runKeyValues(), null);
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to start Ja run observation", failure);
            }
        }

        /** Starts one child turn observation under the current run segment. */
        public void onTurnStarted(int turnIndex) {
            try {
                synchronized (lock) {
                    if (activeTurnIndex != null && activeTurnIndex == turnIndex) {
                        return;
                    }
                    if (turnObservation != null) {
                        stopObservation(turnObservation, null);
                    }
                    activeTurnIndex = turnIndex;
                    turnObservation = startObservation(TURN, runObservation, null, null);
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to start Ja turn observation", failure);
            }
        }

        /** Finishes the active turn observation with a low-cardinality outcome. */
        public void onTurnEnded(int turnIndex, String outcome) {
            try {
                synchronized (lock) {
                    if (activeTurnIndex == null || activeTurnIndex != turnIndex) {
                        return;
                    }
                    stopObservation(turnObservation, outcome);
                    turnObservation = null;
                    activeTurnIndex = null;
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to finish Ja turn observation", failure);
            }
        }

        /** Starts one model observation as a child of the active turn (or run fallback). */
        public void onModelStarted(
                String key,
                String provider,
                String api,
                String model) {
            try {
                synchronized (lock) {
                    if (key == null) {
                        return;
                    }
                    Observation previous = modelObservations.remove(key);
                    if (previous != null) {
                        stopObservation(previous, null);
                    }
                    Observation parent = turnObservation != null ? turnObservation : runObservation;
                    Observation observation = startObservation(
                            MODEL, parent, modelKeyValues(provider, api, model), null);
                    if (observation != null) {
                        modelObservations.put(key, observation);
                    }
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to start Ja model observation", failure);
            }
        }

        /** Stops a model observation with its low-cardinality outcome. */
        public void onModelEnded(String key, String outcome) {
            onModelEnded(key, outcome, null, null);
        }

        /**
         * Stops a model observation attaching normalized finish reason as low-cardinality and token
         * usage strictly as high-cardinality (span-only) key-values.
         */
        public void onModelEnded(String key, String outcome, String stopReason, Usage usage) {
            try {
                synchronized (lock) {
                    if (key == null) {
                        return;
                    }
                    Observation observation = modelObservations.remove(key);
                    if (observation == null || observation == Observation.NOOP) {
                        return;
                    }
                    if (stopReason != null && !stopReason.isBlank()) {
                        observation.lowCardinalityKeyValue(
                                LowCardinalityTags.GEN_AI_RESPONSE_FINISH_REASONS,
                                tags.finishReason(stopReason));
                    }
                    if (usage != null) {
                        if (usage.inputTokens() > 0L) {
                            observation.highCardinalityKeyValue(
                                    LowCardinalityTags.GEN_AI_USAGE_INPUT_TOKENS,
                                    Long.toString(usage.inputTokens()));
                        }
                        if (usage.outputTokens() > 0L) {
                            observation.highCardinalityKeyValue(
                                    LowCardinalityTags.GEN_AI_USAGE_OUTPUT_TOKENS,
                                    Long.toString(usage.outputTokens()));
                        }
                    }
                    stopObservation(observation, outcome);
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to finish Ja model observation", failure);
            }
        }

        /** Starts one tool observation as a child of the active turn (or run fallback). */
        public void onToolStarted(String toolCallId, String toolName) {
            try {
                synchronized (lock) {
                    if (toolCallId == null || toolObservations.containsKey(toolCallId)) {
                        return;
                    }
                    Observation parent = turnObservation != null ? turnObservation : runObservation;
                    Map<String, String> highCardinality = new HashMap<>();
                    if (!toolCallId.isBlank()) {
                        highCardinality.put(LowCardinalityTags.GEN_AI_TOOL_CALL_ID, toolCallId);
                    }
                    Observation observation = startObservation(
                            TOOL, parent, toolKeyValues(toolName), highCardinality);
                    if (observation != null) {
                        toolObservations.put(toolCallId, observation);
                    }
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to start Ja tool observation", failure);
            }
        }

        /** Stops a tool observation with its low-cardinality outcome. */
        public void onToolEnded(String toolCallId, String outcome) {
            try {
                synchronized (lock) {
                    if (toolCallId == null) {
                        return;
                    }
                    stopObservation(toolObservations.remove(toolCallId), outcome);
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to finish Ja tool observation", failure);
            }
        }

        /** Starts a suspension observation using the approval observation name for legacy callers. */
        public void onApprovalRequested() {
            onSuspensionOpened(APPROVAL, "approval");
        }

        /** Starts a unified suspension observation replacing any prior open suspension span. */
        public void onSuspensionOpened(String kind) {
            onSuspensionOpened(SUSPENSION, kind);
        }

        /** Starts a suspension observation with a bounded low-cardinality kind attribute. */
        private void onSuspensionOpened(String observationName, String kind) {
            try {
                synchronized (lock) {
                    if (suspensionObservation != null) {
                        stopObservation(suspensionObservation, null);
                    }
                    Observation parent = turnObservation != null ? turnObservation : runObservation;
                    Map<String, String> values = new HashMap<>();
                    values.put("kind", kind == null || kind.isBlank() ? LowCardinalityTags.OTHER : kind);
                    suspensionObservation =
                            startObservation(observationName, parent, values, null);
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to start Ja suspension observation", failure);
            }
        }

        /** Starts a compaction observation under the active turn (or run fallback). */
        public void onCompactionStarted(String trigger) {
            try {
                synchronized (lock) {
                    if (compactionObservation != null) {
                        stopObservation(compactionObservation, null);
                    }
                    Observation parent = turnObservation != null ? turnObservation : runObservation;
                    Map<String, String> values = new HashMap<>();
                    values.put("trigger", tags.compactionTrigger(trigger));
                    values.put(
                            LowCardinalityTags.GEN_AI_OPERATION_NAME,
                            tags.operationName("compaction"));
                    compactionObservation = startObservation(COMPACTION, parent, values, null);
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to start Ja compaction observation", failure);
            }
        }

        /**
         * Closes the active compaction observation across all four statuses ({@code APPLIED},
         * {@code SKIPPED}, {@code FAILED}, {@code CANCELLED}) with bounded trigger, strategy,
         * outcome, and optional bounded skip reason.
         */
        public void onCompactionEnded(
                String trigger,
                String strategy,
                CompactionStatus status,
                String reason) {
            try {
                synchronized (lock) {
                    Observation observation = compactionObservation;
                    compactionObservation = null;
                    if (observation == null || observation == Observation.NOOP) {
                        return;
                    }
                    observation.lowCardinalityKeyValue("trigger", tags.compactionTrigger(trigger));
                    observation.lowCardinalityKeyValue(
                            "strategy", tags.compactionStrategy(strategy));
                    observation.lowCardinalityKeyValue("outcome", tags.compactionStatus(status));
                    if (status == CompactionStatus.SKIPPED && reason != null && !reason.isBlank()) {
                        observation.lowCardinalityKeyValue(
                                "reason", tags.compactionSkipReason(reason));
                    }
                    observation.stop();
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to finish Ja compaction observation", failure);
            }
        }

        /**
         * Closes the active compaction observation with a string outcome and optional recoverability
         * flag. Preserves all four compaction outcome states instead of collapsing unknown states.
         */
        public void onCompactionEnded(
                String trigger, String strategy, String outcome, Boolean recoverable) {
            try {
                synchronized (lock) {
                    Observation observation = compactionObservation;
                    compactionObservation = null;
                    if (observation == null || observation == Observation.NOOP) {
                        return;
                    }
                    String normalizedOutcome = switch (outcome == null ? "" : outcome.toLowerCase(java.util.Locale.ROOT)) {
                        case "applied" -> "applied";
                        case "skipped" -> "skipped";
                        case "failed" -> "failed";
                        case "cancelled", "canceled" -> "cancelled";
                        default -> LowCardinalityTags.OTHER;
                    };
                    observation.lowCardinalityKeyValue("trigger", tags.compactionTrigger(trigger));
                    observation.lowCardinalityKeyValue(
                            "strategy", tags.compactionStrategy(strategy));
                    observation.lowCardinalityKeyValue("outcome", normalizedOutcome);
                    if (recoverable != null) {
                        observation.lowCardinalityKeyValue(
                                "recoverable", Boolean.toString(recoverable));
                    }
                    observation.stop();
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to finish Ja compaction observation", failure);
            }
        }

        /**
         * Stops every active observation belonging to this segment on suspension and remembers the
         * stopped run segment as the parent for the resumed segment.
         */
        public void onSuspended() {
            try {
                synchronized (lock) {
                    stopOpenChildren(null);
                    if (runObservation != null) {
                        stopObservation(runObservation, null);
                        previousSegment = runObservation;
                        runObservation = null;
                    }
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to suspend Ja run observation", failure);
            }
        }

        /**
         * Opens a fresh run segment explicitly linked to the stopped pre-suspension segment and
         * reopens a turn span when a turn was logically in progress at suspension time.
         */
        public void onResumed() {
            try {
                synchronized (lock) {
                    if (runObservation != null) {
                        return;
                    }
                    Observation parent = previousSegment;
                    previousSegment = null;
                    runObservation = startObservation(RUN, parent, runKeyValues(), null);
                    if (activeTurnIndex != null) {
                        turnObservation = startObservation(TURN, runObservation, null, null);
                    }
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to resume Ja run observation", failure);
            }
        }

        /** Stops all remaining observations and attaches the terminal outcome to open spans. */
        public void onTerminal(String outcome) {
            try {
                synchronized (lock) {
                    stopOpenChildren(outcome);
                    if (turnObservation != null) {
                        stopObservation(turnObservation, outcome);
                        turnObservation = null;
                    }
                    activeTurnIndex = null;
                    stopObservation(runObservation, outcome);
                    runObservation = null;
                    previousSegment = null;
                    modelObservations.clear();
                    toolObservations.clear();
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to finish Ja run observation", failure);
            }
        }

        /** Stops and clears all open model, tool, suspension, compaction, and turn child observations. */
        private void stopOpenChildren(String outcome) {
            if (compactionObservation != null) {
                stopObservation(compactionObservation, outcome);
                compactionObservation = null;
            }
            if (suspensionObservation != null) {
                stopObservation(suspensionObservation, outcome);
                suspensionObservation = null;
            }
            if (!modelObservations.isEmpty()) {
                for (Observation observation : new ArrayList<>(modelObservations.values())) {
                    stopObservation(observation, outcome);
                }
                modelObservations.clear();
            }
            if (!toolObservations.isEmpty()) {
                for (Observation observation : new ArrayList<>(toolObservations.values())) {
                    stopObservation(observation, outcome);
                }
                toolObservations.clear();
            }
            if (turnObservation != null) {
                stopObservation(turnObservation, outcome);
                turnObservation = null;
            }
        }
    }
}
