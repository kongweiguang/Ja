<!-- @author kongweiguang -->

# Ja 1.0 Spring Boot 3.5 & Solon 4.1 Starters + Reconnectable SSE

## 1. Production YAML (`application.yml` / `app.yml`)

```yaml
ja:
  agent:
    model:
      provider: deepseek
      name: deepseek-chat
      api: openai-completions
      endpoint: https://api.deepseek.com/v1/chat/completions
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
      cost-policy: track-if-available # auto-promoted to REQUIRE_PRICING when max-cost is set
```

## 2. Spring Boot 3.5 Split Controller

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

## 3. Solon 4.1 Split Controller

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

## 4. SSE Protocol & Spring/Solon Differences

- `Last-Event-ID` format: `journalCursor:streamEpoch:liveSequence`. Wire frames carry `deliveryMode: REPLAY | LIVE`.
- On `event: stream.gap`, clients should fetch a fresh run snapshot and reconnect.
- Spring Boot Actuator exposes **`JaAgentHealthIndicator`** reflecting `RuntimeState`.
- Solon differences vs Spring Boot: `compaction.output-reserve-tokens=4096` (vs `8192`), `observability.allowed-providers` includes `google`, `prompt-cache.cache-*` defaults to `null` (vs `false`).
