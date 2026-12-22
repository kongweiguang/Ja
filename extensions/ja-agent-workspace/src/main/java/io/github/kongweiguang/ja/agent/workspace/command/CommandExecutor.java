/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.workspace.command;

import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.util.concurrent.CompletionStage;

/**
 * Optional capability port for executing structured, shell-free commands inside a workspace.
 *
 * <p>Implementations must pass {@link CommandRequest#argv()} directly without implicit shell
 * interpolation, bound captured stdout/stderr, enforce timeout limits, and terminate work when
 * {@code cancellation} fires.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface CommandExecutor {
    /** Dispatches one structured command asynchronously within this workspace. */
    CompletionStage<CommandResult> execute(CommandRequest request, CancellationToken cancellation);
}
