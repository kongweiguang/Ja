/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

/**
 * Provenance of a reported context token estimate.
 *
 * @author kongweiguang
 */
public enum EstimateSource {
    /** Purely local heuristic estimate with no provider usage anchor. */
    HEURISTIC,
    /** Local estimate scaled using observed provider input usage. */
    CALIBRATED,
    /** Provider-reported input usage plus heuristic delta for appended turns. */
    PROVIDER_PLUS_DELTA
}
