/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.mcp.transport;

/**
 * Classifies whether a JSON-RPC request may have reached the remote MCP server before failure.
 *
 * <p>Adapters use this state to separate safe pre-dispatch errors and explicit server responses
 * from ambiguous disconnects, timeouts, gateway failures, or subprocess crashes on non-idempotent
 * tool calls that must pause as {@code OUTCOME_UNKNOWN}.
 *
 * @author kongweiguang
 */
public enum DispatchState {
    /** Request definitively never left the client or failed before remote tool invocation began. */
    NOT_SENT,
    /** Request dispatch started or completed writing, leaving remote execution unconfirmed. */
    MAY_HAVE_BEEN_SENT,
    /** Server returned a definitive HTTP, JSON-RPC, or tool-level response envelope. */
    RESPONSE_RECEIVED
}
