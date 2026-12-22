/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.run;

/**
 * Node-local lifecycle state of an {@code AgentRuntime} coordinating admission and graceful drain.
 *
 * <p>Separating {@link #DRAINING} from {@link #CLOSING} lets the runtime stop admitting new work
 * and wait for in-flight runs and tools to finish before transitioning to forced shutdown.
 *
 * @author kongweiguang
 */
public enum RuntimeState {
    /** Runtime is accepting new runs, resumes, and recovery work. */
    RUNNING,
    /** Runtime stopped accepting new runs while allowing in-flight work to finish gracefully. */
    DRAINING,
    /** Runtime is actively cancelling remaining work and releasing owned resources. */
    CLOSING,
    /** Runtime shutdown has completed and no owned resources remain active. */
    CLOSED
}
