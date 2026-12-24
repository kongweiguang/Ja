/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.observability.micrometer;

import io.github.kongweiguang.ja.agent.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionKind;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.agent.observability.JaObservabilityOptions;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns Ja Micrometer metrics (runs, turns, models, tools, suspensions/approvals, compactions,
 * context usage, draft resets, budget cost attribution, loop guard interventions, unknown tool
 * outcomes, structured output corrections, sub-runs) and the atomic active/waiting run gauges.
 *
 * <p>Every registry interaction is guarded so a broken exporter or meter registry can never throw
 * into the agent runtime. Metric tags are always restricted to {@link LowCardinalityTags}; raw
 * identities ({@code sessionId}, {@code runId}, {@code toolCallId}, {@code contractId}), payloads,
 * exception messages, and arbitrary tool names never reach the registry.
 *
 * @author kongweiguang
 */
public final class MicrometerAgentMetrics implements OperationalMetrics {
    private static final Logger LOGGER = LoggerFactory.getLogger(MicrometerAgentMetrics.class);

    /** Counter of terminal runs tagged by outcome. */
    public static final String RUN = "ja.agent.run";
    /** Timer of active run execution excluding suspension wait time. */
    public static final String RUN_DURATION = "ja.agent.run.duration";
    /** Gauge of actively executing runs. */
    public static final String RUN_ACTIVE = "ja.agent.run.active";
    /** Gauge of runs waiting on a suspension batch. */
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
    /** Counter of draft resets emitted before retrying a superseded model attempt. */
    public static final String DRAFT_RESET = "ja.agent.draft.reset";
    /** Counter of tool calls tagged by allowlisted tool and outcome. */
    public static final String TOOL_CALL = "ja.agent.tool.call";
    /** Timer of tool calls tagged by allowlisted tool and outcome. */
    public static final String TOOL_DURATION = "ja.agent.tool.duration";
    /** Counter of tool calls entering {@code OUTCOME_UNKNOWN}, tagged by allowlisted tool. */
    public static final String TOOL_OUTCOME_UNKNOWN = "ja.agent.tool.outcome.unknown";
    /** Counter of resolved unknown tool outcomes tagged by disposition. */
    public static final String TOOL_OUTCOME_RESOLVED = "ja.agent.tool.outcome.resolved";
    /** Counter of approval requests tagged by allowlisted tool. */
    public static final String APPROVAL_REQUESTED = "ja.agent.approval.requested";
    /** Counter of resolved approvals tagged by decision. */
    public static final String APPROVAL_RESOLVED = "ja.agent.approval.resolved";
    /** Timer of approval waiting time tagged by decision. */
    public static final String APPROVAL_WAIT_DURATION = "ja.agent.approval.wait.duration";
    /** Counter of opened suspension items tagged by suspension kind. */
    public static final String SUSPENSION_OPENED = "ja.agent.suspension.opened";
    /** Counter of resolved suspension items tagged by kind and decision. */
    public static final String SUSPENSION_RESOLVED = "ja.agent.suspension.resolved";
    /** Timer of suspension item wait time tagged by kind and decision. */
    public static final String SUSPENSION_WAIT_DURATION = "ja.agent.suspension.wait.duration";
    /** Counter of budget update events tagged by whether unknown usage was observed. */
    public static final String BUDGET_UPDATED = "ja.agent.budget.updated";
    /** Counter of incremental estimated monetary cost in major units, tagged by currency. */
    public static final String BUDGET_COST = "ja.agent.budget.cost";
    /** Counter of {@code LoopGuard} interventions tagged by bounded action. */
    public static final String LOOP_GUARD_TRIGGERED = "ja.agent.loop_guard.triggered";
    /** Counter of structured-output correction attempts. */
    public static final String OUTPUT_CORRECTION = "ja.agent.output.correction";
    /** Counter of delegated child-run outcomes. */
    public static final String SUBRUN = "ja.agent.subrun";
    /** Counter of context compaction outcomes tagged by trigger, strategy, and outcome. */
    public static final String COMPACTIONS_TOTAL = "ja.agent.compactions.total";
    /** Counter of net input tokens saved by applied compactions. */
    public static final String COMPACTIONS_TOKENS_SAVED = "ja.agent.compactions.tokens.saved";
    /** Timer of context compaction wall-clock duration across all compaction statuses. */
    public static final String COMPACTIONS_DURATION = "ja.agent.compactions.duration";
    /** Dedicated counter of summary-generation tokens, kept separate from model turn billing. */
    public static final String COMPACTIONS_SUMMARY_TOKENS = "ja.agent.compactions.summary.tokens";
    /** Distribution summary of observed context-window utilization ratios by estimate source. */
    public static final String CONTEXT_UTILIZATION = "ja.agent.context.utilization";
    /** Counter of failed execution lease renewal attempts. */
    public static final String LEASE_RENEW_FAILURES = "ja.agent.lease.renew.failures";
    /** Timer of run recovery scan passes. */
    public static final String RECOVERY_SCAN_DURATION = "ja.agent.recovery.scan.duration";
    /** Gauge of recovery candidates skipped during the most recent scan. */
    public static final String RECOVERY_BACKLOG = "ja.agent.recovery.backlog";
    /** Timer of run admission wait duration tagged by bounded outcome. */
    public static final String ADMISSION_WAIT = "ja.agent.admission.wait";
    /** Gauge of active SSE event subscriptions. */
    public static final String SSE_SUBSCRIPTIONS_ACTIVE = "ja.agent.sse.subscriptions.active";
    /** Gauge of active MCP client sessions. */
    public static final String MCP_SESSIONS_ACTIVE = "ja.agent.mcp.sessions.active";
    /** Gauge of active sandbox containers. */
    public static final String SANDBOX_CONTAINERS_ACTIVE = "ja.agent.sandbox.containers.active";

    private final MeterRegistry registry;
    private final LowCardinalityTags tags;
    private final boolean metricsEnabled;
    private final boolean histogramEnabled;
    private final AtomicLong activeRuns = new AtomicLong();
    private final AtomicLong waitingRuns = new AtomicLong();
    private final GaugeState recoveryBacklog = new GaugeState();
    private final GaugeState activeSseSubscriptions = new GaugeState();
    private final GaugeState activeMcpSessions = new GaugeState();
    private final GaugeState activeSandboxContainers = new GaugeState();

    /** Creates the metric facade using the secure default options. */
    public MicrometerAgentMetrics(MeterRegistry registry) {
        this(registry, JaObservabilityOptions.defaults());
    }

    /**
     * Creates the metric facade and eagerly registers the untagged runtime and operational gauges
     * when metrics are enabled. Registration failures are isolated per gauge so a partial registry
     * still works.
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
            registerGauge(
                    RECOVERY_BACKLOG,
                    recoveryBacklog,
                    "Recovery candidates skipped during the most recent scan");
            registerGauge(SSE_SUBSCRIPTIONS_ACTIVE, activeSseSubscriptions);
            registerGauge(MCP_SESSIONS_ACTIVE, activeMcpSessions);
            registerGauge(SANDBOX_CONTAINERS_ACTIVE, activeSandboxContainers);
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

    /** Registers one untagged gauge supporting either direct updates or a bound live supplier. */
    private void registerGauge(String name, GaugeState state) {
        registerGauge(name, state, name);
    }

    /** Registers one untagged gauge with an explicit human-readable description. */
    private void registerGauge(String name, GaugeState state, String description) {
        try {
            Gauge.builder(name, state, GaugeState::doubleValue)
                    .strongReference(true)
                    .description(description)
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
     * Seeds the waiting gauge from a durable restart snapshot so recovered suspensions are visible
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
                    .description("Active agent run execution time excluding suspension waits")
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

    /** Records one draft reset event bucketed by a bounded reset reason. */
    public void recordDraftReset(String reason) {
        try {
            if (!metricsEnabled) {
                return;
            }
            Counter.builder(DRAFT_RESET)
                    .tag("reason", tags.draftResetReason(reason))
                    .description("Model draft resets before retry attempts by reason bucket")
                    .register(registry)
                    .increment();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja draft reset metrics", failure);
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

    /** Records one tool call transitioning to {@code OUTCOME_UNKNOWN}. */
    public void recordToolOutcomeUnknown(String toolName) {
        try {
            if (!metricsEnabled) {
                return;
            }
            Counter.builder(TOOL_OUTCOME_UNKNOWN)
                    .tag("tool", tags.tool(toolName))
                    .description("Tool calls entering OUTCOME_UNKNOWN by allowlisted tool")
                    .register(registry)
                    .increment();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja unknown tool outcome metrics", failure);
        }
    }

    /** Records one operator resolution of an unknown tool outcome. */
    public void recordToolOutcomeResolved(OutcomeDisposition disposition) {
        try {
            if (!metricsEnabled) {
                return;
            }
            Counter.builder(TOOL_OUTCOME_RESOLVED)
                    .tag("disposition", tags.disposition(disposition))
                    .description("Resolved unknown tool outcomes by disposition")
                    .register(registry)
                    .increment();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja resolved tool outcome metrics", failure);
        }
    }

    /** Records one opened suspension item, also incrementing approval metrics for approval items. */
    public void recordSuspensionOpened(SuspensionKind kind, String approvalToolName) {
        try {
            if (!metricsEnabled) {
                return;
            }
            Counter.builder(SUSPENSION_OPENED)
                    .tag("kind", tags.suspensionKind(kind))
                    .description("Opened suspension items by kind")
                    .register(registry)
                    .increment();
            if (kind == SuspensionKind.APPROVAL) {
                recordApprovalRequested(approvalToolName);
            }
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja suspension opened metrics", failure);
        }
    }

    /** Records one resolved suspension item, also incrementing approval metrics for approval items. */
    public void recordSuspensionItemResolved(SuspensionItem item, Duration waitDuration) {
        if (item == null) {
            return;
        }
        recordSuspensionItemResolved(item.kind(), item.state(), waitDuration);
    }

    /** Records one resolved suspension item by kind, item state, and wait duration. */
    public void recordSuspensionItemResolved(
            SuspensionKind kind, ItemState state, Duration waitDuration) {
        try {
            if (!metricsEnabled) {
                return;
            }
            String normalizedKind = tags.suspensionKind(kind);
            String normalizedDecision = tags.decision(kind, state);
            Duration boundedWait = nonNegative(waitDuration);
            Counter.builder(SUSPENSION_RESOLVED)
                    .tags("kind", normalizedKind, "decision", normalizedDecision)
                    .description("Resolved suspension items by kind and decision")
                    .register(registry)
                    .increment();
            timerBuilder(SUSPENSION_WAIT_DURATION)
                    .tags("kind", normalizedKind, "decision", normalizedDecision)
                    .description("Suspension item wait duration by kind and decision")
                    .register(registry)
                    .record(boundedWait);
            if (kind == SuspensionKind.APPROVAL) {
                recordApprovalResolved(normalizedDecision, boundedWait);
            }
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja suspension resolution metrics", failure);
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

    /**
     * Records a budget update and optional positive incremental cost in major currency units.
     *
     * <p>When pricing is absent ({@code currency} or {@code costDelta} is {@code null}), no cost
     * counter is fabricated so the registry never reports synthetic USD values.
     */
    public void recordBudgetUpdated(
            boolean unknownUsagePresent, String currency, BigDecimal costDelta) {
        try {
            if (!metricsEnabled) {
                return;
            }
            Counter.builder(BUDGET_UPDATED)
                    .tag("unknown_usage", Boolean.toString(unknownUsagePresent))
                    .description("Run budget accounting updates by unknown usage presence")
                    .register(registry)
                    .increment();
            if (currency != null && costDelta != null && costDelta.signum() > 0) {
                Counter.builder(BUDGET_COST)
                        .tag("currency", tags.currency(currency))
                        .baseUnit("major")
                        .description("Estimated run cost in major currency units")
                        .register(registry)
                        .increment(costDelta.doubleValue());
            }
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja budget metrics", failure);
        }
    }

    /** Records one {@code LoopGuard} intervention tagged by its bounded action vocabulary. */
    public void recordLoopGuardTriggered(String action) {
        try {
            if (!metricsEnabled) {
                return;
            }
            Counter.builder(LOOP_GUARD_TRIGGERED)
                    .tag("action", tags.loopGuardAction(action))
                    .description("LoopGuard interventions by action")
                    .register(registry)
                    .increment();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja loop guard metrics", failure);
        }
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
     * Records a compaction outcome across all four terminal statuses ({@code APPLIED},
     * {@code SKIPPED}, {@code FAILED}, {@code CANCELLED}), preserving elapsed duration and any
     * summary-generation tokens already consumed even when no boundary is committed.
     */
    public void recordCompactionEnded(
            String trigger,
            String strategy,
            CompactionStatus status,
            long tokensBefore,
            long tokensAfter,
            Duration duration,
            Usage summaryUsage) {
        recordCompactionOutcome(
                trigger,
                strategy,
                status == CompactionStatus.APPLIED,
                tags.compactionStatus(status),
                Math.max(0L, tokensBefore - tokensAfter),
                duration,
                summaryUsage);
    }

    /**
     * Records a completed manual compaction attempt through the framework-neutral
     * {@link OperationalMetrics} SPI while preserving existing low-cardinality compaction tags.
     *
     * <p>The {@code provider} argument is intentionally not attached to compaction meters so
     * existing metric series keep their established {@code trigger}/{@code strategy}/{@code outcome}
     * cardinality.
     */
    @Override
    public void recordCompactionEnded(
            String provider,
            String trigger,
            String status,
            String summarySource,
            long tokensSaved,
            long durationMs,
            long summaryInputTokens,
            long summaryOutputTokens) {
        CompactionStatus parsedStatus = parseCompactionStatus(status);
        String normalizedOutcome;
        if (parsedStatus != null) {
            normalizedOutcome = tags.compactionStatus(parsedStatus);
        } else if (status == null || status.isBlank()) {
            normalizedOutcome = LowCardinalityTags.UNKNOWN;
        } else {
            normalizedOutcome = LowCardinalityTags.OTHER;
        }
        long input = Math.max(0L, summaryInputTokens);
        long output = Math.max(0L, summaryOutputTokens);
        long total = Long.MAX_VALUE - input < output ? Long.MAX_VALUE : input + output;
        Usage summaryUsage = (input > 0L || output > 0L)
                ? new Usage(input, output, 0L, 0L, 0L, total)
                : null;
        Duration duration = durationMs < 0L ? Duration.ZERO : Duration.ofMillis(durationMs);
        recordCompactionOutcome(
                trigger,
                summarySource,
                parsedStatus == CompactionStatus.APPLIED,
                normalizedOutcome,
                Math.max(0L, tokensSaved),
                duration,
                summaryUsage);
    }

    /** Shared guarded emitter for compaction counters, token savings, duration, and summary tokens. */
    private void recordCompactionOutcome(
            String trigger,
            String strategy,
            boolean applied,
            String normalizedOutcome,
            long tokensSaved,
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
                            normalizedOutcome)
                    .description("Context compaction attempts by trigger, strategy, and outcome")
                    .register(registry)
                    .increment();
            if (applied) {
                Counter.builder(COMPACTIONS_TOKENS_SAVED)
                        .tags("trigger", normalizedTrigger, "strategy", normalizedStrategy)
                        .description("Estimated tokens saved by applied context compactions")
                        .register(registry)
                        .increment((double) Math.max(0L, tokensSaved));
            }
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
            LOGGER.debug("Failed to record Ja compaction outcome metrics", failure);
        }
    }

    /** Parses a compaction status label without throwing on unrecognized or blank inputs. */
    private static CompactionStatus parseCompactionStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        return switch (status.trim().toUpperCase(Locale.ROOT)) {
            case "APPLIED" -> CompactionStatus.APPLIED;
            case "SKIPPED" -> CompactionStatus.SKIPPED;
            case "FAILED" -> CompactionStatus.FAILED;
            case "CANCELLED", "CANCELED" -> CompactionStatus.CANCELLED;
            default -> null;
        };
    }

    /** Records one committed compaction boundary without mixing summary tokens into turn billing. */
    public void recordCompactionApplied(
            String trigger,
            String strategy,
            long tokensBefore,
            long tokensAfter,
            Duration duration,
            Usage summaryUsage) {
        recordCompactionEnded(
                trigger,
                strategy,
                CompactionStatus.APPLIED,
                tokensBefore,
                tokensAfter,
                duration,
                summaryUsage);
    }

    /** Records one failed compaction attempt under the bounded compaction counter. */
    public void recordCompactionFailed(String trigger, String strategy) {
        recordCompactionEnded(
                trigger, strategy, CompactionStatus.FAILED, 0L, 0L, null, null);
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

    /** Records one failed execution lease renewal attempt without high-cardinality tags. */
    @Override
    public void recordLeaseRenewFailure() {
        try {
            if (!metricsEnabled) {
                return;
            }
            Counter.builder(LEASE_RENEW_FAILURES)
                    .description("Failed execution lease renewal attempts")
                    .register(registry)
                    .increment();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja lease renewal failure metric", failure);
        }
    }

    /**
     * Records one recovery-scan pass count through the framework-neutral {@link OperationalMetrics}
     * SPI. Updates the backlog gauge only when no live supplier is bound so pull-based gauges are
     * never overwritten by scan snapshots.
     */
    @Override
    public void recordRecoveryScan(int scanned, int recovered) {
        recordRecoveryScan(scanned, recovered, Duration.ZERO);
    }

    /**
     * Records one recovery-scan pass count and elapsed duration through the framework-neutral
     * {@link OperationalMetrics} SPI. Updates the backlog gauge only when no live supplier is bound
     * so pull-based gauges are never overwritten by scan snapshots.
     */
    @Override
    public void recordRecoveryScan(int scanned, int recovered, Duration duration) {
        long pending = Math.max(0L, (long) Math.max(0, scanned) - (long) Math.max(0, recovered));
        recoveryBacklog.setIfUnbound(pending);
        recordRecoveryScan(duration);
    }

    /**
     * Records one recovery-scan pass aligning the unbound backlog gauge with
     * {@code RunRecoveryScanner.lastBacklogCount()} (skipped candidates only, excluding pre-claim
     * rejections).
     */
    @Override
    public void recordRecoveryScan(int scanned, int recovered, int skipped, Duration duration) {
        recoveryBacklog.setIfUnbound(Math.max(0L, skipped));
        recordRecoveryScan(duration);
    }

    /** Records the wall-clock duration of one run recovery scan pass. */
    public void recordRecoveryScan(Duration duration) {
        try {
            if (!metricsEnabled) {
                return;
            }
            timerBuilder(RECOVERY_SCAN_DURATION)
                    .description("Run recovery scan pass duration")
                    .register(registry)
                    .record(nonNegative(duration));
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja recovery scan metric", failure);
        }
    }

    /** Records one run recovery scan pass duration and updates the recovery backlog gauge. */
    public void recordRecoveryScan(Duration duration, long backlog) {
        setRecoveryBacklog(backlog);
        recordRecoveryScan(duration);
    }

    /** Updates the recovery backlog gauge, clamping negative values to zero. */
    public void setRecoveryBacklog(long backlog) {
        recoveryBacklog.set(backlog);
    }

    /** Binds the recovery backlog gauge to a live integer supplier; {@code null} restores push mode. */
    @Override
    public void bindRecoveryBacklog(IntSupplier countSupplier) {
        bindRecoveryBacklog(countSupplier == null ? null : (LongSupplier) countSupplier::getAsInt);
    }

    /** Binds the recovery backlog gauge to a live supplier; passing {@code null} restores push mode. */
    public void bindRecoveryBacklog(LongSupplier backlogSupplier) {
        recoveryBacklog.bind(backlogSupplier);
    }

    /** Returns the current non-negative recovery backlog count. */
    public long recoveryBacklog() {
        return recoveryBacklog.get();
    }

    /** Records a successful admission wait duration using the normalized {@code success} outcome tag. */
    @Override
    public void recordAdmissionWait(Duration duration) {
        recordAdmissionWait(duration, true);
    }

    /**
     * Records run admission wait time tagged by the bounded binary admission outcome
     * ({@code success} when admitted, {@code rejected} otherwise).
     *
     * <p>Bypasses {@link LowCardinalityTags#outcome(String)} intentionally because the general
     * outcome normalizer maps {@code rejected} to {@code denied}; the boolean overload already
     * restricts the tag value to a fixed two-element vocabulary.
     */
    @Override
    public void recordAdmissionWait(Duration waitDuration, boolean admitted) {
        recordAdmissionWaitTag(admitted ? LowCardinalityTags.SUCCESS : "rejected", waitDuration);
    }

    /** Records run admission wait time tagged only by the bounded {@code outcome} vocabulary. */
    public void recordAdmissionWait(String outcome, Duration duration) {
        recordAdmissionWaitTag(tags.outcome(outcome), duration);
    }

    /** Shared guarded emitter accepting an already-bounded {@code outcome} tag value. */
    private void recordAdmissionWaitTag(String boundedOutcome, Duration duration) {
        try {
            if (!metricsEnabled) {
                return;
            }
            timerBuilder(ADMISSION_WAIT)
                    .tag("outcome", boundedOutcome)
                    .description("Time spent waiting for execution admission by outcome")
                    .register(registry)
                    .record(nonNegative(duration));
        } catch (Throwable failure) {
            LOGGER.debug("Failed to record Ja admission wait metric", failure);
        }
    }

    /** Updates the active SSE subscription gauge, clamping negative values to zero. */
    public void setActiveSseSubscriptions(long count) {
        activeSseSubscriptions.set(count);
    }

    /** Binds the active SSE subscription gauge to a live integer supplier; {@code null} restores push mode. */
    @Override
    public void bindActiveSseSubscriptions(IntSupplier countSupplier) {
        bindActiveSseSubscriptions(countSupplier == null ? null : (LongSupplier) countSupplier::getAsInt);
    }

    /** Binds the active SSE subscription gauge to a live supplier; passing {@code null} restores push mode. */
    public void bindActiveSseSubscriptions(LongSupplier activeSupplier) {
        activeSseSubscriptions.bind(activeSupplier);
    }

    /** Returns the current non-negative active SSE subscription count. */
    public long activeSseSubscriptions() {
        return activeSseSubscriptions.get();
    }

    /** Updates the active MCP session gauge, clamping negative values to zero. */
    public void setActiveMcpSessions(long count) {
        activeMcpSessions.set(count);
    }

    /** Binds the active MCP session gauge to a live integer supplier; {@code null} restores push mode. */
    @Override
    public void bindActiveMcpSessions(IntSupplier countSupplier) {
        bindActiveMcpSessions(countSupplier == null ? null : (LongSupplier) countSupplier::getAsInt);
    }

    /** Binds the active MCP session gauge to a live supplier; passing {@code null} restores push mode. */
    public void bindActiveMcpSessions(LongSupplier activeSupplier) {
        activeMcpSessions.bind(activeSupplier);
    }

    /** Returns the current non-negative active MCP session count. */
    public long activeMcpSessions() {
        return activeMcpSessions.get();
    }

    /** Updates the active sandbox container gauge, clamping negative values to zero. */
    public void setActiveSandboxContainers(long count) {
        activeSandboxContainers.set(count);
    }

    /** Binds the active sandbox container gauge to a live integer supplier; {@code null} restores push mode. */
    @Override
    public void bindActiveSandboxContainers(IntSupplier countSupplier) {
        bindActiveSandboxContainers(countSupplier == null ? null : (LongSupplier) countSupplier::getAsInt);
    }

    /** Binds the active sandbox container gauge to a live supplier; passing {@code null} restores push mode. */
    public void bindActiveSandboxContainers(LongSupplier activeSupplier) {
        activeSandboxContainers.bind(activeSupplier);
    }

    /** Returns the current non-negative active sandbox container count. */
    public long activeSandboxContainers() {
        return activeSandboxContainers.get();
    }

    /** Returns a lowercase snapshot useful for assertions and diagnostics. */
    public String normalizedProvider(String provider) {
        return tags.provider(provider).toLowerCase(Locale.ROOT);
    }

    /**
     * Thread-safe gauge backing value supporting both direct atomic updates and optional live
     * suppliers without registering duplicate {@code Meter.Id} instances.
     */
    private static final class GaugeState {
        private final AtomicLong value = new AtomicLong();
        private final AtomicReference<LongSupplier> supplier = new AtomicReference<>();

        private void set(long count) {
            supplier.set(null);
            value.set(Math.max(0L, count));
        }

        /** Updates the push-mode value without clearing an explicitly bound live supplier. */
        private void setIfUnbound(long count) {
            if (supplier.get() == null) {
                value.set(Math.max(0L, count));
            }
        }

        private void bind(LongSupplier source) {
            supplier.set(source);
        }

        private long get() {
            LongSupplier source = supplier.get();
            if (source == null) {
                return value.get();
            }
            try {
                return Math.max(0L, source.getAsLong());
            } catch (Throwable failure) {
                LOGGER.debug("Failed to read Ja observability gauge supplier", failure);
                return 0L;
            }
        }

        private double doubleValue() {
            return (double) get();
        }
    }
}
