/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.infrastructure;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.domain.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.ai.domain.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.mcp.domain.McpCallResult;
import io.github.kongweiguang.ja.mcp.domain.McpClient;
import io.github.kongweiguang.ja.mcp.domain.McpServerConfig;
import io.github.kongweiguang.ja.mcp.domain.McpServerStatus;
import io.github.kongweiguang.ja.mcp.domain.McpToolDescriptor;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MCP 2025-03-26 Streamable HTTP client built on the shared HTTP and JSON ports.
 *
 * <p>The client owns request correlation and session state, while {@link McpResponseDecoder} owns
 * wire-format decoding. Its default streaming strategy composes {@link OkHttpTransport}; injected
 * transports remain replaceable. A failed optional server never requires changes to the agent core.
 *
 * @author kongweiguang
 */
public final class StreamableHttpMcpClient implements McpClient {
    /** Protocol revision implemented by this client. */
    public static final String PROTOCOL_VERSION = "2025-03-26";

    private static final Logger LOGGER = LoggerFactory.getLogger(StreamableHttpMcpClient.class);
    private static final String JSON_MEDIA_TYPE = "application/json";
    private static final String SSE_MEDIA_TYPE = "text/event-stream";
    private static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final String PROTOCOL_HEADER = "MCP-Protocol-Version";
    private static final int MAX_ERROR_BODY_CHARS = 256;
    private static final int MAX_LIST_PAGES = 1_000;

    private final McpServerConfig config;
    private final HttpTransport transport;
    private final JsonCodec codec;
    private final McpResponseDecoder decoder;
    private final ExecutorService executor;
    private final boolean ownsTransport;
    private final AtomicLong requestIds = new AtomicLong(1);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object lifecycleLock = new Object();
    private final Object activeLock = new Object();
    private final Map<CancellationTokenSource, CompletableFuture<HttpResponseSpec>> activeRequests =
            new ConcurrentHashMap<>();

    private volatile boolean initialized;
    private volatile String sessionId;
    private volatile String protocolVersion = PROTOCOL_VERSION;

    /** Creates a client with an owned OkHttp transport and the default Jackson codec. */
    public StreamableHttpMcpClient(McpServerConfig config) {
        this(config, new JacksonJsonCodec());
    }

    /** Creates a client with an owned OkHttp transport and a caller-supplied codec. */
    public StreamableHttpMcpClient(McpServerConfig config, JsonCodec codec) {
        this(config, defaultTransport(config, codec), codec, true);
    }

    /** Creates a client with an injected transport and the default Jackson codec. */
    public StreamableHttpMcpClient(McpServerConfig config, HttpTransport transport) {
        this(config, transport, new JacksonJsonCodec(), false);
    }

    /**
     * Creates a client with explicit ports; injected transport lifecycle remains with its caller.
     *
     * @param config server connection and timeout policy
     * @param transport shared HTTP transport port
     * @param codec shared JSON codec port
     */
    public StreamableHttpMcpClient(McpServerConfig config, HttpTransport transport, JsonCodec codec) {
        this(config, transport, codec, false);
    }

    /** Freezes the client ports and creates a virtual-thread executor for bounded transport waits. */
    private StreamableHttpMcpClient(
            McpServerConfig config, HttpTransport transport, JsonCodec codec, boolean ownsTransport) {
        this.config = Objects.requireNonNull(config, "config");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.decoder = new McpResponseDecoder(codec);
        this.ownsTransport = ownsTransport;
        validateEndpoint(config.endpoint());
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    /** Returns the immutable configuration associated with this client. */
    public McpServerConfig config() {
        return config;
    }

    /** Returns the current session identifier for diagnostics without exposing mutable state. */
    public String sessionId() {
        return sessionId;
    }

    /** Returns whether the initialize handshake and initialized notification have completed. */
    public boolean isInitialized() {
        return initialized;
    }

    /** Performs an idempotent initialize handshake followed by notifications/initialized. */
    @Override
    public void initialize(CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        synchronized (lifecycleLock) {
            ensureOpen();
            cancellation.throwIfCancelled();
            if (initialized) {
                return;
            }
            sessionId = null;
            protocolVersion = PROTOCOL_VERSION;
            JsonObject params = JsonObject.builder()
                    .put("protocolVersion", PROTOCOL_VERSION)
                    .put("capabilities", JsonObject.empty())
                    .put("clientInfo", JsonObject.builder()
                            .put("name", "Ja Agent MCP")
                            .put("version", "1.0.0")
                            .build())
                    .build();
            try {
                JsonObject response = requestEnvelope("initialize", params, cancellation, false);
                JsonObject result = decoder.resultObject(response, "initialize");
                String negotiatedVersion = decoder.optionalString(result, "protocolVersion");
                if (negotiatedVersion != null && !negotiatedVersion.isBlank()) {
                    protocolVersion = negotiatedVersion;
                }
                notify("notifications/initialized", null, cancellation);
                ensureOpen();
                initialized = true;
            } catch (RuntimeException error) {
                initialized = false;
                sessionId = null;
                protocolVersion = PROTOCOL_VERSION;
                throw error;
            }
        }
    }

    /** Discovers tools after ensuring initialization and follows nextCursor pagination safely. */
    @Override
    public List<McpToolDescriptor> listTools(CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        ensureInitialized(cancellation);
        List<McpToolDescriptor> tools = new ArrayList<>();
        Set<String> cursors = new HashSet<>();
        String cursor = null;
        int pages = 0;
        do {
            cancellation.throwIfCancelled();
            JsonObject params = cursor == null
                    ? JsonObject.empty()
                    : JsonObject.builder().put("cursor", cursor).build();
            JsonObject response = requestEnvelope("tools/list", params, cancellation, true);
            JsonObject result = decoder.resultObject(response, "tools/list");
            JsonValue value = result.get("tools");
            if (!(value instanceof JsonArray array)) {
                throw JaException.protocolError("MCP tools/list result is missing a tools array");
            }
            for (JsonValue tool : array.values()) {
                tools.add(decoder.toolDescriptor(tool));
            }
            String nextCursor = decoder.optionalString(result, "nextCursor");
            cursor = nextCursor == null || nextCursor.isBlank() ? null : nextCursor;
            if (cursor != null && !cursors.add(cursor)) {
                throw JaException.protocolError("MCP tools/list returned a repeated nextCursor");
            }
            pages++;
            if (pages >= MAX_LIST_PAGES && cursor != null) {
                throw JaException.protocolError("MCP tools/list exceeded the pagination safety limit");
            }
        } while (cursor != null);
        return List.copyOf(tools);
    }

    /** Calls a remote tool after ensuring initialization and preserves tool-level isError results. */
    @Override
    public McpCallResult callTool(
            String toolName, JsonObject arguments, CancellationToken cancellation) {
        Objects.requireNonNull(toolName, "toolName");
        Objects.requireNonNull(arguments, "arguments");
        Objects.requireNonNull(cancellation, "cancellation");
        if (toolName.isBlank()) {
            throw JaException.invalidArgument("MCP tool name cannot be blank");
        }
        ensureInitialized(cancellation);
        JsonObject params = JsonObject.builder()
                .put("name", toolName)
                .put("arguments", arguments)
                .build();
        JsonObject response = requestEnvelope("tools/call", params, cancellation, true);
        return decoder.callResult(
                decoder.resultObject(response, "tools/call"), config.id(), toolName);
    }

    /** Probes initialization and discovery, converting ordinary server failures into a status snapshot. */
    @Override
    public McpServerStatus probe(CancellationToken cancellation) {
        Objects.requireNonNull(cancellation, "cancellation");
        try {
            initialize(cancellation);
            List<McpToolDescriptor> tools = listTools(cancellation);
            return new McpServerStatus(
                    config.id(), config.endpoint(), true, tools.size(), null, Instant.now());
        } catch (RuntimeException error) {
            if (cancellation.isCancelled()) {
                cancellation.throwIfCancelled();
            }
            if (error instanceof JaException jaException
                    && jaException.errorCode() == JaErrorCode.CANCELLED) {
                throw jaException;
            }
            return new McpServerStatus(
                    config.id(),
                    config.endpoint(),
                    false,
                    0,
                    safeMessage(error),
                    Instant.now());
        }
    }

    /** Closes the wait executor and only the transport created by this client itself. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        initialized = false;
        sessionId = null;
        Map<CancellationTokenSource, CompletableFuture<HttpResponseSpec>> requests;
        synchronized (activeLock) {
            requests = new LinkedHashMap<>(activeRequests);
            activeRequests.clear();
        }
        requests.forEach((cancellation, outcome) -> {
            cancellation.cancel("MCP client closed");
            outcome.cancel(true);
        });
        executor.shutdownNow();
        if (ownsTransport && transport instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception error) {
                LOGGER.warn("Failed to close MCP HTTP transport for server {}", config.id(), error);
            }
        }
    }

    /** Ensures a lazy operation has a valid handshake before putting a request on the wire. */
    private void ensureInitialized(CancellationToken cancellation) {
        ensureOpen();
        if (!initialized) {
            initialize(cancellation);
        }
    }

    /** Writes one JSON-RPC request and decodes its correlated response. */
    private JsonObject requestEnvelope(
            String method, JsonObject params, CancellationToken cancellation, boolean includeProtocol) {
        ensureOpen();
        cancellation.throwIfCancelled();
        long requestId = requestIds.getAndIncrement();
        JsonObject payload = JsonObject.builder()
                .put("jsonrpc", "2.0")
                .put("id", requestId)
                .put("method", method)
                .put("params", params)
                .build();
        HttpResponseSpec response;
        try {
            response = executeRequest(payload, cancellation, includeProtocol);
            ensureSuccessful(response);
            captureSession(response);
        } catch (JaException error) {
            throw translateSessionFailure(error);
        }
        JsonObject decoded = decoder.decode(response, requestId);
        if (decoded == null) {
            throw JaException.protocolError("MCP response did not contain request id " + requestId);
        }
        return decoded;
    }

    /** Writes one JSON-RPC notification and accepts the specification's empty 202/204 acknowledgement. */
    private void notify(String method, JsonObject params, CancellationToken cancellation) {
        ensureOpen();
        cancellation.throwIfCancelled();
        JsonObject.Builder payload = JsonObject.builder()
                .put("jsonrpc", "2.0")
                .put("method", method);
        if (params != null) {
            payload.put("params", params);
        }
        try {
            HttpResponseSpec response = executeRequest(payload.build(), cancellation, true);
            ensureSuccessful(response);
            captureSession(response);
        } catch (JaException error) {
            throw translateSessionFailure(error);
        }
    }

    /** Executes a transport call on a virtual thread so timeout and caller cancellation can win the race. */
    private HttpResponseSpec executeRequest(
            JsonObject payload, CancellationToken cancellation, boolean includeProtocol) {
        HttpRequestSpec request = new HttpRequestSpec(
                config.endpoint(),
                "POST",
                requestHeaders(includeProtocol),
                codec.toJson(payload));
        CancellationTokenSource requestCancellation = new CancellationTokenSource();
        CompletableFuture<HttpResponseSpec> outcome = new CompletableFuture<>();
        AutoCloseable parentRegistration = cancellation.onCancel(() -> {
            requestCancellation.cancel(cancellation.reason());
            outcome.cancel(true);
        });
        try {
            registerActiveRequest(requestCancellation, outcome);
            cancellation.throwIfCancelled();
            executor.execute(() -> {
                try {
                    outcome.complete(transport.execute(request, requestCancellation));
                } catch (Throwable error) {
                    outcome.completeExceptionally(error);
                }
            });
            if (cancellation.isCancelled()) {
                outcome.cancel(true);
            }
            return outcome.get(timeoutNanos(config.timeout()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            requestCancellation.cancel("MCP request timed out");
            outcome.cancel(true);
            throw JaException.networkTimeout(
                    "MCP request timed out after " + config.timeout(), error);
        } catch (InterruptedException error) {
            requestCancellation.cancel("MCP request interrupted");
            outcome.cancel(true);
            Thread.currentThread().interrupt();
            throw JaException.cancelled("MCP request was interrupted", error);
        } catch (CancellationException error) {
            requestCancellation.cancel(cancellation.reason());
            String reason = cancellation.reason();
            throw JaException.cancelled(reason == null ? "MCP request was cancelled" : reason, error);
        } catch (ExecutionException error) {
            Throwable cause = unwrap(error);
            if (cause instanceof JaException jaException) {
                throw jaException;
            }
            if (cancellation.isCancelled()) {
                throw JaException.cancelled(cancellation.reason(), cause);
            }
            throw JaException.providerError(
                    "MCP HTTP transport failed: " + safeMessage(cause), true, null, cause);
        } catch (RuntimeException error) {
            if (error instanceof JaException jaException) {
                throw jaException;
            }
            if (cancellation.isCancelled()) {
                throw JaException.cancelled(cancellation.reason(), error);
            }
            throw JaException.providerError(
                    "MCP HTTP transport failed: " + safeMessage(error), true, null, error);
        } finally {
            activeRequests.remove(requestCancellation);
            closeRegistration(parentRegistration);
            requestCancellation.close();
        }
    }

    /** Registers an in-flight call atomically with the closed check so close cannot miss it. */
    private void registerActiveRequest(
            CancellationTokenSource cancellation, CompletableFuture<HttpResponseSpec> outcome) {
        synchronized (activeLock) {
            ensureOpen();
            activeRequests.put(cancellation, outcome);
        }
    }

    /** Builds protocol-controlled headers without allowing custom headers to forge session state. */
    private Map<String, String> requestHeaders(boolean includeProtocol) {
        Map<String, String> headers = new LinkedHashMap<>(config.headers());
        setHeader(headers, "Accept", JSON_MEDIA_TYPE + ", " + SSE_MEDIA_TYPE);
        setHeader(headers, "Content-Type", JSON_MEDIA_TYPE);
        setHeader(headers, SESSION_HEADER, null);
        setHeader(headers, PROTOCOL_HEADER, null);
        if (sessionId != null && !sessionId.isBlank()) {
            setHeader(headers, SESSION_HEADER, sessionId);
        }
        if (includeProtocol) {
            setHeader(headers, PROTOCOL_HEADER, protocolVersion);
        }
        return headers;
    }

    /** Sets or removes one header using case-insensitive HTTP field-name semantics. */
    private static void setHeader(Map<String, String> headers, String name, String value) {
        headers.keySet().removeIf(name::equalsIgnoreCase);
        if (value != null) {
            headers.put(name, value);
        }
    }

    /** Rejects non-2xx responses even when an injected transport returns them instead of throwing. */
    private void ensureSuccessful(HttpResponseSpec response) {
        if (response == null) {
            throw JaException.protocolError("MCP HTTP transport returned a null response");
        }
        if (response.isSuccessful()) {
            return;
        }
        int status = response.statusCode();
        if (status == 404 && sessionId != null) {
            throw sessionExpired(null);
        }
        String message = httpErrorMessage(response);
        if (status == 401 || status == 403) {
            throw JaException.unauthorized(message, status, null);
        }
        if (status == 429) {
            throw JaException.rateLimited(message, status, null);
        }
        if (status == 408 || status >= 500 && status <= 599) {
            throw JaException.providerError(message, true, status, null);
        }
        throw JaException.clientError(message, status);
    }

    /** Converts a transport-thrown 404 into an explicit safe session recovery boundary. */
    private JaException translateSessionFailure(JaException error) {
        if (Integer.valueOf(404).equals(error.httpStatus()) && sessionId != null) {
            return sessionExpired(error);
        }
        return error;
    }

    /** Invalidates local session state so the next public operation performs a fresh handshake. */
    private JaException sessionExpired(Throwable cause) {
        initialized = false;
        sessionId = null;
        protocolVersion = PROTOCOL_VERSION;
        return JaException.of(
                JaErrorCode.CLIENT_ERROR,
                false,
                404,
                null,
                "MCP session expired; call initialize() or retry the operation to re-handshake",
                cause);
    }

    /** Captures a newly assigned session id using the response's case-insensitive header lookup. */
    private void captureSession(HttpResponseSpec response) {
        String captured = response.header(SESSION_HEADER);
        if (captured != null && !captured.isBlank()) {
            sessionId = captured;
        }
    }

    /**
     * Builds a bounded, redacted HTTP diagnostic; authentication failures discard the upstream body
     * because gateways may echo rejected credentials or internal policy details in it.
     */
    private static String httpErrorMessage(HttpResponseSpec response) {
        int status = response.statusCode();
        if (status == 401 || status == 403) {
            return "MCP server HTTP " + status + " authentication failed";
        }
        String body = response.body() == null ? "" : response.body().trim();
        if (body.isEmpty()) {
            return "MCP HTTP request failed with status " + status;
        }
        return "MCP HTTP request failed with status " + status + ": "
                + SensitiveDataSanitizer.sanitizeDiagnostic(body, MAX_ERROR_BODY_CHARS);
    }

    /** Creates the owned streaming transport only after the endpoint has passed validation. */
    private static HttpTransport defaultTransport(McpServerConfig config, JsonCodec codec) {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(codec, "codec");
        validateEndpoint(config.endpoint());
        return new OkHttpStreamableTransport(config, codec);
    }

    /** Validates the endpoint early enough to fail before any network operation is attempted. */
    private static void validateEndpoint(URI endpoint) {
        String scheme = endpoint.getScheme();
        if (!endpoint.isAbsolute()
                || scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw JaException.invalidArgument("MCP Streamable HTTP endpoint must be an absolute HTTP(S) URI");
        }
    }

    /** Converts a duration to nanoseconds while saturating unusually large valid configurations. */
    private static long timeoutNanos(Duration timeout) {
        try {
            return Math.max(1L, timeout.toNanos());
        } catch (ArithmeticException error) {
            return Long.MAX_VALUE;
        }
    }

    /** Unwraps asynchronous wrappers while retaining the original transport failure. */
    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof ExecutionException || current instanceof java.util.concurrent.CompletionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /** Returns a concise, redacted diagnostic without dumping configuration headers or tool arguments. */
    private static String safeMessage(Throwable error) {
        Throwable unwrapped = unwrap(error);
        String message = unwrapped.getMessage();
        if (message == null || message.isBlank()) {
            return unwrapped.getClass().getSimpleName();
        }
        return SensitiveDataSanitizer.sanitizeDiagnostic(message, MAX_ERROR_BODY_CHARS);
    }

    /** Rejects operations after close with the shared client-error category. */
    private void ensureOpen() {
        if (closed.get()) {
            throw JaException.invalidArgument("MCP client is closed");
        }
    }

    /** Closes a cancellation registration without masking the terminal protocol result. */
    private static void closeRegistration(AutoCloseable registration) {
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn("Failed to close MCP cancellation registration", error);
        }
    }
}
