<!-- @author kongweiguang -->

# Ja 1.0 HITL, Durability & Graceful Drain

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

## 2. Durable Cancellation & Lease Renewal

```java
// Returns CancelResult(state, newlyRequested, terminal).
// Handle CANCEL_REQUESTED separately from terminal CANCELLED.
CancelResult cancel = store.requestCancel(new CancelRequest(runKey, "cancel-op-1", "operator", "user cancel"));
```

- `renew(...)` returns **`RenewResult`** with `LeaseStatus`: `RENEWED`, `CANCEL_REQUESTED`, or `FENCE_LOST`.
- During `CANCEL_REQUESTED`, leases stay renewed so confirmed non-`SAFE` tool results can commit before closing.

## 3. Admission Unknown (`C0409`) & Tool Unknown (`B0400`)

- **`C0409` (`RUN_ADMISSION_OUTCOME_UNKNOWN`)**: Never switch `operationKey`. Query the original `operationKey` to reconcile whether admission succeeded.
- **`B0400` (`RUN_OUTCOME_UNKNOWN`)**: Never silently replay. Verify downstream truth, then call `session.resolveUnknownOutcome(new OutcomeResolutionRequest(runKey, batchId, callIndex, expectedRunRevision, OutcomeDisposition.CONFIRM_SUCCEEDED, actor, reason, opKey, confirmedResult))`.

## 4. Two-Phase Graceful Drain

```java
// Transitions RuntimeState: RUNNING -> DRAINING -> CLOSING -> CLOSED
DrainResult drained = runtime.drain(Duration.ofSeconds(15));
runtime.close();
```
