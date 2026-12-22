/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ProcessDockerCliRunner} stdin error capture and
 * {@link DockerCliRunner.DockerCliResult} compatibility.
 *
 * @author kongweiguang
 */
class ProcessDockerCliRunnerTest {
    @Test
    void dockerCliResultSupportsSixArgConstructorAndTracksStdinError() {
        DockerCliRunner.DockerCliResult clean = new DockerCliRunner.DockerCliResult(
                0, new byte[0], new byte[0], false, false, Duration.ofMillis(5L));
        assertNull(clean.stdinError());
        assertFalse(clean.hasStdinError());

        DockerCliRunner.DockerCliResult broken = new DockerCliRunner.DockerCliResult(
                1, new byte[0], new byte[0], false, false, Duration.ofMillis(5L), "IOException: broken pipe");
        assertTrue(broken.hasStdinError());
        assertEquals("IOException: broken pipe", broken.stdinError());
        assertNotEquals(clean, broken);
        assertTrue(broken.toString().contains("hasStdinError=true"));
    }

    @Test
    void capturesStdinIoExceptionWhenChildExitsWithoutReadingLargePayload() {
        ProcessDockerCliRunner runner = new ProcessDockerCliRunner();
        boolean isWindows = System.getProperty("os.name", "")
                .toLowerCase(Locale.ROOT)
                .contains("win");
        List<String> argv = isWindows
                ? List.of("cmd.exe", "/c", "exit", "0")
                : List.of("sh", "-c", "exit 0");
        // Exceed OS pipe buffers (64KB-1MB) so write() hits a broken/closed pipe deterministically.
        byte[] largePayload = new byte[4 * 1024 * 1024];

        DockerCliRunner.DockerCliResult result = runner.run(
                argv, largePayload, Duration.ofSeconds(10L), 4096, CancellationToken.none());

        assertTrue(result.hasStdinError(), "Expected stdin IOException to be recorded on DockerCliResult");
        assertFalse(result.stdinError().isBlank());
    }
}
