/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import java.util.List;

/**
 * Service-loaded port which keeps reflection infrastructure out of the domain module.
 *
 * @author kongweiguang
 */
public interface ToolObjectScanner {
    /** Scans one object and returns all tools declared by its {@link JaTool} methods. */
    List<AgentTool> scan(Object bean);
}
