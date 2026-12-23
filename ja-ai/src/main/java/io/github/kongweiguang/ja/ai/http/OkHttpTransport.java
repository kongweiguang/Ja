/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.http;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.ai.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.spi.SseEvent;
import io.github.kongweiguang.ja.ai.spi.SseEventListener;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.sse.EventSource;
import okhttp3.sse.EventSourceListener;
import okhttp3.sse.EventSources;
import okio.BufferedSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * OkHttp 4.12 transport with explicit timeout, status, SSE, and cancellation boundaries.
 *
 * @author kongweiguang
 */
public final class OkHttpTransport implements HttpTransport, AutoCloseable {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final Logger LOGGER = LoggerFactory.getLogger(OkHttpTransport.class);

    private final OkHttpClient client;
    private final EventSource.Factory eventSourceFactory;
    private final boolean ownsClient;

    /** Creates a transport owning a client configured with {@link OkHttpTransportOptions#defaults()}. */
    public OkHttpTransport() {
        this(OkHttpTransportOptions.defaults());
    }

    /**
     * Creates a transport owning a client built from explicit timeout, dispatcher, and pool options.
     *
     * @param options validated OkHttp transport tuning options
     */
    public OkHttpTransport(OkHttpTransportOptions options) {
        this(buildClient(Objects.requireNonNull(options, "options")), true);
    }

    /**
     * Uses a caller-owned client without shutting it down when this transport closes.
     *
     * @param client fully configured OkHttp client
     */
    public OkHttpTransport(OkHttpClient client) {
        this(client, false);
    }

    /** Creates the transport and its SSE factory from one client. */
    private OkHttpTransport(OkHttpClient client, boolean ownsClient) {
        this.client = Objects.requireNonNull(client, "client");
        this.eventSourceFactory = EventSources.createFactory(client);
        this.ownsClient = ownsClient;
    }

    /** Executes a blocking call and maps both HTTP and I/O failures consistently. */
    @Override
    public HttpResponseSpec execute(HttpRequestSpec request, CancellationToken cancellation) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(cancellation, "cancellation");
        cancellation.throwIfCancelled();
        Call call = client.newCall(toOkHttpRequest(request));
        AutoCloseable registration = cancellation.onCancel(call::cancel);
        try (Response response = call.execute()) {
            HttpResponseSpec spec = fromResponse(response);
            if (!spec.isSuccessful()) {
                cancellation.throwIfCancelled();
                throw HttpErrors.fromResponse(spec);
            }
            cancellation.throwIfCancelled();
            return spec;
        } catch (IOException error) {
            throw HttpErrors.fromIo(error, cancellation);
        } finally {
            closeRegistration(registration);
        }
    }

    /**
     * Runs an EventSource and waits until its callback chain terminates before returning or throwing.
     *
     * <p>Waiting for callback termination is intentional: it forms a happens-before boundary between
     * parser updates and the provider's retry/terminal decision, preventing late events crossing attempts.
     */
    @Override
    public void streamSse(
            HttpRequestSpec request, SseEventListener listener, CancellationToken cancellation) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(listener, "listener");
        Objects.requireNonNull(cancellation, "cancellation");
        cancellation.throwIfCancelled();

        CountDownLatch terminated = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<EventSource> sourceReference = new AtomicReference<>();
        // Tracks the cancellation callback itself so custom tokens cannot lose that signal in a race
        // where the callback runs before the shared source reference is visible.
        AtomicBoolean cancellationTriggered = new AtomicBoolean();
        EventSourceListener eventListener = new EventSourceListener() {
            @Override
            public void onEvent(EventSource eventSource, String id, String type, String data) {
                if (terminated.getCount() == 0 || failure.get() != null) {
                    return;
                }
                if (cancellationRequested(cancellation, cancellationTriggered)) {
                    failure.compareAndSet(null, cancelledFailure(cancellation, null));
                    eventSource.cancel();
                    return;
                }
                try {
                    listener.onEvent(new SseEvent(type, data, id, List.of()));
                } catch (Throwable error) {
                    Throwable mapped = cancellationRequested(cancellation, cancellationTriggered)
                            ? cancelledFailure(cancellation, error)
                            : listenerFailure(error);
                    failure.compareAndSet(null, mapped);
                    eventSource.cancel();
                    // onFailure/onClosed releases the waiter after OkHttp's callback chain ends.
                }
            }

            @Override
            public void onClosed(EventSource eventSource) {
                if (cancellationRequested(cancellation, cancellationTriggered)) {
                    failure.compareAndSet(null, cancelledFailure(cancellation, null));
                }
                terminated.countDown();
            }

            @Override
            public void onFailure(EventSource eventSource, Throwable throwable, Response response) {
                Throwable mapped;
                if (cancellationRequested(cancellation, cancellationTriggered)) {
                    mapped = cancelledFailure(cancellation, throwable);
                } else if (response != null && !response.isSuccessful()) {
                    mapped = responseFailure(response);
                } else if (throwable != null) {
                    // okhttp-sse passes the synthetic successful response on mid-stream failures;
                    // the throwable, not the 200 status, describes the real failure.
                    mapped = HttpErrors.fromIo(throwable, cancellation);
                } else if (response != null) {
                    mapped = JaException.internalError(
                            "SSE event source failed with HTTP " + response.code(), null);
                } else {
                    mapped = JaException.internalError("SSE event source failed without a cause", null);
                }
                failure.compareAndSet(null, mapped);
                terminated.countDown();
            }
        };

        AutoCloseable registration = cancellation.onCancel(() -> {
            cancellationTriggered.set(true);
            EventSource source = sourceReference.get();
            if (source != null) {
                source.cancel();
            }
        });
        boolean interrupted = false;
        try {
            EventSource source = eventSourceFactory.newEventSource(toOkHttpRequest(request), eventListener);
            sourceReference.set(source);
            if (cancellationRequested(cancellation, cancellationTriggered)) {
                source.cancel();
            }
            while (true) {
                try {
                    terminated.await();
                    break;
                } catch (InterruptedException error) {
                    interrupted = true;
                    source.cancel();
                }
            }
        } finally {
            closeRegistration(registration);
        }

        if (interrupted) {
            Thread.currentThread().interrupt();
            if (cancellationRequested(cancellation, cancellationTriggered)) {
                throw cancelledFailure(cancellation, failure.get());
            }
            throw JaException.cancelled("SSE waiting thread was interrupted", failure.get());
        }
        if (cancellationRequested(cancellation, cancellationTriggered)) {
            throw cancelledFailure(cancellation, failure.get());
        }
        Throwable terminalFailure = failure.get();
        if (terminalFailure instanceof JaException jaException) {
            throw jaException;
        }
        if (terminalFailure != null) {
            throw HttpErrors.fromIo(terminalFailure, cancellation);
        }
    }

    /** Releases only resources owned by this transport; injected clients remain caller-owned. */
    @Override
    public void close() {
        if (ownsClient) {
            client.dispatcher().cancelAll();
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();
        }
    }

    /**
     * Builds an owned client with explicit timeouts, dispatcher bounds, idle pool limits, and
     * redirects disabled so provider credentials and request bodies are never forwarded silently.
     */
    private static OkHttpClient buildClient(OkHttpTransportOptions options) {
        Dispatcher dispatcher = new Dispatcher();
        dispatcher.setMaxRequests(options.maxRequests());
        dispatcher.setMaxRequestsPerHost(options.maxRequestsPerHost());
        ConnectionPool connectionPool = new ConnectionPool(
                options.maxIdleConnections(),
                options.keepAliveDuration().toMillis(),
                TimeUnit.MILLISECONDS);
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectionPool(connectionPool)
                .connectTimeout(options.connectTimeout())
                .readTimeout(options.readTimeout())
                .writeTimeout(options.writeTimeout())
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false);
        if (options.callTimeout() != null) {
            builder.callTimeout(options.callTimeout());
        }
        return builder.build();
    }

    /**
     * Converts the neutral request to OkHttp without exposing that type across the SPI.
     *
     * <p>Non-GET/HEAD bodies are wrapped in {@link OneShotJsonRequestBody} so OkHttp 4.12.0's
     * {@code RetryAndFollowUpInterceptor} cannot transparently replay provider POST requests on
     * retryable HTTP responses such as {@code 503} with {@code Retry-After: 0}.
     */
    private static Request toOkHttpRequest(HttpRequestSpec spec) {
        try {
            Request.Builder builder = new Request.Builder().url(spec.uri().toString());
            spec.headers().forEach(builder::header);
            String method = spec.method();
            if ("GET".equals(method) || "HEAD".equals(method)) {
                builder.method(method, null);
            } else {
                String body = spec.body() == null ? "" : spec.body();
                builder.method(method, new OneShotJsonRequestBody(body));
            }
            return builder.build();
        } catch (IllegalArgumentException error) {
            throw JaException.invalidArgument("Invalid HTTP request: "
                    + SensitiveDataSanitizer.sanitizeDiagnostic(error.getMessage(), 256));
        }
    }

    /**
     * Non-repeatable UTF-8 JSON request body that disables OkHttp's internal HTTP retry/replay path.
     *
     * <p>OkHttp 4.12.0's {@code RetryAndFollowUpInterceptor} retries {@code HTTP 503} responses
     * carrying {@code Retry-After: 0} even when {@code retryOnConnectionFailure(false)} is set,
     * unless {@link #isOneShot()} returns {@code true}. Pre-encoding UTF-8 bytes preserves the
     * exact {@code Content-Length} header while guaranteeing at-most-once transmission.
     */
    private static final class OneShotJsonRequestBody extends RequestBody {
        private final byte[] bytes;
        private final AtomicBoolean written = new AtomicBoolean();

        /** Pre-encodes the JSON payload once so length and wire bytes remain identical. */
        private OneShotJsonRequestBody(String body) {
            this.bytes = body.getBytes(StandardCharsets.UTF_8);
        }

        /** Returns the UTF-8 JSON media type expected by provider endpoints. */
        @Override
        public MediaType contentType() {
            return JSON;
        }

        /** Returns the exact encoded UTF-8 byte length for {@code Content-Length}. */
        @Override
        public long contentLength() {
            return bytes.length;
        }

        /** Marks this body one-shot so OkHttp never replays non-idempotent provider requests. */
        @Override
        public boolean isOneShot() {
            return true;
        }

        /** Writes the encoded payload at most once, failing closed on any unexpected second attempt. */
        @Override
        public void writeTo(BufferedSink sink) throws IOException {
            if (!written.compareAndSet(false, true)) {
                throw new IOException("HTTP JSON request body can only be written once");
            }
            sink.write(bytes);
        }
    }

    /** Reads one response and snapshots its headers before OkHttp closes the body. */
    private static HttpResponseSpec fromResponse(Response response) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        for (String name : response.headers().names()) {
            headers.put(name, response.header(name));
        }
        ResponseBody body = response.body();
        return new HttpResponseSpec(
                response.code(), headers, body == null ? "" : body.string());
    }

    /** Maps an SSE error response while its body is still available inside the callback. */
    private static JaException responseFailure(Response response) {
        try {
            return HttpErrors.fromResponse(fromResponse(response));
        } catch (IOException error) {
            return JaException.providerError(
                    "HTTP " + response.code() + " error body could not be read",
                    response.code() == 408 || response.code() >= 500,
                    response.code(),
                    error);
        }
    }

    /** Treats an invoked cancellation callback as terminal cancellation even for custom tokens. */
    private static boolean cancellationRequested(
            CancellationToken cancellation, AtomicBoolean cancellationTriggered) {
        return cancellationTriggered.get() || cancellation.isCancelled();
    }

    /** Builds the deterministic cancellation error with a non-null reason fallback. */
    private static JaException cancelledFailure(CancellationToken cancellation, Throwable cause) {
        String reason = cancellation.reason();
        return JaException.cancelled(
                reason == null || reason.isBlank() ? "Cancelled" : reason, cause);
    }

    /** Contains listener failures as module exceptions rather than losing them on OkHttp threads. */
    private static JaException listenerFailure(Throwable error) {
        if (error instanceof JaException jaException) {
            return jaException;
        }
        return JaException.internalError("SSE listener failed: "
                + SensitiveDataSanitizer.sanitizeDiagnostic(error.getMessage(), 256), error);
    }

    /** Closes cancellation registrations without masking the terminal transport result. */
    private static void closeRegistration(AutoCloseable registration) {
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn("Failed to close cancellation registration", error);
        }
    }
}
