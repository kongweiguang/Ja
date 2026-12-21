/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.domain;

import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import java.net.URI;
import java.time.Instant;
import java.util.Objects;

/**
 * Point-in-time health and discovery snapshot for one configured MCP server.
 *
 * @author kongweiguang
 * @param serverId configured stable server identity
 * @param endpoint configured server endpoint
 * @param available whether initialization and tool discovery both succeeded
 * @param toolCount number of tools discovered during the successful probe
 * @param errorMessage safe diagnostic when unavailable, otherwise {@code null}
 * @param checkedAt time at which the snapshot was taken
 */
public record McpServerStatus(
        String serverId,
        URI endpoint,
        boolean available,
        int toolCount,
        String errorMessage,
        Instant checkedAt) {
    private static final int MAX_ERROR_CHARS = 256;

    /** Validates the snapshot, bounds the diagnostic, and redacts embedded credentials. */
    public McpServerStatus {
        Objects.requireNonNull(serverId, "serverId");
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(checkedAt, "checkedAt");
        if (toolCount < 0) {
            throw new IllegalArgumentException("toolCount cannot be negative");
        }
        errorMessage = errorMessage == null
                ? null
                : SensitiveDataSanitizer.sanitizeDiagnostic(errorMessage, MAX_ERROR_CHARS);
    }
}
