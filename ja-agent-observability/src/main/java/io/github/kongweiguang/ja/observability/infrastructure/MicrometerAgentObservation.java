/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability.infrastructure;

import io.github.kongweiguang.ja.observability.JaObservabilityOptions;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Micrometer Observation tracing facade for agent runs, turns, model calls, tools, and approvals.
 *
 * <p>Parent-child links are always set explicitly on each {@link Observation.Context}; this module
 * never opens scopes and never relies on {@code ThreadLocal} propagation, so observations remain
 * correct across virtual threads and asynchronous completion stages. Active segment observations
 * are stopped on suspension and a fresh segment linked to the prior segment is opened on resume.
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
            Map<String, String> lowCardinalityKeyValues) {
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

    /** Builds a small immutable key-value map for one model observation. */
    private Map<String, String> modelKeyValues(
            String provider,
            String api,
            String model) {
        Map<String, String> values = new HashMap<>();
        values.put("provider", tags.provider(provider));
        values.put("api", tags.api(api));
        values.put("model", tags.model(model));
        return values;
    }

    /** Builds a one-entry key-value map for one tool observation. */
    private Map<String, String> toolKeyValues(String toolName) {
        Map<String, String> values = new HashMap<>();
        values.put("tool", tags.tool(toolName));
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
        private Observation approvalObservation;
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
                    runObservation = startObservation(RUN, null, null);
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
                    turnObservation = startObservation(TURN, runObservation, null);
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
                    Observation observation =
                            startObservation(MODEL, parent, modelKeyValues(provider, api, model));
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
            try {
                synchronized (lock) {
                    if (key == null) {
                        return;
                    }
                    stopObservation(modelObservations.remove(key), outcome);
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
                    Observation observation =
                            startObservation(TOOL, parent, toolKeyValues(toolName));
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

        /** Starts an approval observation, replacing any previous open approval span. */
        public void onApprovalRequested() {
            try {
                synchronized (lock) {
                    if (approvalObservation != null) {
                        stopObservation(approvalObservation, null);
                    }
                    Observation parent = turnObservation != null ? turnObservation : runObservation;
                    approvalObservation = startObservation(APPROVAL, parent, null);
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to start Ja approval observation", failure);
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
                    compactionObservation = startObservation(COMPACTION, parent, values);
                }
            } catch (Throwable failure) {
                LOGGER.debug("Failed to start Ja compaction observation", failure);
            }
        }

        /**
         * Closes the active compaction observation with bounded trigger, strategy, outcome, and
         * optional recoverability attributes. Standalone completion events without a start are
         * ignored safely.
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
                    observation.lowCardinalityKeyValue("trigger", tags.compactionTrigger(trigger));
                    observation.lowCardinalityKeyValue(
                            "strategy", tags.compactionStrategy(strategy));
                    observation.lowCardinalityKeyValue(
                            "outcome", "failed".equals(outcome) ? "failed" : "applied");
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
                    runObservation = startObservation(RUN, parent, null);
                    if (activeTurnIndex != null) {
                        turnObservation = startObservation(TURN, runObservation, null);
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

        /** Stops and clears all open model, tool, approval, compaction, and turn child observations. */
        private void stopOpenChildren(String outcome) {
            if (compactionObservation != null) {
                stopObservation(compactionObservation, outcome);
                compactionObservation = null;
            }
            if (approvalObservation != null) {
                stopObservation(approvalObservation, outcome);
                approvalObservation = null;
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
