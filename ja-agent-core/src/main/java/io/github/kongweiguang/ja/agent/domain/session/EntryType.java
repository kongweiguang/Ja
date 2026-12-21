/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

/**
 * Kinds of append-only nodes which may participate in a session tree.
 *
 * @author kongweiguang
 */
public enum EntryType {
    /** A provider-neutral conversation message. */
    MESSAGE,
    /** An append-only context compaction boundary. */
    COMPACTION,
    /** A summary associated with a branch. */
    BRANCH_SUMMARY,
    /** An extension-owned payload ignored by default context projection. */
    CUSTOM
}
