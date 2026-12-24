<!-- @author kongweiguang -->

# Ja 0.3.4 HITL, Durability & Graceful Drain

## 1. Bounded, Terminal-Aware Approval Resume Loop

Never block on `run.result().join()` before answering a suspended batch.

```java
AgentRun<String> run = session.prompt("Refund order ORD-1024 for 128.00");
CompletableFuture<AgentResult<String>> resultFuture = run.result().toCompletableFuture();
Instant deadline = Instant.now().plus(Duration.ofMinutes(2));

while (!resultFuture.isDone() && !run.state().isTerminal()) {
    if (!Instant.now().isBefore(deadline)) {
        run.abort("Timed out waiting for approval");
        throw new TimeoutException("Run did not finish before deadline: " + run.runId());
    }
    boolean handled = false;
    Optional<SuspensionBatch> open = session.openSuspension(run.runId());
    if (open.isPresent() && open.get().state() == SuspensionState.OPEN) {
        SuspensionBatch batch = open.get();
        long revision = batch.revision();
        for (SuspensionItem item : batch.items()) {
            if (item.state() == ItemState.PENDING && item.request() instanceof ApprovalRequest approval) {
                var submitted = session.submitSuspension(
                        run.runId(), batch.batchId(),
                        new SuspensionSubmission(
                                item.itemId(), revision, "approve-" + item.itemId(),
                                "operator-alice", new ApprovalAnswer(true, "Approved " + approval.toolName())));
                revision = submitted.batch().revision();
                handled = true;
            }
        }
    }
    if (!handled) {
        Thread.sleep(50L);
    }
}
long remainMs = Math.max(1L, Duration.between(Instant.now(), deadline).toMillis());
AgentResult<String> result = resultFuture.get(remainMs, TimeUnit.MILLISECONDS);
```

## 2. Interactive `ask_user` (`InputRequest` + `InputSubmission`) & `ApprovalPolicy`

`ask_user` is enabled by default (disable via `.enableAskUserTool(false)`). When `item.request() instanceof InputRequest req`, validate/render `req.schema()` and resume with `InputSubmission`:

```java
JsonObject formValues = JsonObject.builder()
        .put("environment", "staging")
        .put("confirmBackup", true)
        .build();
session.submitSuspension(runId, batch.batchId(), new SuspensionSubmission(
        item.itemId(), batch.revision(), "input-" + item.itemId(),
        "user-42", new InputSubmission(formValues)));

// Custom ApprovalPolicy (default 24h timeout, strict metadata projector, policyRevision="v1"):
ApprovalPolicy policy = new ApprovalPolicy(
        Duration.ofHours(12),
        DefaultApprovalArgumentProjector.strictDefault(),
        "v2",
        Map.of("refund_order", Duration.ofHours(2)),
        Set.of("refund_order"));
```

Mandatory approvals (`@JaTool(requiresApproval = true)` or `ApprovalPolicy.requiredTools`) can **never** be bypassed by `AskInput`, `ask_user`, or `wait_subtasks`.

## 3. Durable Cancellation & Lease Renewal

```java
// Returns CancelResult(runKey, state, newlyRequested, terminal).
// state() is the durable lifecycle state (remains RUNNING while cancel intent is persisted);
// StoredRun.effectiveState() projects CANCEL_REQUESTED; newlyRequested() reports fresh intent;
// terminal() reports whether the run reached a terminal state.
CancelResult cancel = session.cancel(runId, new CancelRequest(runKey, "cancel-op-1", "operator", "user cancel"));
CancelResult childCancel = session.cancelChild(parentRunId, childRunId, new CancelRequest(childRunKey, "cancel-child-1", "operator", "abort child"));
RunState effective = storedRun.effectiveState(); // surfaces CANCEL_REQUESTED when non-terminal with durable cancel intent
RunStateSummary summary = store.summarizeRunStates(); // activeRuns, waitingRuns, unknownOutcomeRuns, estimatedCostByCurrency (totalEstimatedCost() is null for mixed currencies)
```

- `renew(...)` returns **`RenewResult`** with `LeaseStatus`: `RENEWED`, `CANCEL_REQUESTED`, or `FENCE_LOST`.
- During `CANCEL_REQUESTED`, leases stay renewed so confirmed non-`SAFE` tool results can commit before closing.

## 4. Admission Unknown (`C0409`) & Tool Unknown (`B0400`)

- **`C0409` (`RUN_ADMISSION_OUTCOME_UNKNOWN`)**: Never switch `operationKey`. Query the original `operationKey` to reconcile whether admission succeeded.
- **`B0400` (`RUN_OUTCOME_UNKNOWN`)**: Never silently replay. Verify downstream truth, then resolve via `OutcomeDisposition` (`CONFIRM_SUCCEEDED`, `CONFIRM_FAILED`, `AUTHORIZE_RETRY`, or `TERMINATE_RUN`):

```java
session.resolveUnknownOutcome(new OutcomeResolutionRequest(
        runKey,
        batchId,
        callIndex,
        expectedRunRevision,
        OutcomeDisposition.CONFIRM_SUCCEEDED, // CONFIRM_FAILED | AUTHORIZE_RETRY | TERMINATE_RUN
        "operator-alice",
        "Verified refund settled in payment ledger",
        "resolve-op-1",
        ToolResult.text("refunded ORD-1024")));
```

## 5. Two-Phase Graceful Drain

```java
// Transitions RuntimeState: RUNNING -> DRAINING -> CLOSING -> CLOSED
DrainResult drained = runtime.drain(Duration.ofSeconds(15));
runtime.close();
```
