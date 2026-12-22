/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.sandbox.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.workspace.WorkspacePolicy;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link DockerSandboxOptions} defaults, validation, and policy digests.
 *
 * @author kongweiguang
 */
class DockerSandboxOptionsTest {
    @Test
    void defaultsAreSecureAndEnableContainerCommands() {
        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20").build();

        assertEquals("docker", options.dockerBinary());
        assertEquals("alpine:3.20", options.image());
        assertEquals("/workspace", options.workspaceDir());
        assertEquals("none", options.networkMode());
        assertEquals("1", options.cpus());
        assertEquals("512m", options.memory());
        assertFalse(options.readOnlyRootfs());
        assertTrue(options.reuseContainer());
        assertEquals("ja-sandbox-", options.containerPrefix());
        assertNull(options.containerUser());
        assertTrue(options.env().isEmpty());
        assertTrue(options.policy().allowCommands());
    }

    @Test
    void rejectsOptionInjectionAndMalformedParameters() {
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("--privileged").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("-v").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder(" ").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine\0:3.20").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").dockerBinary("--exec").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").networkMode("--host").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").containerUser("--root").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").containerUser("1000 1000").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").workspaceDir("relative/path").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").workspaceDir("/workspace/../etc").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").workspaceDir("/").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").workspaceDir("/work\\space").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").workspaceDir("/work:space").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").cpus("0").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").cpus("-1").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").memory("0m").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").memory("512x").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").containerPrefix("-bad").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").containerPrefix("bad/prefix").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").putEnv("BAD-KEY", "v").build());
        assertThrows(IllegalArgumentException.class,
                () -> DockerSandboxOptions.builder("alpine:3.20").putEnv("GOOD_KEY", "a\0b").build());
    }

    @Test
    void normalizesTrailingSlashAndSortsImmutableEnvWithoutLeakingValuesInToString() {
        DockerSandboxOptions options = DockerSandboxOptions.builder("alpine:3.20")
                .workspaceDir("/sandbox/work/")
                .putEnv("Z_VAR", "secret-z")
                .putEnv("A_VAR", "secret-a")
                .build();

        assertEquals("/sandbox/work", options.workspaceDir());
        assertEquals(Map.of("A_VAR", "secret-a", "Z_VAR", "secret-z"), options.env());
        assertThrows(UnsupportedOperationException.class, () -> options.env().put("X", "y"));
        String text = options.toString();
        assertFalse(text.contains("secret-a"));
        assertFalse(text.contains("secret-z"));
        assertTrue(text.contains("A_VAR"));
    }

    @Test
    void digestIsDeterministicAndSensitiveToEveryPolicyChange() {
        DockerSandboxOptions base = DockerSandboxOptions.builder("alpine:3.20")
                .putEnv("B", "2")
                .putEnv("A", "1")
                .build();
        DockerSandboxOptions reordered = DockerSandboxOptions.builder("alpine:3.20")
                .putEnv("A", "1")
                .putEnv("B", "2")
                .build();

        assertEquals(base.digest(), reordered.digest());
        assertNotEquals(base.digest(), base.toBuilder().image("ubuntu:24.04").build().digest());
        assertNotEquals(base.digest(), base.toBuilder().networkMode("bridge").build().digest());
        assertNotEquals(base.digest(), base.toBuilder().cpus("2").build().digest());
        assertNotEquals(base.digest(), base.toBuilder().memory("1g").build().digest());
        assertNotEquals(base.digest(), base.toBuilder().readOnlyRootfs(true).build().digest());
        assertNotEquals(base.digest(), base.toBuilder().reuseContainer(false).build().digest());
        assertNotEquals(base.digest(), base.toBuilder().containerUser("1000:1000").build().digest());
        assertNotEquals(
                base.digest(),
                base.toBuilder()
                        .policy(WorkspacePolicy.builder()
                                .allowCommands(true)
                                .commandTimeout(Duration.ofSeconds(60L))
                                .build())
                        .build()
                        .digest());
    }
}
