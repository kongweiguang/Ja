/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.mcp.infrastructure;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.domain.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.ai.domain.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.domain.spi.SseEventListener;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.mcp.domain.McpRequestContext;
import io.github.kongweiguang.ja.mcp.domain.McpServerConfig;
import io.github.kongweiguang.ja.mcp.domain.McpTransport;
import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OkHttp streaming adapter which composes the shared {@link OkHttpTransport} and adds early SSE completion.
 *
 * <p>The shared transport intentionally exposes buffered {@link HttpResponseSpec} values. MCP response
 * streams may remain open after their matching JSON-RPC response, so this adapter reads SSE lines
 * incrementally and returns a buffered snapshot containing the correlated event as soon as it arrives.
 * JSON and injected {@link HttpTransport} strategies retain the existing buffered behavior.
 *
 * @author kongweiguang
 */
final class OkHttpStreamableTransport implements HttpTransport, McpTransport, AutoCloseable {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final int MAX_ERROR_BODY_CHARS = 256;
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final Logger LOGGER = LoggerFactory.getLogger(OkHttpStreamableTransport.class);

    private final McpServerConfig config;
    private final OkHttpClient client;
    private final OkHttpTransport delegate;
    private final JsonCodec codec;
    private final McpResponseDecoder decoder;
    private final boolean ownsClient;
    private final List<Runnable> listChangedListeners = new CopyOnWriteArrayList<>();

    /** Creates an owned client with the configured bounded timeouts and a shared-transport delegate. */
    OkHttpStreamableTransport(McpServerConfig config, JsonCodec codec) {
        this(config, newClient(config.timeout()), codec, true);
    }

    /** Freezes the native client, shared delegate, and codec used for request/response correlation. */
    private OkHttpStreamableTransport(
            McpServerConfig config, OkHttpClient client, JsonCodec codec, boolean ownsClient) {
        this.config = Objects.requireNonNull(config, "config");
        this.client = Objects.requireNonNull(client, "client");
        this.delegate = new OkHttpTransport(client);
        this.codec = Objects.requireNonNull(codec, "codec");
        this.decoder = new McpResponseDecoder(codec);
        this.ownsClient = ownsClient;
    }

    /** Sends one JSON-RPC request envelope using the configured endpoint and returns the decoded response. */
    @Override
    public JsonObject sendRequest(
            JsonObject request,
            Map<String, String> headers,
            McpRequestContext context,
            CancellationToken cancellation) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(cancellation, "cancellation");
        Map<String, String> effectiveHeaders = headers == null ? Map.of() : headers;
        HttpRequestSpec spec = new HttpRequestSpec(
                config.endpoint(), "POST", effectiveHeaders, codec.toJson(request));
        Long requestId = requestId(spec);
        if (requestId == null) {
            throw JaException.invalidArgument("MCP request envelope is missing a numeric id");
        }
        HttpResponseSpec response = execute(spec, cancellation);
        if (!response.isSuccessful()) {
            throw JaException.providerError(
                    "MCP HTTP request failed with status " + response.statusCode(),
                    response.statusCode() == 408 || response.statusCode() >= 500,
                    response.statusCode(),
                    null);
        }
        return decoder.decode(response, requestId);
    }

    /** Sends one JSON-RPC notification envelope without expecting a JSON-RPC result. */
    @Override
    public void sendNotification(
            JsonObject notification,
            Map<String, String> headers,
            McpRequestContext context,
            CancellationToken cancellation) {
        Objects.requireNonNull(notification, "notification");
        Objects.requireNonNull(cancellation, "cancellation");
        Map<String, String> effectiveHeaders = headers == null ? Map.of() : headers;
        HttpRequestSpec spec = new HttpRequestSpec(
                config.endpoint(), "POST", effectiveHeaders, codec.toJson(notification));
        HttpResponseSpec response = execute(spec, cancellation);
        if (!response.isSuccessful()) {
            throw JaException.providerError(
                    "MCP HTTP notification failed with status " + response.statusCode(),
                    response.statusCode() == 408 || response.statusCode() >= 500,
                    response.statusCode(),
                    null);
        }
    }

    /** Registers a callback triggered when an SSE stream delivers {@code notifications/tools/list_changed}. */
    @Override
    public AutoCloseable onToolsListChanged(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        listChangedListeners.add(listener);
        return () -> listChangedListeners.remove(listener);
    }

    /** Executes JSON normally but consumes SSE incrementally until the request's correlated event arrives. */
    @Override
    public HttpResponseSpec execute(HttpRequestSpec request, CancellationToken cancellation) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(cancellation, "cancellation");
        cancellation.throwIfCancelled();
        Long requestId = requestId(request);
        Call call = client.newCall(toOkHttpRequest(request));
        AutoCloseable registration = cancellation.onCancel(call::cancel);
        try (Response response = call.execute()) {
            Map<String, String> headers = headers(response);
            if (!response.isSuccessful()) {
                if (response.code() == 401 || response.code() == 403) {
                    // Authentication failures never surface the upstream body past the transport.
                    return new HttpResponseSpec(response.code(), headers, "");
                }
                return new HttpResponseSpec(
                        response.code(),
                        headers,
                        SensitiveDataSanitizer.sanitizeDiagnostic(
                                readBody(response.body()), MAX_ERROR_BODY_CHARS));
            }
            if (requestId == null) {
                return new HttpResponseSpec(response.code(), headers, "");
            }
            String contentType = response.header("Content-Type");
            if (isSse(contentType)) {
                return new HttpResponseSpec(
                        response.code(), headers, readSseResponse(response.body(), requestId));
            }
            return new HttpResponseSpec(response.code(), headers, readBody(response.body()));
        } catch (IOException error) {
            throw mapIo(error, cancellation);
        } finally {
            closeRegistration(registration);
        }
    }

    /** Delegates the shared SSE port unchanged for callers which explicitly use that strategy. */
    @Override
    public void streamSse(
            HttpRequestSpec request, SseEventListener listener, CancellationToken cancellation) {
        delegate.streamSse(request, listener, cancellation);
    }

    /** Cancels native calls and releases only the client owned by this adapter. */
    @Override
    public void close() {
        delegate.close();
        if (ownsClient) {
            client.dispatcher().cancelAll();
            client.dispatcher().executorService().shutdownNow();
            client.connectionPool().evictAll();
        }
    }

    /** Reads one SSE response without waiting for a persistent stream to close after its matching event. */
    private String readSseResponse(ResponseBody body, long requestId) throws IOException {
        if (body == null) {
            throw JaException.protocolError("MCP SSE response has no body");
        }
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new BoundedInputStream(body.byteStream()), StandardCharsets.UTF_8))) {
            McpSseParser parser = new McpSseParser();
            while (true) {
                String line = reader.readLine();
                if (line == null) {
                    McpSseParser.Event event = parser.finish();
                    if (event != null && isMatchingEvent(event.data(), event.eventType(), requestId)) {
                        return event.raw();
                    }
                    throw JaException.protocolError(
                            "MCP SSE stream ended without a response for request " + requestId);
                }
                McpSseParser.Event event = parser.accept(line);
                if (event != null) {
                    if (isMatchingEvent(event.data(), event.eventType(), requestId)) {
                        return event.raw();
                    }
                    dispatchNotificationIfRelevant(event.data(), event.eventType());
                }
            }
        }
    }

    /** Fires registered listeners when an SSE event carries {@code notifications/tools/list_changed}. */
    private void dispatchNotificationIfRelevant(String data, String eventType) {
        if (listChangedListeners.isEmpty()) {
            return;
        }
        try {
            if (!decoder.isToolsListChangedEvent(data, eventType)) {
                return;
            }
        } catch (RuntimeException error) {
            LOGGER.warn("Ignoring malformed MCP SSE notification payload: {}",
                    SensitiveDataSanitizer.sanitizeDiagnostic(error.getMessage(), MAX_ERROR_BODY_CHARS));
            return;
        }
        for (Runnable listener : listChangedListeners) {
            try {
                listener.run();
            } catch (RuntimeException error) {
                LOGGER.warn("MCP tools/list_changed listener failed: {}",
                        SensitiveDataSanitizer.sanitizeDiagnostic(error.getMessage(), MAX_ERROR_BODY_CHARS));
            }
        }
    }

    /** Tests an event for the correlated JSON-RPC response while leaving error mapping to the decoder. */
    private boolean isMatchingEvent(String data, String eventType, long requestId) {
        if (!eventType.isEmpty() && !"message".equals(eventType)) {
            return false;
        }
        if (data.isBlank()) {
            return false;
        }
        return containsMatchingResponse(codec.parse(data), requestId);
    }

    /** Finds a correlated response in one event or a JSON-RPC batch event. */
    private boolean containsMatchingResponse(JsonValue payload, long requestId) {
        if (payload instanceof JsonArray array) {
            for (JsonValue item : array.values()) {
                if (containsMatchingResponse(item, requestId)) {
                    return true;
                }
            }
            return false;
        }
        if (!(payload instanceof JsonObject object)) {
            return false;
        }
        boolean hasResult = object.containsKey("result");
        boolean hasError = object.containsKey("error");
        if (!hasResult && !hasError) {
            return false;
        }
        JsonValue id = object.get("id");
        return (hasError && id == null) || McpResponseDecoder.idMatches(id, requestId);
    }

    /** Extracts the numeric request id, using null only for a JSON-RPC notification. */
    private Long requestId(HttpRequestSpec request) {
        JsonObject payload = codec.parseObject(request.body());
        if (!payload.containsKey("id")) {
            return null;
        }
        JsonValue id = payload.get("id");
        try {
            if (id instanceof JsonNumber number) {
                return number.value().longValueExact();
            }
            if (id instanceof JsonString string) {
                return Long.valueOf(string.value());
            }
        } catch (ArithmeticException | NumberFormatException error) {
            throw JaException.invalidArgument("MCP request id must be an exact long");
        }
        throw JaException.invalidArgument("MCP request id must be numeric");
    }

    /** Converts the neutral request to OkHttp while preserving the shared transport's media semantics. */
    private static Request toOkHttpRequest(HttpRequestSpec spec) {
        try {
            Request.Builder builder = new Request.Builder().url(spec.uri().toString());
            spec.headers().forEach(builder::header);
            String method = spec.method();
            if ("GET".equals(method) || "HEAD".equals(method)) {
                builder.method(method, null);
            } else {
                builder.method(method, RequestBody.create(spec.body() == null ? "" : spec.body(), JSON));
            }
            return builder.build();
        } catch (IllegalArgumentException error) {
            throw JaException.invalidArgument("Invalid HTTP request: "
                    + SensitiveDataSanitizer.sanitizeDiagnostic(error.getMessage(), MAX_ERROR_BODY_CHARS));
        }
    }

    /** Snapshots response headers before the native response is closed. */
    private static Map<String, String> headers(Response response) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : response.headers().names()) {
            headers.put(name, response.header(name));
        }
        return headers;
    }

    /** Reads a non-streaming or error body with a strict UTF-8 byte cap to prevent unbounded allocation. */
    private static String readBody(ResponseBody body) throws IOException {
        if (body == null) {
            return "";
        }
        try (InputStream input = new BoundedInputStream(body.byteStream())) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Fails closed once a response body exceeds the configured maximum byte budget. */
    private static JaException responseTooLarge() {
        return JaException.protocolError(
                "MCP HTTP response exceeds maximum allowed size of " + MAX_RESPONSE_BYTES + " bytes");
    }

    /** Stream wrapper that counts consumed bytes and rejects oversized JSON or SSE responses early. */
    private static final class BoundedInputStream extends FilterInputStream {
        private long count;

        /** Wraps the underlying response stream with a hard byte budget. */
        private BoundedInputStream(InputStream input) {
            super(input);
        }

        /** Counts single-byte reads and rejects the first byte beyond the budget. */
        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                count++;
                if (count > MAX_RESPONSE_BYTES) {
                    throw responseTooLarge();
                }
            }
            return value;
        }

        /** Caps bulk reads to the remaining budget so allocation stays bounded as well. */
        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            long remaining = MAX_RESPONSE_BYTES - count;
            int request = remaining <= 0L ? 1 : (int) Math.min(length, remaining + 1L);
            int read = super.read(buffer, offset, request);
            if (read > 0) {
                count += read;
                if (count > MAX_RESPONSE_BYTES) {
                    throw responseTooLarge();
                }
            }
            return read;
        }
    }

    /** Returns whether a response Content-Type denotes an SSE stream, ignoring parameters and case. */
    private static boolean isSse(String contentType) {
        if (contentType == null) {
            return false;
        }
        int separator = contentType.indexOf(';');
        return "text/event-stream".equalsIgnoreCase(
                (separator < 0 ? contentType : contentType.substring(0, separator)).trim());
    }

    /** Maps native I/O failures to the same cancellation, timeout, and provider categories as the shared port. */
    private static JaException mapIo(IOException error, CancellationToken cancellation) {
        if (cancellation.isCancelled()) {
            return JaException.cancelled(cancellation.reason(), error);
        }
        String message = SensitiveDataSanitizer.sanitizeDiagnostic(
                error.getMessage(), MAX_ERROR_BODY_CHARS);
        if (error instanceof SocketTimeoutException || error instanceof InterruptedIOException) {
            return JaException.networkTimeout("MCP HTTP request timed out: " + message, error);
        }
        return JaException.providerError(
                "MCP HTTP transport failed: " + message, true, null, error);
    }

    /** Builds a bounded native client; the outer client still enforces the complete operation deadline. */
    private static OkHttpClient newClient(Duration timeout) {
        long millis;
        try {
            millis = timeout.toMillis();
        } catch (ArithmeticException error) {
            millis = Integer.MAX_VALUE;
        }
        millis = Math.max(1L, Math.min(millis, Integer.MAX_VALUE));
        return new OkHttpClient.Builder()
                .connectTimeout(millis, TimeUnit.MILLISECONDS)
                .readTimeout(millis, TimeUnit.MILLISECONDS)
                .writeTimeout(millis, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build();
    }

    /** Closes a cancellation registration without hiding the terminal response or failure. */
    private static void closeRegistration(AutoCloseable registration) {
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn("Failed to close MCP cancellation registration", error);
        }
    }
}
