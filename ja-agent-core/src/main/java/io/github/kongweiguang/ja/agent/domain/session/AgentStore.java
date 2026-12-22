/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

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
}
