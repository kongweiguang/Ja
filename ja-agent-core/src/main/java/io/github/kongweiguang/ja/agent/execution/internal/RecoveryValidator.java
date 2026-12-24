/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.execution.RecoveryValidationResult;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Single pre-claim recovery validator shared across every resume and background recovery path.
 *
 * <p>Evaluating run state, checkpoint alignment, profile drift, model/tool permissions, and
 * structured-output contract fingerprints before calling {@code claim(...)} prevents wasted
 * ownership leases and eliminates divergence between approval and crash recovery paths.
 *
 * @author kongweiguang
 */
public final class RecoveryValidator {
    private final Function<String, Optional<RunProfile>> profileResolver;
    private final Function<RunProfile, String> profileFingerprint;
    private final Function<String, Optional<OutputContract<?>>> contractResolver;
    private final Predicate<ModelRef> modelRegistered;
    private final Predicate<String> toolAllowed;
    private final BiFunction<RunKey, String, Optional<OutputContract<?>>> pinnedContractResolver;

    /**
     * Creates a validator with all runtime registry and permission predicates explicit.
     *
     * @param profileResolver resolves active server-registered profiles by identifier
     * @param profileFingerprint optional deterministic fingerprint calculator matching admission
     * @param contractResolver resolves registered structured-output contracts by identifier
     * @param modelRegistered returns whether a candidate model route is currently registered
     * @param toolAllowed optional top-level runtime predicate verifying tool availability/permission
     */
    public RecoveryValidator(
            Function<String, Optional<RunProfile>> profileResolver,
            Function<RunProfile, String> profileFingerprint,
            Function<String, Optional<OutputContract<?>>> contractResolver,
            Predicate<ModelRef> modelRegistered,
            Predicate<String> toolAllowed) {
        this(profileResolver, profileFingerprint, contractResolver, modelRegistered, toolAllowed, null);
    }

    /**
     * Creates a validator with a same-runtime fallback for contracts pinned to local run observers.
     *
     * <p>The registry remains first choice; the scoped fallback is consulted only when the contract
     * is absent there, keeping cross-process recovery registry-only.
     *
     * @param profileResolver resolves active server-registered profiles by identifier
     * @param profileFingerprint optional deterministic fingerprint calculator matching admission
     * @param contractResolver resolves registered structured-output contracts by identifier
     * @param modelRegistered returns whether a candidate model route is currently registered
     * @param toolAllowed optional top-level runtime predicate verifying tool availability/permission
     * @param pinnedContractResolver resolves a matching contract from the local observer for one run
     */
    public RecoveryValidator(
            Function<String, Optional<RunProfile>> profileResolver,
            Function<RunProfile, String> profileFingerprint,
            Function<String, Optional<OutputContract<?>>> contractResolver,
            Predicate<ModelRef> modelRegistered,
            Predicate<String> toolAllowed,
            BiFunction<RunKey, String, Optional<OutputContract<?>>> pinnedContractResolver) {
        this.profileResolver = Objects.requireNonNull(profileResolver, "profileResolver");
        this.profileFingerprint = profileFingerprint;
        this.contractResolver = Objects.requireNonNull(contractResolver, "contractResolver");
        this.modelRegistered = Objects.requireNonNull(modelRegistered, "modelRegistered");
        this.toolAllowed = toolAllowed == null ? name -> true : toolAllowed;
        this.pinnedContractResolver = pinnedContractResolver == null
                ? (runKey, contractId) -> Optional.empty()
                : pinnedContractResolver;
    }

    /** Creates a validator without explicit profile fingerprint or runtime tool predicate overrides. */
    public RecoveryValidator(
            Function<String, Optional<RunProfile>> profileResolver,
            Function<String, Optional<OutputContract<?>>> contractResolver,
            Predicate<ModelRef> modelRegistered) {
        this(profileResolver, null, contractResolver, modelRegistered, null);
    }

    /**
     * Validates recovery eligibility using the stored run's current revision as expected revision.
     *
     * @param run durable run record to validate
     * @param checkpoint latest durable checkpoint for {@code run}, nullable only when {@code ACCEPTED}
     * @param session current session header snapshot
     * @param openSuspension open suspension batch for {@code run}, required when {@code SUSPENDED}
     * @return {@link RecoveryValidationResult.Valid} or a structured rejection with terminal flag
     */
    public RecoveryValidationResult validate(
            StoredRun run,
            RunCheckpoint checkpoint,
            SessionSnapshot session,
            SuspensionBatch openSuspension) {
        Objects.requireNonNull(run, "run");
        return validate(run, checkpoint, session, run.revision(), openSuspension);
    }

    /**
     * Validates recovery eligibility against an explicit expected revision before ownership claim.
     *
     * @param run durable run record to validate
     * @param checkpoint latest durable checkpoint for {@code run}, nullable only when {@code ACCEPTED}
     * @param session current session header snapshot
     * @param expectedRevision optimistic revision expected on both run and checkpoint
     * @param openSuspension open suspension batch for {@code run}, required when {@code SUSPENDED}
     * @return {@link RecoveryValidationResult.Valid} or a structured rejection with terminal flag
     */
    public RecoveryValidationResult validate(
            StoredRun run,
            RunCheckpoint checkpoint,
            SessionSnapshot session,
            long expectedRevision,
            SuspensionBatch openSuspension) {
        return validate(run, checkpoint, session, expectedRevision, openSuspension, contractResolver);
    }

    /**
     * Validates recovery using an optional live-handle contract fallback for same-runtime resumes.
     *
     * <p>The immutable runtime registry remains authoritative when it has the id; the fallback only
     * permits a pinned observer's original contract to finish its own in-flight run.
     *
     * @param run durable run record to validate
     * @param checkpoint latest durable checkpoint for {@code run}, nullable only when {@code ACCEPTED}
     * @param session current session header snapshot
     * @param expectedRevision optimistic revision expected on both run and checkpoint
     * @param openSuspension open suspension batch for {@code run}, required when {@code SUSPENDED}
     * @param effectiveContractResolver resolves the registered contract or pinned observer fallback
     * @return {@link RecoveryValidationResult.Valid} or a structured rejection with terminal flag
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
        RecoveryValidationResult profileResult = validateProfile(run, snapshot);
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

    /** Allows {@code ACCEPTED}, {@code RUNNING}, {@code CANCEL_REQUESTED}, and {@code SUSPENDED} with {@code READY}/{@code CANCELLED} batch. */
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

    /** Ensures suspended runs resume only when their open suspension batch is {@code READY} or {@code CANCELLED}. */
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
                            + "' is in state " + openSuspension.state() + " and not READY or CANCELLED",
                    false);
        }
        return null;
    }

    /** Verifies checkpoint existence, run identity, session tree tip, and optimistic revision. */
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

    /** Verifies tenant binding, profile fingerprint drift, candidate model routes, and tool ceilings. */
    private RecoveryValidationResult validateProfile(StoredRun run, RunProfileSnapshot snapshot) {
        if (!snapshot.sessionKey().equals(run.sessionKey())) {
            return rejected(
                    "PROFILE_TENANT_MISMATCH",
                    "Frozen profile session key does not match run session key",
                    true);
        }
        Optional<RunProfile> activeOpt = profileResolver.apply(snapshot.profileId());
        if (activeOpt.isEmpty()) {
            return rejected(
                    "PROFILE_MISSING",
                    "Run profile '" + snapshot.profileId() + "' is not registered",
                    true);
        }
        RunProfile activeProfile = activeOpt.get();
        if (profileFingerprint != null) {
            String activeFingerprint = profileFingerprint.apply(activeProfile);
            if (!Objects.equals(snapshot.fingerprint(), activeFingerprint)) {
                return rejected(
                        "PROFILE_FINGERPRINT_MISMATCH",
                        "Run profile '" + snapshot.profileId()
                                + "' fingerprint changed since admission",
                        true);
            }
        }
        for (ModelRef candidate : snapshot.candidateModels()) {
            if (!activeProfile.isModelAllowed(candidate)) {
                return rejected(
                        "MODEL_NOT_ALLOWED",
                        "Candidate model '" + candidate.model()
                                + "' is no longer permitted by profile '" + snapshot.profileId() + "'",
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
        if (!activeProfile.allowedTools().isEmpty() && snapshot.allowedTools().isEmpty()) {
            return rejected(
                    "TOOL_PERMISSION_CHANGED",
                    "Active profile narrowed tool allowlist below the frozen snapshot",
                    true);
        }
        for (String toolName : snapshot.allowedTools()) {
            if (!activeProfile.isToolAllowed(toolName) || !toolAllowed.test(toolName)) {
                return rejected(
                        "TOOL_PERMISSION_CHANGED",
                        "Tool '" + toolName + "' is no longer permitted for recovery",
                        true);
            }
        }
        if (!activeProfile.mcpServerIds().isEmpty()) {
            if (snapshot.mcpServerIds().isEmpty()) {
                return rejected(
                        "MCP_PERMISSION_CHANGED",
                        "Active profile narrowed MCP server allowlist below the frozen snapshot",
                        true);
            }
            for (String serverId : snapshot.mcpServerIds()) {
                if (!activeProfile.mcpServerIds().contains(serverId)) {
                    return rejected(
                            "MCP_PERMISSION_CHANGED",
                            "MCP server '" + serverId + "' is no longer permitted for recovery",
                            true);
                }
            }
        }
        return null;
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
}
