/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * Boundary tests for deterministic head/tail output protection and pruning opt-out.
 *
 * @author kongweiguang
 */
class ToolOutputProjectorTest {
    /** Verifies UTF-8 byte cropping retains both ends, exact original statistics, and the hard byte bound. */
    @Test
    void byteLimitUsesHeadAndTailWithSummary() {
        String head = "HEAD-" + "a".repeat(1000);
        String tail = "TAIL-" + "b".repeat(1000);
        String original = head + "中".repeat(40_000) + tail;
        ToolResult result = ToolResult.text(original);

        ToolResult projected = new DefaultToolOutputProjector()
                .project(context(), tool(ToolFlags.defaults()), result);

        assertTrue(projected.text().startsWith("HEAD-"));
        assertTrue(projected.text().endsWith(tail));
        assertTrue(projected.text().contains("reason=BYTE_LIMIT"));
        assertTrue(projected.text().contains("originalLines=1"));
        assertTrue(utf8Length(projected.text()) <= DefaultToolOutputProjector.DEFAULT_MAX_BYTES);
        JsonObject truncation = ((JsonObject) projected.details()).getObject("truncation");
        assertEquals(utf8Length(original), truncation.getInt("originalBytes"));
        assertEquals(1, truncation.getInt("originalLines"));
        assertEquals("BYTE_LIMIT", truncation.getString("reason"));
    }

    /** Verifies line cropping keeps the first and last lines and never exceeds 2000 lines. */
    @Test
    void lineLimitUsesHeadAndTailWithSummary() {
        String original = IntStream.range(0, 2500)
                .mapToObj(index -> "line-" + index)
                .collect(Collectors.joining("\n"));

        ToolResult projected = new DefaultToolOutputProjector()
                .project(context(), tool(ToolFlags.defaults()), ToolResult.text(original));

        assertTrue(projected.text().startsWith("line-0\n"));
        assertTrue(projected.text().endsWith("line-2499"));
        assertTrue(projected.text().contains("originalLines=2500"));
        assertTrue(projected.text().contains("reason=LINE_LIMIT"));
        assertTrue(projected.text().split("\\R", -1).length <= DefaultToolOutputProjector.DEFAULT_MAX_LINES);
    }

    /** Verifies simultaneous byte and line overflow reports the combined reason and respects both bounds. */
    @Test
    void combinedLimitReportsBothReasons() {
        String original = IntStream.range(0, 2500)
                .mapToObj(index -> "line-" + index + "-" + "x".repeat(100))
                .collect(Collectors.joining("\n"));

        ToolResult projected = new DefaultToolOutputProjector()
                .project(context(), tool(ToolFlags.defaults()), ToolResult.text(original));

        assertTrue(projected.text().contains("reason=BYTE_AND_LINE_LIMIT"));
        assertTrue(utf8Length(projected.text()) <= DefaultToolOutputProjector.DEFAULT_MAX_BYTES);
        assertTrue(projected.text().split("\\R", -1).length <= DefaultToolOutputProjector.DEFAULT_MAX_LINES);
    }

    /** Verifies non-prunable tools retain the identical result even beyond both default limits. */
    @Test
    void nonPrunableToolKeepsOriginalResult() {
        String original = "x".repeat(DefaultToolOutputProjector.DEFAULT_MAX_BYTES + 1);
        ToolResult result = ToolResult.text(original);
        ToolFlags flags = ToolFlags.builder().prunable(false).build();

        ToolResult projected = new DefaultToolOutputProjector().project(context(), tool(flags), result);

        assertSame(result, projected);
        assertEquals(original, projected.text());
    }

    /** Verifies small output is not needlessly copied or rewritten. */
    @Test
    void smallOutputRemainsIdentical() {
        ToolResult result = ToolResult.text("small");
        ToolResult projected = new DefaultToolOutputProjector()
                .project(context(), tool(ToolFlags.defaults()), result);
        assertSame(result, projected);
    }

    /** Creates explicit call context for the projector port. */
    private static ToolCallContext context() {
        SessionKey sessionKey = SessionKey.of("session");
        return new ToolCallContext(
                sessionKey, RunKey.of(sessionKey, "run"), "call", "exec-call", 0, null, null);
    }

    /** Creates a tool with the supplied pruning flags. */
    private static AgentTool tool(ToolFlags flags) {
        return Tools.define(
                "tool",
                "tool",
                JsonObject.builder().put("type", "object").build(),
                flags,
                (context, arguments, cancellation, updates) -> CompletableFuture.completedFuture(
                        ToolResult.text("unused")));
    }

    /** Counts actual UTF-8 bytes rather than Java characters. */
    private static int utf8Length(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }
}
