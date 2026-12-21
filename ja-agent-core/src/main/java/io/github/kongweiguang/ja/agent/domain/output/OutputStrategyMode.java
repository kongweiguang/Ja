/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.output;

/**
 * Strategy selection mode for structured-output enforcement.
 *
 * @author kongweiguang
 */
public enum OutputStrategyMode {
    /** Chooses native JSON Schema or synthetic-tool fallback from capabilities and tool availability. */
    AUTO,
    /** Forces provider-native JSON Schema response format. */
    NATIVE_JSON_SCHEMA,
    /** Forces a synthetic tool call to collect structured output. */
    TOOL_FALLBACK
}
