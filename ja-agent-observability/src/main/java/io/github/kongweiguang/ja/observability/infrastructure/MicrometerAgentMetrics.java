/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability.infrastructure;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.observability.JaObservabilityOptions;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns Ja Micrometer metrics (runs, turns, models, tools, approvals, compactions, context usage,
 * structured output corrections, sub-runs) and the atomic active/waiting run gauges.
 *
 * <p>Every registry interaction is guarded so a broken exporter or meter registry can never throw
 * into the agent runtime. Metric tags are always restricted to {@link LowCardinalityTags}; raw
 * identities, payloads, exception messages, and arbitrary tool names never reach the registry.
 *
 * @author kongweiguang
 */
public final class MicrometerAgentMetrics {
    private static final Logger LOGGER = LoggerFactory.getLogger(MicrometerAgentMetrics.class);

    /** Counter of terminal runs tagged by outcome. */
    public static final String RUN = "ja.agent.run";
    /** Timer of active run execution excluding approval wait time. */
    public static final String RUN_DURATION = "ja.agent.run.duration";
    /** Gauge of actively executing runs. */
    public static final String RUN_ACTIVE = "ja.agent.run.active";
    /** Gauge of runs waiting for approval. */
    public static final String RUN_WAITING = "ja.agent.run.waiting";
    /** Counter of completed turns tagged by outcome. */
    public static final String TURN = "ja.agent.turn";
    /** Timer of turn execution tagged by outcome. */
    public static final String TURN_DURATION = "ja.agent.turn.duration";
    /** Counter of logical model calls tagged by provider, api, and outcome. */
    public static final String MODEL_CALL = "ja.agent.model.call";
    /** Timer of logical model calls tagged by provider, api, and outcome. */
    public static final String MODEL_DURATION = "ja.agent.model.duration";
    /** Counter of token usage by provider and kind. */
    public static final String MODEL_TOKENS = "ja.agent.model.tokens";
    /** Counter of tool calls tagged by allowlisted tool and outcome. */
    public static final String TOOL_CALL = "ja.agent.tool.call";
    /** Timer of tool calls tagged by allowlisted tool and outcome. */
    public static final String TOOL_DURATION = "ja.agent.tool.duration";
    /** Counter of approval requests tagged by allowlisted tool. */
    public static final String APPROVAL_REQUESTED = "ja.agent.approval.requested";
    /** Counter of resolved approvals tagged by decision. */
    public static final String APPROVAL_RESOLVED = "ja.agent.approval.resolved";
    /** Timer of approval waiting time tagged by decision. */
    public static final String APPROVAL_WAIT_DURATION = "ja.agent.approval.wait.duration";
    /** Counter of structured-output correction attempts. */
    public static final String OUTPUT_CORRECTION = "ja.agent.output.correction";
    /** Counter of delegated child-run outcomes. */
    public static final String SUBRUN = "ja.agent.subrun";
    /** Counter of context compaction outcomes tagged by trigger, strategy, and outcome. */
    public static final String COMPACTIONS_TOTAL = "ja.agent.compactions.total";
    /** Counter of net input tokens saved by applied compactions. */
    public static final String COMPACTIONS_TOKENS_SAVED = "ja.agent.compactions.tokens.saved";
    /** Timer of context compaction wall-clock duration when reported in compaction details. */
    public static final String COMPACTIONS_DURATION = "ja.agent.compactions.duration";
    /** Dedicated counter of summary-generation tokens, kept separate from model turn billing. */
    public static final String COMPACTIONS_SUMMARY_TOKENS = "ja.agent.compactions.summary.tokens";
    /** Distribution summary of observed context-window utilization ratios by estimate source. */
    public static final String CONTEXT_UTILIZATION = "ja.agent.context.utilization";

    private final MeterRegistry registry;
    private final LowCardinalityTags tags;
    private final boolean metricsEnabled;
    private final boolean histogramEnabled;
    private final AtomicLong activeRuns = new AtomicLong();
    private final AtomicLong waitingRuns = new AtomicLong();

    /** Creates the metric facade using the secure default options. */
    public MicrometerAgentMetrics(MeterRegistry registry) {
        this(registry, JaObservabilityOptions.defaults());
    }

    /**
     * Creates the metric facade and eagerly registers the two untagged gauges when metrics are
     * enabled. Registration failures are isolated per gauge so a partial registry still works.
     */
    public MicrometerAgentMetrics(MeterRegistry registry, JaObservabilityOptions options) {
        JaObservabilityOptions effective =
                options == null ? JaObservabilityOptions.defaults() : options;
        this.registry = registry;
        this.tags = new LowCardinalityTags(effective);
        this.metricsEnabled = effective.metricsEnabled() && registry != null;
        this.histogramEnabled = effective.histogramEnabled();
        if (metricsEnabled) {
            registerGauge(RUN_ACTIVE, activeRuns);
            registerGauge(RUN_WAITING, waitingRuns);
        }
    }

    /** Registers one untagged gauge backed by an atomic state holder. */
    private void registerGauge(String name, AtomicLong state) {
        try {
            Gauge.builder(name, state, AtomicLong::doubleValue)
                    .strongReference(true)
                    .description(name)
                    .register(registry);
        } catch (Throwable failure) {
            LOGGER.debug("Failed to register Ja observability gauge {}", name, failure);
        }
    }

    /** Increments the active run gauge after an INIT -> ACTIVE transition. */
    public void activateRun() {
        increment(activeRuns);
    }

    /** Decrements the active run gauge after an ACTIVE -> WAITING transition. */
    public void suspendRun() {
        decrement(activeRuns);
        increment(waitingRuns);
    }

    /** Moves a run from waiting back to active after WAITING -> ACTIVE. */
    public void resumeRun() {
        decrement(waitingRuns);
        increment(activeRuns);
    }

    /** Releases an active run slot exactly once at terminal state. */
    public void completeActiveRun() {
        decrement(activeRuns);
    }

    /** Releases a waiting run slot exactly once at terminal state. */
    public void completeWaitingRun() {
        decrement(waitingRuns);
    }

    /** Returns the current non-negative active run count. */
    public long activeRuns() {
        return activeRuns.get();
    }

    /** Returns the current non-negative waiting run count. */
    public long waitingRuns() {
        return waitingRuns.get();
    }

    /**
     * Seeds the waiting gauge from a durable restart snapshot so recovered approvals are visible
     * without creating synthetic RunStarted/RunSuspended transitions. Negative counts clamp to zero.
     */
    public void initializeWaitingRuns(long count) {
        waitingRuns.set(Math.max(0L, count));
    }

    /** Records a terminal run outcome and its active execution duration. */
    public void recordRun(String outcome, Duration duration) {
        try {
            if (!metricsEnabled) {
                return;
            }
            String normalizedOutcome = tags.outcome(outcome);
            Counter.builder(RUN)
                    .tag("outcome", normalizedOutcome)
                    .description("Terminal agent runs by outcome")
                    .register(registry)
                    .increment();
            timerBuilder(RUN_DURATION)
                    .tag("outcome", normalizedOutcome)
                    .description("Active agent run execution time excluding approval waits")
                    .register(registry)
                    .record(nonNegative(duration));
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja run metrics", failure);
        }
    }

    /** Records one completed turn, its outcome, and active execution duration. */
    public void recordTurn(String outcome, Duration duration) {
        try {
            if (!metricsEnabled) {
                return;
            }
            String normalizedOutcome = tags.outcome(outcome);
            Counter.builder(TURN)
                    .tag("outcome", normalizedOutcome)
                    .description("Completed agent turns by outcome")
                    .register(registry)
                    .increment();
            timerBuilder(TURN_DURATION)
                    .tag("outcome", normalizedOutcome)
                    .description("Agent turn execution time")
                    .register(registry)
                    .record(nonNegative(duration));
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja turn metrics", failure);
        }
    }

    /**
     * Records one logical model request with its duration and six independent token dimensions.
     *
     * <p>Usage subsets (reasoning and cache tokens) are never added into total tokens; the
     * provider-reported {@code totalTokens} value is emitted as its own counter and zero fields are
     * skipped entirely.
     */
    public void recordModelCall(
            String provider,
            String api,
            String outcome,
            Duration duration,
            Usage usage) {
        try {
            if (!metricsEnabled) {
                return;
            }
            String normalizedProvider = tags.provider(provider);
            String normalizedApi = tags.api(api);
            String normalizedOutcome = tags.outcome(outcome);
            Counter.builder(MODEL_CALL)
                    .tags(
                            "provider",
                            normalizedProvider,
                            "api",
                            normalizedApi,
                            "outcome",
                            normalizedOutcome)
                    .description("Logical model calls by provider, api, and outcome")
                    .register(registry)
                    .increment();
            timerBuilder(MODEL_DURATION)
                    .tags(
                            "provider",
                            normalizedProvider,
                            "api",
                            normalizedApi,
                            "outcome",
                            normalizedOutcome)
                    .description("Logical model call duration")
                    .register(registry)
                    .record(nonNegative(duration));
            if (usage != null) {
                recordToken(normalizedProvider, "input", usage.inputTokens());
                recordToken(normalizedProvider, "output", usage.outputTokens());
                recordToken(normalizedProvider, "cache_read", usage.cacheReadTokens());
                recordToken(normalizedProvider, "cache_write", usage.cacheWriteTokens());
                recordToken(normalizedProvider, "reasoning", usage.reasoningTokens());
                recordToken(normalizedProvider, "total", usage.totalTokens());
            }
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja model metrics", failure);
        }
    }

    /** Records one non-zero token dimension for a normalized provider. */
    private void recordToken(String provider, String kind, long amount) {
        if (amount <= 0L) {
            return;
        }
        try {
            Counter.builder(MODEL_TOKENS)
                    .tags("provider", provider, "kind", kind)
                    .description("Model tokens by provider and usage kind")
                    .register(registry)
                    .increment((double) amount);
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja token metric", failure);
        }
    }

    /** Records one completed tool call with normalized tool name, outcome, and duration. */
    public void recordToolCall(String toolName, String outcome, Duration duration) {
        try {
            if (!metricsEnabled) {
                return;
            }
            String normalizedTool = tags.tool(toolName);
            String normalizedOutcome = tags.outcome(outcome);
            Counter.builder(TOOL_CALL)
                    .tags("tool", normalizedTool, "outcome", normalizedOutcome)
                    .description("Tool calls by allowlisted tool and outcome")
                    .register(registry)
                    .increment();
            timerBuilder(TOOL_DURATION)
                    .tags("tool", normalizedTool, "outcome", normalizedOutcome)
                    .description("Tool call duration")
                    .register(registry)
                    .record(nonNegative(duration));
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja tool metrics", failure);
        }
    }

    /** Records one approval request against its allowlisted tool tag. */
    public void recordApprovalRequested(String toolName) {
        try {
            if (!metricsEnabled) {
                return;
            }
            Counter.builder(APPROVAL_REQUESTED)
                    .tag("tool", tags.tool(toolName))
                    .description("Approval requests by allowlisted tool")
                    .register(registry)
                    .increment();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja approval request metrics", failure);
        }
    }

    /** Records one resolved approval with its normalized decision and waiting duration. */
    public void recordApprovalResolved(String decision, Duration waitDuration) {
        try {
            if (!metricsEnabled) {
                return;
            }
            String normalizedDecision = tags.decision(decision);
            Counter.builder(APPROVAL_RESOLVED)
                    .tag("decision", normalizedDecision)
                    .description("Resolved approvals by decision")
                    .register(registry)
                    .increment();
            timerBuilder(APPROVAL_WAIT_DURATION)
                    .tag("decision", normalizedDecision)
                    .description("Approval wait duration by decision")
                    .register(registry)
                    .record(nonNegative(waitDuration));
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja approval resolution metrics", failure);
        }
    }

    /** Records one resolved approval view using its low-cardinality decision mapping. */
    public void recordApprovalResolved(ApprovalView view, Duration waitDuration) {
        recordApprovalResolved(tags.decision(view), waitDuration);
    }

    /** Records one structured-output correction request by normalized strategy and reason bucket. */
    public void recordOutputCorrection(String strategy, String reason) {
        try {
            if (!metricsEnabled) {
                return;
            }
            Counter.builder(OUTPUT_CORRECTION)
                    .tags(
                            "strategy",
                            tags.strategy(strategy),
                            "reason",
                            tags.reason(reason))
                    .description("Structured output corrections by strategy and reason bucket")
                    .register(registry)
                    .increment();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja output correction metrics", failure);
        }
    }

    /** Records one delegated child-run terminal outcome. */
    public void recordSubRun(String outcome) {
        try {
            if (!metricsEnabled) {
                return;
            }
            Counter.builder(SUBRUN)
                    .tag("outcome", tags.outcome(outcome))
                    .description("Delegated child runs by outcome")
                    .register(registry)
                    .increment();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja subrun metrics", failure);
        }
    }

    /**
     * Records one committed compaction boundary without mixing summary-generation tokens into the
     * main {@link #MODEL_TOKENS} billing series.
     *
     * <p>A {@code null} duration skips the latency timer so legacy boundaries without extended
     * details do not skew duration statistics with synthetic zero-millisecond samples.
     */
    public void recordCompactionApplied(
            String trigger,
            String strategy,
            long tokensBefore,
            long tokensAfter,
            Duration duration,
            Usage summaryUsage) {
        try {
            if (!metricsEnabled) {
                return;
            }
            String normalizedTrigger = tags.compactionTrigger(trigger);
            String normalizedStrategy = tags.compactionStrategy(strategy);
            Counter.builder(COMPACTIONS_TOTAL)
                    .tags(
                            "trigger",
                            normalizedTrigger,
                            "strategy",
                            normalizedStrategy,
                            "outcome",
                            "applied")
                    .description("Context compaction attempts by trigger, strategy, and outcome")
                    .register(registry)
                    .increment();
            long saved = Math.max(0L, tokensBefore - tokensAfter);
            Counter.builder(COMPACTIONS_TOKENS_SAVED)
                    .tags("trigger", normalizedTrigger, "strategy", normalizedStrategy)
                    .description("Estimated tokens saved by applied context compactions")
                    .register(registry)
                    .increment((double) saved);
            if (duration != null) {
                timerBuilder(COMPACTIONS_DURATION)
                        .tags("trigger", normalizedTrigger, "strategy", normalizedStrategy)
                        .description("Context compaction duration")
                        .register(registry)
                        .record(nonNegative(duration));
            }
            if (summaryUsage != null) {
                recordCompactionSummaryToken(
                        normalizedTrigger, normalizedStrategy, "input", summaryUsage.inputTokens());
                recordCompactionSummaryToken(
                        normalizedTrigger, normalizedStrategy, "output", summaryUsage.outputTokens());
                recordCompactionSummaryToken(
                        normalizedTrigger,
                        normalizedStrategy,
                        "cache_read",
                        summaryUsage.cacheReadTokens());
                recordCompactionSummaryToken(
                        normalizedTrigger,
                        normalizedStrategy,
                        "cache_write",
                        summaryUsage.cacheWriteTokens());
                recordCompactionSummaryToken(
                        normalizedTrigger,
                        normalizedStrategy,
                        "reasoning",
                        summaryUsage.reasoningTokens());
                recordCompactionSummaryToken(
                        normalizedTrigger, normalizedStrategy, "total", summaryUsage.totalTokens());
            }
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja compaction applied metrics", failure);
        }
    }

    /** Records one failed compaction attempt under the bounded compaction counter. */
    public void recordCompactionFailed(String trigger, String strategy) {
        try {
            if (!metricsEnabled) {
                return;
            }
            Counter.builder(COMPACTIONS_TOTAL)
                    .tags(
                            "trigger",
                            tags.compactionTrigger(trigger),
                            "strategy",
                            tags.compactionStrategy(strategy),
                            "outcome",
                            "failed")
                    .description("Context compaction attempts by trigger, strategy, and outcome")
                    .register(registry)
                    .increment();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja compaction failure metrics", failure);
        }
    }

    /** Records one context utilization ratio sample grouped by estimate provenance. */
    public void recordContextUsage(String source, double utilizationRatio) {
        try {
            if (!metricsEnabled || !Double.isFinite(utilizationRatio) || utilizationRatio < 0.0) {
                return;
            }
            DistributionSummary.builder(CONTEXT_UTILIZATION)
                    .tag("source", tags.estimateSource(source))
                    .description("Context input token utilization ratio by estimate source")
                    .register(registry)
                    .record(utilizationRatio);
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja context usage metrics", failure);
        }
    }

    /** Records one non-zero compaction summary token dimension separately from turn model usage. */
    private void recordCompactionSummaryToken(
            String trigger, String strategy, String kind, long amount) {
        if (amount <= 0L) {
            return;
        }
        try {
            Counter.builder(COMPACTIONS_SUMMARY_TOKENS)
                    .tags("trigger", trigger, "strategy", strategy, "kind", kind)
                    .description("Tokens consumed by compaction summarization")
                    .register(registry)
                    .increment((double) amount);
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja compaction summary token metric", failure);
        }
    }

    /** Builds a timer builder and applies histogram publishing when configured. */
    private Timer.Builder timerBuilder(String name) {
        Timer.Builder builder = Timer.builder(name);
        if (histogramEnabled) {
            builder.publishPercentileHistogram();
        }
        return builder;
    }

    /** Clamps null or negative durations to zero so Micrometer never rejects a sample. */
    private static Duration nonNegative(Duration duration) {
        if (duration == null || duration.isNegative()) {
            return Duration.ZERO;
        }
        return duration;
    }

    /** Saturating increment so an overflow or duplicate event can never corrupt gauge display. */
    private static void increment(AtomicLong value) {
        value.updateAndGet(current -> current == Long.MAX_VALUE ? current : current + 1L);
    }

    /** Saturating decrement so late or duplicate callbacks never produce a negative gauge. */
    private static void decrement(AtomicLong value) {
        value.updateAndGet(current -> current > 0L ? current - 1L : 0L);
    }

    /** Returns a lowercase snapshot useful for assertions and diagnostics. */
    public String normalizedProvider(String provider) {
        return tags.provider(provider).toLowerCase(Locale.ROOT);
    }
}
