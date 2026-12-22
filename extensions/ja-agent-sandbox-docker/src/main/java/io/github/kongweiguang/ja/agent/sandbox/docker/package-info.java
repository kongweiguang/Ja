/* SPDX-License-Identifier: Apache-2.0 */
/**
 * Docker CLI-backed {@link io.github.kongweiguang.ja.agent.workspace.Workspace} adapter providing
 * isolated workspace files and structured command execution without heavy client SDK dependencies.
 *
 * <p><strong>Isolation boundary:</strong> This module isolates only workspace files and commands
 * explicitly submitted through {@link io.github.kongweiguang.ja.agent.workspace.Workspace}. Host
 * JVM {@code @JaTool} Java methods continue to execute in-process on the host JVM and are never
 * migrated into containers.
 *
 * @author kongweiguang
 */
package io.github.kongweiguang.ja.agent.sandbox.docker;
