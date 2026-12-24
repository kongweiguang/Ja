/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.suspension.ApprovalConstraints;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for composed model, tool, MCP, budget, and approval ceilings.
 *
 * @author kongweiguang
 */
class ProfileCeilingTest {
    /** Verifies unrestricted defaults and AND composition of all model convenience restrictions. */
    @Test
    void modelPoliciesComposeWithAnd() {
        ProfileCeiling unrestricted = ProfileCeiling.unrestricted();
        assertSame(unrestricted, ProfileCeiling.unrestricted());
        assertTrue(unrestricted.permitsModel(ModelRef.mock("any")));
        assertTrue(unrestricted.toolScope().isAll());
        assertTrue(unrestricted.mcpServerScope().isAll());
        assertSame(RunBudget.unlimited(), unrestricted.budget());
        assertNull(unrestricted.maxTurns());
        assertSame(ApprovalConstraints.none(), unrestricted.approvalConstraints());

        ModelRef allowed = ModelRef.mock("allowed").withProvider("provider-a");
        ModelRef wrongProvider = ModelRef.mock("wrong-provider").withProvider("provider-b");
        ModelRef wrongApi = ModelRef.openAi("wrong-api").withProvider("provider-a");
        ProfileCeiling ceiling = ProfileCeiling.builder()
                .allowedApis(Set.of(ModelApi.MOCK))
                .allowedProviders(Set.of("provider-a"))
                .allowedModels(Set.of(allowed, wrongProvider))
                .build();
        assertTrue(ceiling.permitsModel(allowed));
        assertFalse(ceiling.permitsModel(wrongProvider));
        assertFalse(ceiling.permitsModel(wrongApi));
        assertFalse(ProfileCeiling.builder().allowedApis(Set.of()).build().permitsModel(allowed));
        assertFalse(ProfileCeiling.builder().allowedModels(Set.of()).build().permitsModel(allowed));
    }

    /** Verifies authoritative origin checks keep MCP revocation separate from local tools. */
    @Test
    void toolAndMcpScopesUseAuthoritativeOrigin() {
        ProfileCeiling ceiling = ProfileCeiling.builder()
                .toolScope(AccessScope.only(Set.of("read")))
                .mcpServerScope(AccessScope.none())
                .build();
        assertTrue(ceiling.permits("read", ToolOrigin.local()));
        assertTrue(ceiling.permits("read", ToolOrigin.extension("ext")));
        assertFalse(ceiling.permits("read", ToolOrigin.mcp("server", "read")));
        assertFalse(ceiling.permits("write", ToolOrigin.local()));

        ProfileCeiling mcpAllowed = ProfileCeiling.builder()
                .toolScope(AccessScope.all())
                .mcpServerScope(AccessScope.only(Set.of("server")))
                .build();
        assertTrue(mcpAllowed.permits("remote", ToolOrigin.mcp("server", "remote")));
        assertFalse(mcpAllowed.permits("remote", ToolOrigin.mcp("other", "remote")));
        assertTrue(mcpAllowed.permits("remote", ToolOrigin.local()));
    }

    /** Verifies budget, turn validation, approval constraints, and null checks. */
    @Test
    void remainingCeilingFieldsAreValidatedAndExposed() {
        RunBudget budget = RunBudget.builder().maxModelCalls(3).build();
        ApprovalConstraints approvals = ApprovalConstraints.builder()
                .timeout(Duration.ofSeconds(2))
                .build();
        ProfileCeiling ceiling = ProfileCeiling.builder()
                .budget(budget)
                .maxTurns(4)
                .approvalConstraints(approvals)
                .build();
        assertSame(budget, ceiling.budget());
        assertEquals(4, ceiling.maxTurns());
        assertSame(approvals, ceiling.approvalConstraints());
        assertThrows(JaException.class, () -> ProfileCeiling.builder().maxTurns(0));
        assertThrows(JaException.class, () -> ProfileCeiling.builder().maxTurns(-1));
        assertThrows(NullPointerException.class, () -> ceiling.permitsModel(null));
        assertThrows(NullPointerException.class, () -> ceiling.permits(null, ToolOrigin.local()));
        assertThrows(NullPointerException.class, () -> ceiling.permits("read", null));
    }
}
