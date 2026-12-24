<!-- @author kongweiguang -->

# Ja 0.3.3 Spring Boot 3.5 & Solon 4.1 Starters + Reconnectable SSE

## 1. Dependency, `-parameters` & Jackson 2 Baseline

- Ja pins **Jackson `2.19.4`** (Maven Enforcer bans `tools.jackson.core:*`, `com.openai:*`, and `com.anthropic:*`) to stay aligned with Spring Boot `3.5.14`, Solon `4.1.1`, and NetworkNT `1.5.9`. Jackson is isolated behind `JsonCodec` and domain `JsonValue`.
- For logging, core libraries depend only on `slf4j-api`; applications should include a binding such as `logback-classic` (note that `ja-agent-core` also depends on `jackson-datatype-jdk8` for `Optional<T>` support).
- `spring-boot-starter-parent` (Spring Boot 3.x) enables `-parameters` automatically; **Solon / standalone Maven / Gradle projects must enable `-parameters` explicitly**.

## 2. Production YAML (`application.yml` / `app.yml`)

```yaml
ja:
  agent:
    model:
      provider: deepseek # label only; defaults to null and is inferred from api
      name: deepseek-chat
      api: openai-completions
      base-url: ${JA_LLM_BASE_URL} # required for third-party vendors like DeepSeek; obsolete endpoint/model-endpoint keys fail fast at startup
      credential-id: DEEPSEEK_API_KEY # default is null (ModelRouteResolver handles official origins)
      temperature: 0.2
    store:
      type: jdbc # MEMORY (default) | JSONL | JDBC (requires ja-agent-store-jdbc + DataSource)
      auto-install-schema: false # verify schema at startup; install DDL explicitly in prod
    # auto-recovery: omitted/null defaults to true for JDBC, false otherwise
    sse:
      max-timeout: 10m
    http:
      connect-timeout: 10s
      read-timeout: 120s
      write-timeout: 30s
      max-requests: 128
      max-requests-per-host: 64
      max-idle-connections: 16
      keep-alive-duration: 5m
    pending-queue:
      max-items: 64
      max-bytes: 2097152
    budget:
      cost-policy: track-if-available # auto-promoted to REQUIRE_PRICING when max-cost-amount and max-cost-currency are set
      # max-cost-amount: 1.00
      # max-cost-currency: USD
```

Dedicated compaction summary routes use `ja.agent.compaction.summary.model-base-url` alongside `model-provider`, `model-name`, `model-api`, `model-credential-id`, and `model-anonymous`. Only **4 built-in wire protocols** (`openai-completions`, `openai-responses`, `anthropic-messages`, `google-gemini`) plus `mock` are supported; vendors/gateways pass `base-url` to the matching protocol. Removed keys `ja.agent.model.endpoint`, `ja.agent.compaction.summary.model-endpoint`, and `ja.agent.compaction.summary.modelEndpoint` fail fast at startup. For keyless local Ollama/vLLM endpoints, call `ModelRef.withoutCredential()` explicitly in Java or set `anonymous: true` in YAML (never combine `anonymous: true` with an inline `api-key` or explicit `credential-id`):

```yaml
ja:
  agent:
    model:
      api: openai-completions
      name: qwen3
      base-url: http://localhost:11434/v1
      anonymous: true
    compaction:
      summary:
        model-api: openai-completions
        model-name: qwen3
        model-base-url: http://localhost:11434/v1
        model-anonymous: true
```

## 3. Spring Boot 3.5 Split Controller

Never collapse run creation and SSE streaming into one `POST /chat` endpoint — split `POST /runs` (idempotent by `operationKey`) from `GET /runs/{runId}/events` (reconnectable `Last-Event-ID`).

```java
@RestController
public class RunController {
    private final AgentRuntime runtime;
    private final AgentSseBridge sseBridge;

    public RunController(AgentRuntime runtime, AgentSseBridge sseBridge) {
        this.runtime = runtime;
        this.sseBridge = sseBridge;
    }

    public record CreateRunRequest(String sessionId, String prompt, String operationKey) {}
    public record CreateRunResponse(String sessionId, String runId, String state) {}

    @PostMapping("/runs")
    public ResponseEntity<CreateRunResponse> createRun(@RequestBody CreateRunRequest request) {
        SessionKey key = new SessionKey("tenant-acme", "user-42", request.sessionId());
        AgentRun<String> run = runtime.openSession(key).start(RunRequest.<String>builder()
                .text(request.prompt())
                .operationKey(request.operationKey())
                .build());
        return ResponseEntity.accepted().body(new CreateRunResponse(run.sessionId(), run.runId(), run.state().name()));
    }

    @GetMapping(path = "/runs/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamRun(
            @PathVariable String runId,
            @RequestParam String sessionId,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId) {
        RunKey runKey = new RunKey(new SessionKey("tenant-acme", "user-42", sessionId), runId);
        return sseBridge.bridge(runKey, lastEventId, Duration.ofMinutes(5));
    }
}
```

## 4. Solon 4.1 Split Controller

Use `org.noear.solon.web.sse.SseEmitter` (optional `org.noear:solon-web-sse:4.1.1`) and `io.github.kongweiguang.ja.agent.solon.web.AgentSseBridge`.

```java
@Controller
public class RunController {
    @Inject private AgentRuntime runtime;
    @Inject private AgentSseBridge sseBridge;

    public record CreateRunRequest(String sessionId, String prompt, String operationKey) {}
    public record CreateRunResponse(String sessionId, String runId, String state) {}

    @Post @Mapping("/runs")
    public CreateRunResponse createRun(@Body CreateRunRequest request) {
        SessionKey key = new SessionKey("tenant-acme", "user-42", request.sessionId());
        AgentRun<String> run = runtime.openSession(key).start(RunRequest.<String>builder()
                .text(request.prompt()).operationKey(request.operationKey()).build());
        return new CreateRunResponse(run.sessionId(), run.runId(), run.state().name());
    }

    @Get @Mapping("/runs/{runId}/events")
    public SseEmitter streamRun(@Path("runId") String runId, @Param("sessionId") String sessionId, @Header("Last-Event-ID") String lastEventId) {
        return sseBridge.bridge(new RunKey(new SessionKey("tenant-acme", "user-42", sessionId), runId), lastEventId, Duration.ofMinutes(5));
    }
}
```

## 5. SSE Protocol & Spring/Solon Differences

- `Last-Event-ID` format: `journalCursor:streamEpoch:liveSequence`. `EventDelivery.parseCursor` accepts both dual cursors (`j:e:l`) and plain non-negative journal sequences (mapped to `new DeliveryCursor(journalCursor, 0L, 0L)`). Wire frames carry `deliveryMode: REPLAY | LIVE`.
- On `event: stream.gap`, clients should fetch a fresh run snapshot and reconnect.
- Disconnecting or timing out an SSE connection **never** aborts the background `AgentRun`.
- Spring Boot Actuator exposes **`JaAgentHealthIndicator`** reflecting `RuntimeState`, including `Supplier<AgentRuntime>` constructors for hot-swapped runtimes (reporting `DOWN` with `runtimeState: UNAVAILABLE` if the supplier returns `null`).
- For shared/hot-swapped runtimes, wrap host-managed extensions with **`AgentExtension.borrowed(extension)`** (preserves `name()`, `snapshot()`, and `onSnapshotChanged(Runnable)` with `ResourceOwnership.BORROWED` and no-op `close()`) and pass a shared delivery engine via **`AgentRuntime.Builder.eventDelivery(EventDelivery)`** (inherits `streamEpoch()` without closing it on runtime shutdown).
- `RuntimeSettings` carries `provider`, `credentialId`, and `anonymous` fields (rejecting contradictory `anonymous` with inline `apiKey` or explicit `credentialId`), and custom providers override `ModelProvider.requiresCredential(ModelRef)` (returning `false` in `AbstractStreamingProvider` for `mock` or `model.isAnonymous()`).
- Solon differences vs Spring Boot: `compaction.output-reserve-tokens=4096` (vs `8192`), `prompt-cache.cache-*` defaults to `null` (vs `false`).
- Both starters default `observability.allowed-providers` to `["openai", "anthropic", "google", "mock"]`.
