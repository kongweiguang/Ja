/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Unified persistence facade composing all five focused storage ports so single-adapter
 * transactions guarantee cross-port atomicity.
 *
 * @author kongweiguang
 */
public interface AgentStore extends
        SessionStore,
        RunExecutionStore,
        SuspensionStore,
        RunEventJournal,
        SessionMaintenanceStore {
    /**
     * Summarizes active, waiting, and unknown-outcome run counts along with per-currency
     * estimated costs across all persisted sessions.
     *
     * <p>The default implementation pages through {@link #listAllSessions(int, int)} and inspects
     * each session's runs so custom stores work immediately; SQL-backed adapters can override this
     * with a single aggregate query.
     *
     * @return immutable aggregate summary with an empty cost map when no run reports an estimate
     */
    default RunStateSummary summarizeRunStates() {
        int active = 0;
        int waiting = 0;
        int unknown = 0;
        Map<String, BigDecimal> costByCurrency = new TreeMap<>();
        int pageSize = 256;
        int offset = 0;
        while (true) {
            List<SessionSnapshot> sessions = listAllSessions(pageSize, offset);
            if (sessions.isEmpty()) {
                break;
            }
            for (SessionSnapshot session : sessions) {
                for (StoredRun run : listRuns(session.key())) {
                    RunState state = run.effectiveState();
                    if (state == RunState.SUSPENDED) {
                        waiting++;
                    } else if (state == RunState.OUTCOME_UNKNOWN) {
                        unknown++;
                    } else if (!state.isTerminal()) {
                        active++;
                    }
                    MoneyAmount estimated = run.accounting().estimatedCost();
                    if (estimated != null && estimated.amount() != null) {
                        String currency = estimated.currency() == null || estimated.currency().isBlank()
                                ? "USD"
                                : estimated.currency().strip().toUpperCase(Locale.ROOT);
                        costByCurrency.merge(currency, estimated.amount(), BigDecimal::add);
                    }
                }
            }
            if (sessions.size() < pageSize) {
                break;
            }
            offset += sessions.size();
        }
        return new RunStateSummary(active, waiting, unknown, costByCurrency);
    }
}
