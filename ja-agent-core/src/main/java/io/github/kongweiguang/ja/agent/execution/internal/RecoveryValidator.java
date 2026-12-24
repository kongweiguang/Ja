/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.execution.RecoveryValidationResult;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.governance.CostPolicy;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.profile.ProfileCeiling;
import io.github.kongweiguang.ja.agent.profile.RunFingerprints;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileResolver;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Single pre-claim recovery validator shared across every resume and background recovery path.
 *
 * <p>Pinned definition verification and current authorization are separate steps. A retained
 * historical version can therefore finish after a compatible hot-update, while deletion,
 * revocation, or a narrower active profile always fails closed. Retryable resolver failures are
 * non-terminal so the recovery scanner can try again after the registry recovers.
 *
 * @author kongweiguang
 */
public final class RecoveryValidator {
    private static final int MAX_DIAGNOSTIC_CHARS = 512;

    private final RunProfileResolver profileResolver;
    private final ProfileCeiling profileCeiling;
    private final Function<RunProfile, String> profileFingerprint;
    private final Function<String, Optional<OutputContract<?>>> contractResolver;
    private final Predicate<ModelRef> modelRegistered;
    private final Predicate<String> toolAllowed;
    private final Supplier<ToolCatalog> toolCatalogSupplier;
    private final BiFunction<RunKey, String, Optional<OutputContract<?>>> pinnedContractResolver;

    /**
     * Creates a backward-compatible validator from the legacy id-only resolver function.
     *
     * <p>The adapter deliberately returns the active definition to the fingerprint step rather
     * than hiding drift as a missing profile. New runtime wiring uses the scoped constructor
     * below and gets exact historical resolution instead.
     */
    public RecoveryValidator(
            Function<String, Optional<RunProfile>> profileResolver,
            Function<RunProfile, String> profileFingerprint,
            Function<String, Optional<OutputContract<?>>> contractResolver,
            Predicate<ModelRef> modelRegistered,
            Predicate<String> toolAllowed) {
        this(
                legacyResolver(profileResolver),
                ProfileCeiling.unrestricted(),
                profileFingerprint,
                contractResolver,
                modelRegistered,
                toolAllowed,
                null,
                null);
    }

    /** Creates a legacy validator with a same-runtime pinned-contract fallback. */
    public RecoveryValidator(
            Function<String, Optional<RunProfile>> profileResolver,
            Function<RunProfile, String> profileFingerprint,
            Function<String, Optional<OutputContract<?>>> contractResolver,
            Predicate<ModelRef> modelRegistered,
            Predicate<String> toolAllowed,
            BiFunction<RunKey, String, Optional<OutputContract<?>>> pinnedContractResolver) {
        this(
                legacyResolver(profileResolver),
                ProfileCeiling.unrestricted(),
                profileFingerprint,
                contractResolver,
                modelRegistered,
                toolAllowed,
                null,
                pinnedContractResolver);
    }

    /** Creates a legacy validator without explicit fingerprint or tool predicate overrides. */
    public RecoveryValidator(
            Function<String, Optional<RunProfile>> profileResolver,
            Function<String, Optional<OutputContract<?>>> contractResolver,
            Predicate<ModelRef> modelRegistered) {
        this(profileResolver, null, contractResolver, modelRegistered, null);
    }

    /**
     * Creates a scoped validator with authoritative tool-origin lookups and pinned contracts.
     *
     * @param profileResolver session-scoped active and historical profile resolver
     * @param profileCeiling runtime-wide upper bound applied during recovery
     * @param contractResolver registered structured-output contracts
     * @param modelRegistered current model-route availability predicate
     * @param toolAllowed runtime tool availability/permission predicate
     * @param toolCatalogSupplier live catalog used for authoritative {@code ToolOrigin} checks
     * @param pinnedContractResolver same-runtime contract fallback scoped by run and contract id
     */
    public RecoveryValidator(
            RunProfileResolver profileResolver,
            ProfileCeiling profileCeiling,
            Function<String, Optional<OutputContract<?>>> contractResolver,
            Predicate<ModelRef> modelRegistered,
            Predicate<String> toolAllowed,
            Supplier<ToolCatalog> toolCatalogSupplier,
            BiFunction<RunKey, String, Optional<OutputContract<?>>> pinnedContractResolver) {
        this(
                profileResolver,
                profileCeiling,
                null,
                contractResolver,
                modelRegistered,
                toolAllowed,
                toolCatalogSupplier,
                pinnedContractResolver);
    }

    /** Creates a scoped validator without a live tool-catalog supplier. */
    public RecoveryValidator(
            RunProfileResolver profileResolver,
            ProfileCeiling profileCeiling,
            Function<String, Optional<OutputContract<?>>> contractResolver,
            Predicate<ModelRef> modelRegistered,
            Predicate<String> toolAllowed,
            BiFunction<RunKey, String, Optional<OutputContract<?>>> pinnedContractResolver) {
        this(
                profileResolver,
                profileCeiling,
                null,
                contractResolver,
                modelRegistered,
                toolAllowed,
                null,
                pinnedContractResolver);
    }

    /** Private canonical constructor shared by legacy adapters and scoped runtime wiring. */
    private RecoveryValidator(
            RunProfileResolver profileResolver,
            ProfileCeiling profileCeiling,
            Function<RunProfile, String> profileFingerprint,
            Function<String, Optional<OutputContract<?>>> contractResolver,
            Predicate<ModelRef> modelRegistered,
            Predicate<String> toolAllowed,
            Supplier<ToolCatalog> toolCatalogSupplier,
            BiFunction<RunKey, String, Optional<OutputContract<?>>> pinnedContractResolver) {
        this.profileResolver = Objects.requireNonNull(profileResolver, "profileResolver");
        this.profileCeiling = profileCeiling == null
                ? ProfileCeiling.unrestricted()
                : profileCeiling;
        this.profileFingerprint = profileFingerprint;
        this.contractResolver = Objects.requireNonNull(contractResolver, "contractResolver");
        this.modelRegistered = Objects.requireNonNull(modelRegistered, "modelRegistered");
        this.toolAllowed = toolAllowed == null ? name -> true : toolAllowed;
        this.toolCatalogSupplier = toolCatalogSupplier;
        this.pinnedContractResolver = pinnedContractResolver == null
                ? (runKey, contractId) -> Optional.empty()
                : pinnedContractResolver;
    }

    /** Adapts the legacy function while leaving fingerprint drift visible to the caller. */
    private static RunProfileResolver legacyResolver(
            Function<String, Optional<RunProfile>> resolver) {
        Objects.requireNonNull(resolver, "profileResolver");
        return new RunProfileResolver() {
            @Override
            public Optional<RunProfile> resolve(SessionKey sessionKey, String profileId) {
                return resolver.apply(profileId);
            }

            @Override
            public Optional<RunProfile> resolveForRecovery(
                    SessionKey sessionKey,
                    String profileId,
                    String version,
                    String expectedFingerprint) {
                return resolver.apply(profileId);
            }
        };
    }

    /** Validates recovery eligibility using the stored run's current revision. */
    public RecoveryValidationResult validate(
            StoredRun run,
            RunCheckpoint checkpoint,
            SessionSnapshot session,
            SuspensionBatch openSuspension) {
        Objects.requireNonNull(run, "run");
        return validate(run, checkpoint, session, run.revision(), openSuspension);
    }

    /** Validates recovery eligibility against an explicit expected revision before claiming. */
    public RecoveryValidationResult validate(
            StoredRun run,
            RunCheckpoint checkpoint,
            SessionSnapshot session,
            long expectedRevision,
            SuspensionBatch openSuspension) {
        return validate(run, checkpoint, session, expectedRevision, openSuspension, contractResolver);
    }

    /**
     * Validates recovery with an optional live-handle contract fallback for same-runtime resumes.
     *
     * <p>The registry remains authoritative; the fallback only permits the exact pinned observer
     * contract to finish its own in-flight run.
     */
    public RecoveryValidationResult validate(
            StoredRun run,
            RunCheckpoint checkpoint,
            SessionSnapshot session,
            long expectedRevision,
            SuspensionBatch openSuspension,
            Function<String, Optional<OutputContract<?>>> effectiveContractResolver) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(effectiveContractResolver, "effectiveContractResolver");
        if (expectedRevision < 0L) {
            return rejected("INVALID_REVISION", "Expected revision must be non-negative", true);
        }
        RecoveryValidationResult stateResult = validateState(run, openSuspension);
        if (stateResult != null) {
            return stateResult;
        }
        if (!run.sessionKey().equals(session.key())) {
            return rejected(
                    "SESSION_KEY_MISMATCH",
                    "Stored run session key does not match session snapshot",
                    true);
        }
        RecoveryValidationResult checkpointResult =
                validateCheckpoint(run, checkpoint, session, expectedRevision);
        if (checkpointResult != null) {
            return checkpointResult;
        }
        RunProfileSnapshot snapshot = checkpoint != null ? checkpoint.profile() : run.profile();
        if (checkpoint != null && !Objects.equals(run.profile(), checkpoint.profile())) {
            return rejected(
                    "PROFILE_SNAPSHOT_MISMATCH",
                    "Stored run and checkpoint contain different frozen profile snapshots",
                    true);
        }
        RecoveryValidationResult profileResult = validateProfile(run, snapshot, checkpoint);
        if (profileResult != null) {
            return profileResult;
        }
        RecoveryValidationResult contractResult =
                validateContract(run, checkpoint, effectiveContractResolver);
        if (contractResult != null) {
            return contractResult;
        }
        return new RecoveryValidationResult.Valid();
    }

    /**
     * Re-checks pinned and active profile authorization without applying run-state rules.
     *
     * <p>This is used before an operator resolution can release an {@code OUTCOME_UNKNOWN} run
     * back into execution, where the generic validator intentionally rejects the unknown state.
     */
    public RecoveryValidationResult validateActiveAuthorization(
            StoredRun run, RunProfileSnapshot snapshot) {
        return validateActiveAuthorization(run, snapshot, null);
    }

    /**
     * Re-checks authorization with the frozen turn plan, allowing optional unregistered tools while
     * still rejecting a tool which was visible to the run and has since been removed.
     */
    public RecoveryValidationResult validateActiveAuthorization(
            StoredRun run, RunProfileSnapshot snapshot, RunCheckpoint checkpoint) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(snapshot, "snapshot");
        if (!Objects.equals(run.profile(), snapshot)) {
            return rejected(
                    "PROFILE_SNAPSHOT_MISMATCH",
                    "Stored run and supplied checkpoint contain different frozen profiles",
                    true);
        }
        RecoveryValidationResult result = validateProfile(run, snapshot, checkpoint);
        return result == null ? new RecoveryValidationResult.Valid() : result;
    }

    /** Allows recoverable non-terminal states and validates suspended batch readiness. */
    private static RecoveryValidationResult validateState(
            StoredRun run, SuspensionBatch openSuspension) {
        RunState state = run.state();
        if (state.isTerminal()) {
            return rejected(
                    "RUN_TERMINAL",
                    "Run is already in terminal state " + state,
                    true);
        }
        return switch (state) {
            case ACCEPTED, RUNNING, CANCEL_REQUESTED -> null;
            case SUSPENDED -> validateSuspendedBatch(openSuspension);
            case OUTCOME_UNKNOWN -> rejected(
                    "RUN_OUTCOME_UNKNOWN",
                    "Run has unknown side-effect outcome; automatic recovery is blocked",
                    false);
            case COMPLETED, CANCELLED, FAILED -> rejected(
                    "RUN_TERMINAL",
                    "Run is already in terminal state " + state,
                    true);
            default -> rejected(
                    "RUN_STATE_UNSUPPORTED",
                    "Unsupported run state for recovery: " + state,
                    true);
        };
    }

    /** Ensures suspended runs resume only with a READY or CANCELLED open batch. */
    private static RecoveryValidationResult validateSuspendedBatch(SuspensionBatch openSuspension) {
        if (openSuspension == null) {
            return rejected(
                    "SUSPENSION_MISSING",
                    "Suspended run has no open suspension batch",
                    true);
        }
        if (openSuspension.state() != SuspensionState.READY
                && openSuspension.state() != SuspensionState.CANCELLED) {
            return rejected(
                    "SUSPENSION_NOT_READY",
                    "Suspension batch '" + openSuspension.batchId()
                            + "' is in state " + openSuspension.state()
                            + " and not READY or CANCELLED",
                    false);
        }
        return null;
    }

    /** Verifies checkpoint existence, identity, session tip, and optimistic revision. */
    private static RecoveryValidationResult validateCheckpoint(
            StoredRun run,
            RunCheckpoint checkpoint,
            SessionSnapshot session,
            long expectedRevision) {
        if (run.revision() != expectedRevision) {
            return rejected(
                    "REVISION_MISMATCH",
                    "Run revision " + run.revision()
                            + " does not match expected revision " + expectedRevision,
                    false);
        }
        if (checkpoint == null) {
            if (run.state() == RunState.ACCEPTED) {
                return null;
            }
            return rejected(
                    "CHECKPOINT_MISSING",
                    "Durable checkpoint is missing for run in state " + run.state(),
                    true);
        }
        if (!run.key().equals(checkpoint.key())) {
            return rejected(
                    "CHECKPOINT_KEY_MISMATCH",
                    "Checkpoint run key does not match stored run",
                    true);
        }
        if (checkpoint.revision() != expectedRevision) {
            return rejected(
                    "REVISION_MISMATCH",
                    "Checkpoint revision " + checkpoint.revision()
                            + " does not match expected revision " + expectedRevision,
                    false);
        }
        if (!Objects.equals(checkpoint.expectedTipEntryId(), session.tipEntryId())) {
            return rejected(
                    "TIP_MISMATCH",
                    "Checkpoint expected tip does not match current session tip",
                    true);
        }
        return null;
    }

    /** Verifies pinned identity, frozen narrowing, and current active authorization in order. */
    private RecoveryValidationResult validateProfile(
            StoredRun run, RunProfileSnapshot snapshot, RunCheckpoint checkpoint) {
        if (!snapshot.sessionKey().equals(run.sessionKey())) {
            return rejected(
                    "PROFILE_TENANT_MISMATCH",
                    "Frozen profile session key does not match run session key",
                    true);
        }

        Optional<RunProfile> pinnedOpt;
        try {
            pinnedOpt = profileResolver.resolveForRecovery(
                    run.sessionKey(),
                    snapshot.profileId(),
                    snapshot.version(),
                    snapshot.fingerprint());
        } catch (JaException error) {
            return resolverUnavailable(snapshot.profileId(), error);
        } catch (RuntimeException error) {
            return rejected(
                    "PROFILE_RESOLVER_UNAVAILABLE",
                    "Profile resolver failed for '" + snapshot.profileId() + "': "
                            + safeMessage(error),
                    true);
        }
        if (pinnedOpt.isEmpty()) {
            return rejected(
                    "PROFILE_MISSING",
                    "Pinned run profile '" + snapshot.profileId() + "' version '"
                            + snapshot.version() + "' is absent or revoked",
                    true);
        }
        RunProfile pinned = pinnedOpt.get();
        if (!fingerprintMatches(pinned, snapshot)) {
            return rejected(
                    "PROFILE_FINGERPRINT_MISMATCH",
                    "Run profile '" + snapshot.profileId()
                            + "' fingerprint changed since admission",
                    true);
        }
        RecoveryValidationResult pinnedDrift = validateSnapshotWithinPinned(snapshot, pinned);
        if (pinnedDrift != null) {
            return pinnedDrift;
        }

        Optional<RunProfile> activeOpt;
        try {
            activeOpt = profileResolver.resolve(run.sessionKey(), snapshot.profileId());
        } catch (JaException error) {
            return resolverUnavailable(snapshot.profileId(), error);
        } catch (RuntimeException error) {
            return rejected(
                    "PROFILE_RESOLVER_UNAVAILABLE",
                    "Active profile resolver failed for '" + snapshot.profileId() + "': "
                            + safeMessage(error),
                    true);
        }
        if (activeOpt.isEmpty()) {
            return rejected(
                    "PROFILE_MISSING",
                    "Active run profile '" + snapshot.profileId()
                            + "' is deleted, disabled, or revoked",
                    true);
        }
        return validateActiveProfile(run, snapshot, activeOpt.get(), checkpoint);
    }

    /** Uses the legacy fingerprint function when supplied, while retaining v2/v3 compatibility. */
    private boolean fingerprintMatches(RunProfile pinned, RunProfileSnapshot snapshot) {
        if (RunFingerprints.matches(pinned, snapshot)) {
            return true;
        }
        return profileFingerprint != null
                && Objects.equals(snapshot.fingerprint(), profileFingerprint.apply(pinned));
    }

    /** Rejects any frozen field which exceeds the exact pinned definition. */
    private static RecoveryValidationResult validateSnapshotWithinPinned(
            RunProfileSnapshot snapshot, RunProfile pinned) {
        for (ModelRef candidate : snapshot.candidateModels()) {
            if (!pinned.candidateModels().contains(candidate)) {
                return rejected(
                        "MODEL_NOT_ALLOWED",
                        "Frozen candidate model '" + candidate.model()
                                + "' exceeds pinned profile '" + pinned.id() + "'",
                        true);
            }
        }
        if (!snapshot.toolScope().isSubsetOf(pinned.toolScope())) {
            return rejected(
                    "TOOL_PERMISSION_CHANGED",
                    "Frozen tool scope exceeds pinned profile '" + pinned.id() + "'",
                    true);
        }
        if (!snapshot.mcpServerScope().isSubsetOf(pinned.mcpServerScope())) {
            return rejected(
                    "MCP_PERMISSION_CHANGED",
                    "Frozen MCP server scope exceeds pinned profile '" + pinned.id() + "'",
                    true);
        }
        if (budgetExceeds(snapshot.budget(), pinned.defaultBudget())) {
            return rejected(
                    "BUDGET_PERMISSION_CHANGED",
                    "Frozen budget exceeds or removes a cap from pinned profile '"
                            + pinned.id() + "'",
                    true);
        }
        if (pinned.maxTurns() != null
                && (snapshot.maxTurns() == null || snapshot.maxTurns() > pinned.maxTurns())) {
            return rejected(
                    "MAX_TURNS_PERMISSION_CHANGED",
                    "Frozen maxTurns exceeds or removes the pinned profile cap",
                    true);
        }
        return null;
    }

    /** Checks current model, tool, MCP, and runtime availability against the active profile. */
    private RecoveryValidationResult validateActiveProfile(
            StoredRun run,
            RunProfileSnapshot snapshot,
            RunProfile activeProfile,
            RunCheckpoint checkpoint) {
        for (ModelRef candidate : snapshot.candidateModels()) {
            if (!activeProfile.isModelAllowed(candidate)
                    || !profileCeiling.permitsModel(candidate)) {
                return rejected(
                        "MODEL_NOT_ALLOWED",
                        "Candidate model '" + candidate.model()
                                + "' is no longer permitted for recovery",
                        true);
            }
            if (!modelRegistered.test(candidate)) {
                return rejected(
                        "MODEL_UNAVAILABLE",
                        "Candidate model '" + candidate.model()
                                + "' is not registered in this runtime",
                        true);
            }
        }
        if (!snapshot.toolScope().isSubsetOf(activeProfile.toolScope())
                || !snapshot.toolScope().isSubsetOf(profileCeiling.toolScope())) {
            return rejected(
                    "TOOL_PERMISSION_CHANGED",
                    "Active profile or ceiling narrowed tool scope below the frozen snapshot",
                    true);
        }
        if (!snapshot.mcpServerScope().isSubsetOf(activeProfile.mcpServerScope())
                || !snapshot.mcpServerScope().isSubsetOf(profileCeiling.mcpServerScope())) {
            return rejected(
                    "MCP_PERMISSION_CHANGED",
                    "Active profile or ceiling narrowed MCP scope below the frozen snapshot",
                    true);
        }

        Set<String> plannedTools = checkpoint == null || checkpoint.turn() == null
                ? null
                : checkpoint.turn().executableTools();
        for (String toolName : snapshot.allowedTools()) {
            // Optional allowlist entries may be absent from the runtime. A tool which was visible
            // in the frozen turn plan is different: its later disappearance is a revocation and
            // must fail closed. Legacy validators without a catalog retain their original check.
            boolean plannedTool = plannedTools != null && plannedTools.contains(toolName);
            if (!activeProfile.isToolAllowed(toolName)
                    || (toolCatalogSupplier == null && !toolAllowed.test(toolName))
                    || (plannedTool && !toolAllowed.test(toolName))) {
                return rejected(
                        "TOOL_PERMISSION_CHANGED",
                        "Tool '" + toolName + "' is no longer permitted for recovery",
                        true);
            }
        }
        if (toolCatalogSupplier != null) {
            ToolCatalog catalog;
            try {
                catalog = toolCatalogSupplier.get();
            } catch (RuntimeException error) {
                return rejected(
                        "TOOL_CATALOG_UNAVAILABLE",
                        "Tool catalog could not be read during recovery: " + safeMessage(error),
                        true);
            }
            if (catalog != null) {
                for (AgentTool tool : catalog.tools()) {
                    String toolName = tool.definition().name();
                    if (!snapshot.permits(tool)) {
                        continue;
                    }
                    if (!toolAllowed.test(toolName)
                            || !activeProfile.permits(tool)
                            || !profileCeiling.permits(toolName, tool.origin())) {
                        return rejected(
                                "TOOL_PERMISSION_CHANGED",
                                "Tool '" + toolName + "' or its origin is no longer permitted",
                                true);
                    }
                }
            }
        }
        return null;
    }

    /** Returns a non-terminal rejection only for an explicitly retryable resolver failure. */
    private static RecoveryValidationResult resolverUnavailable(String profileId, JaException error) {
        return rejected(
                "PROFILE_RESOLVER_UNAVAILABLE",
                "Profile resolver is temporarily unavailable for '" + profileId + "': "
                        + safeMessage(error),
                !error.isRetryable());
    }

    /** Compares every budget dimension, treating a removed non-null cap as loosening. */
    private static boolean budgetExceeds(RunBudget candidate, RunBudget pinned) {
        if (candidate == null) {
            return pinned != null;
        }
        if (pinned == null) {
            return false;
        }
        return capExceeds(candidate.maxModelCalls(), pinned.maxModelCalls())
                || capExceeds(candidate.maxToolCalls(), pinned.maxToolCalls())
                || capExceeds(candidate.maxInputTokens(), pinned.maxInputTokens())
                || capExceeds(candidate.maxOutputTokens(), pinned.maxOutputTokens())
                || capExceeds(candidate.maxTotalTokens(), pinned.maxTotalTokens())
                || capExceeds(candidate.maxActiveDuration(), pinned.maxActiveDuration())
                || capExceeds(candidate.deadline(), pinned.deadline())
                || costExceeds(candidate.maxCost(), pinned.maxCost())
                || (pinned.effectiveCostPolicy() == CostPolicy.REQUIRE_PRICING
                        && candidate.effectiveCostPolicy() != CostPolicy.REQUIRE_PRICING);
    }

    /** Returns whether a nullable candidate cap is broader than its nullable ceiling. */
    private static <T extends Comparable<T>> boolean capExceeds(T candidate, T ceiling) {
        if (ceiling == null) {
            return false;
        }
        return candidate == null || candidate.compareTo(ceiling) > 0;
    }

    /** Compares monetary caps without allowing currency changes or removed limits. */
    private static boolean costExceeds(MoneyAmount candidate, MoneyAmount ceiling) {
        if (ceiling == null) {
            return false;
        }
        if (candidate == null || !candidate.currency().equals(ceiling.currency())) {
            return true;
        }
        return candidate.amount().compareTo(ceiling.amount()) > 0;
    }

    /** Verifies registered structured-output contract presence and fingerprint when declared. */
    private RecoveryValidationResult validateContract(
            StoredRun run,
            RunCheckpoint checkpoint,
            Function<String, Optional<OutputContract<?>>> effectiveContractResolver) {
        String contractId = checkpoint != null && checkpoint.output().contractId() != null
                ? checkpoint.output().contractId()
                : run.outputContractId();
        String expectedFingerprint = checkpoint != null
                && checkpoint.output().contractFingerprint() != null
                ? checkpoint.output().contractFingerprint()
                : run.outputContractFingerprint();
        if (contractId == null) {
            return null;
        }
        Optional<OutputContract<?>> registered = effectiveContractResolver.apply(contractId);
        if (registered.isPresent()
                && expectedFingerprint != null
                && expectedFingerprint.equals(registered.get().fingerprint())) {
            return null;
        }
        Optional<OutputContract<?>> pinned = pinnedContractResolver.apply(run.key(), contractId);
        if (pinned.isPresent()
                && expectedFingerprint != null
                && expectedFingerprint.equals(pinned.get().fingerprint())) {
            return null;
        }
        if (registered.isEmpty() && pinned.isEmpty()) {
            return rejected(
                    "OUTPUT_CONTRACT_MISSING",
                    "OutputContract '" + contractId + "' is not registered in this runtime",
                    true);
        }
        return rejected(
                "OUTPUT_CONTRACT_MISMATCH",
                "OutputContract fingerprint mismatch for '" + contractId + "'",
                true);
    }

    /** Builds a rejected result with a consistent code, reason, and terminality flag. */
    private static RecoveryValidationResult.Rejected rejected(
            String code, String reason, boolean terminal) {
        return new RecoveryValidationResult.Rejected(code, reason, terminal);
    }

    /** Bounds and redacts resolver diagnostics before they enter recovery logs or results. */
    private static String safeMessage(Throwable error) {
        String raw = error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
        return SensitiveDataSanitizer.sanitizeDiagnostic(raw, MAX_DIAGNOSTIC_CHARS);
    }
}
