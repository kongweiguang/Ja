/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.subrun;

import io.github.kongweiguang.ja.agent.domain.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.util.Objects;

/**
 * Frozen parent run profile and nesting depth required to spawn a child run from a built-in tool.
 *
 * <p>Decouples sub-run tools from {@code AgentRuntime} and {@code AgentSession} so tool adapters
 * depend only on immutable snapshots and narrow application ports.
 *
 * @author kongweiguang
 * @param profile frozen effective profile snapshot governing the parent run
 * @param depth nesting depth of the parent run ({@code 0} for top-level runs)
 */
public record SubRunParentScope(RunProfileSnapshot profile, int depth) {
    /** Rejects missing profile snapshots and negative nesting depths. */
    public SubRunParentScope {
        Objects.requireNonNull(profile, "profile");
        if (depth < 0) {
            throw JaException.invalidArgument("depth cannot be negative");
        }
    }
}
