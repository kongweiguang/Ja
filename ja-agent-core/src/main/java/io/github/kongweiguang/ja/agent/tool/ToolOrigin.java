/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.tool;

import java.util.Objects;

/**
 * Authoritative origin metadata identifying whether a tool is local, extension-provided, or backed
 * by an MCP server.
 *
 * <p>Authorization and approval drift checks rely on this sealed hierarchy instead of parsing
 * display-name prefixes so custom tool naming cannot bypass {@code mcpServerIds} ceilings or hide
 * cross-server tool substitution.
 *
 * @author kongweiguang
 */
public sealed interface ToolOrigin
        permits ToolOrigin.Local, ToolOrigin.Extension, ToolOrigin.Mcp {
    /** Returns a collision-free canonical representation suitable for deterministic fingerprinting. */
    String canonicalKey();

    /** Returns the shared origin marker for built-in and host-application local tools. */
    static Local local() {
        return Local.INSTANCE;
    }

    /** Creates an origin marker identifying a non-MCP extension by its stable identifier. */
    static Extension extension(String extensionId) {
        return new Extension(extensionId);
    }

    /** Creates an origin marker identifying an MCP server and its remote tool name. */
    static Mcp mcp(String serverId, String remoteToolName) {
        return new Mcp(serverId, remoteToolName);
    }

    /** Origin marker for built-in or host-application tools registered directly on the runtime. */
    record Local() implements ToolOrigin {
        private static final Local INSTANCE = new Local();

        @Override
        public String canonicalKey() {
            return "local";
        }
    }

    /**
     * Origin marker for tools contributed by a registered non-MCP extension.
     *
     * @param extensionId stable non-blank extension identifier
     */
    record Extension(String extensionId) implements ToolOrigin {
        /** Rejects null or blank extension identifiers. */
        public Extension {
            extensionId = requireNonBlank(extensionId, "extensionId");
        }

        @Override
        public String canonicalKey() {
            return "extension:" + extensionId.length() + ":" + extensionId;
        }
    }

    /**
     * Origin marker for tools backed by an external MCP server.
     *
     * @param serverId stable non-blank MCP server identifier
     * @param remoteToolName non-blank tool name declared by the remote MCP server
     */
    record Mcp(String serverId, String remoteToolName) implements ToolOrigin {
        /** Rejects null or blank server identifiers and remote tool names. */
        public Mcp {
            serverId = requireNonBlank(serverId, "serverId");
            remoteToolName = requireNonBlank(remoteToolName, "remoteToolName");
        }

        @Override
        public String canonicalKey() {
            return "mcp:"
                    + serverId.length()
                    + ":"
                    + serverId
                    + ":"
                    + remoteToolName.length()
                    + ":"
                    + remoteToolName;
        }
    }

    /** Validates required non-blank identifier fields consistently across origin variants. */
    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }
}
