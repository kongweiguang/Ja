/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.provider;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.RetryContext;
import io.github.kongweiguang.ja.ai.spi.RetryDecision;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.spi.SseEvent;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Template-method base owning credentials, retry, cancellation, and terminal stream lifecycle.
 *
 * @author kongweiguang
 */
public abstract class AbstractStreamingProvider implements ModelProvider {
    private static final Logger LOGGER = LoggerFactory.getLogger(AbstractStreamingProvider.class);

    private final HttpTransport transport;
    private final JsonCodec codec;
    private final CredentialResolver credentialResolver;
    private final RetryPolicy retryPolicy;

    /** Creates a provider with an explicit Jackson codec and all strategy ports. */
    protected AbstractStreamingProvider(
            HttpTransport transport,
            JsonCodec codec,
            CredentialResolver credentialResolver,
            RetryPolicy retryPolicy) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.credentialResolver = Objects.requireNonNull(credentialResolver, "credentialResolver");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy");
    }

    /** Creates a provider with the default Jackson 2 codec. */
    protected AbstractStreamingProvider(
            HttpTransport transport,
            CredentialResolver credentialResolver,
            RetryPolicy retryPolicy) {
        this(transport, new JacksonJsonCodec(), credentialResolver, retryPolicy);
    }

    /** Builds one fresh upstream request for an attempt. */
    protected abstract HttpRequestSpec buildRequest(CompletionRequest request, String credential);

    /** Creates protocol parser state for one attempt while sharing the logical message accumulator. */
    protected abstract StreamParser createParser(
            CompletionRequest request, AssistantMessageAccumulator accumulator);

    /**
     * Validates request-only constraints before credentials, stream events, or HTTP attempts.
     *
     * <p>Subclasses override this hook so unsupported media and structured-output capability
     * mismatches fail with zero network traffic and no partial visible output.
     */
    protected void validateRequest(CompletionRequest request) {
        // Most adapters have no request-level preflight beyond constructor validation.
    }

    /** Returns the codec for protocol request and argument mapping. */
    protected final JsonCodec codec() {
        return codec;
    }

    /** Returns whether dispatching {@code model} requires a resolved credential. */
    @Override
    public boolean requiresCredential(ModelRef model) {
        return model != null && !ModelApi.MOCK.equals(model.api()) && !model.isAnonymous();
    }

    /**
     * Checks credential availability against this provider's own {@link CredentialResolver} so
     * validation of standalone providers agrees with runtime dispatch.
     */
    @Override
    public Optional<Boolean> hasCredential(ModelRef model) {
        if (model == null || model.isAnonymous()) {
            return Optional.of(Boolean.TRUE);
        }
        String credentialId = model.credentialId();
        if (credentialId == null || credentialId.isBlank()) {
            return Optional.of(Boolean.FALSE);
        }
        Optional<String> secret = credentialResolver.resolve(credentialId);
        return Optional.of(secret != null && secret.isPresent() && !secret.get().isBlank());
    }

    /** Enforces the authentication-free contract for anonymous routes before HTTP dispatch. */
    protected final void validateAnonymousRoute(CompletionRequest request) {
        ProviderRequestSupport.validateAnonymousRoute(request);
    }

    /**
     * Assembles final request headers (protocol defaults, compatibility extras, request overrides)
     * after enforcing anonymous route authentication rules.
     */
    protected final Map<String, String> assembleHeaders(
            CompletionRequest request, Map<String, String> protocolHeaders) {
        return ProviderRequestSupport.assembleHeaders(request, protocolHeaders);
    }

    /**
     * Starts the template on a virtual thread and returns its observable stream immediately.
     *
     * <p>The method is final so no protocol adapter can accidentally bypass the visible-output retry
     * boundary, synchronous internal sink delivery, or atomic terminal event/result handling.
     */
    @Override
    public final EventStream<AssistantMessageEvent, AssistantMessage> stream(
            CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(cancellation, "cancellation");
        Objects.requireNonNull(sink, "sink");
        if (!supports(request.model())) {
            throw JaException.invalidArgument("Provider " + api() + " does not support " + request.model().api());
        }
        CancellationTokenSource requestCancellation = new CancellationTokenSource();
        AutoCloseable parentRegistration = cancellation.onCancel(
                () -> requestCancellation.cancel(cancellation.reason()));
        DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream = new DefaultEventStream<>(
                DefaultEventStream.DEFAULT_SUBSCRIBER_CAPACITY,
                DefaultEventStream.DEFAULT_HISTORY_CAPACITY,
                () -> requestCancellation.cancel("Stream cancelled"));
        Thread.startVirtualThread(
                () -> execute(request, requestCancellation, parentRegistration, stream, sink));
        return stream;
    }

    /** Executes the retry loop and guarantees exactly one terminal transition. */
    private void execute(
            CompletionRequest request,
            CancellationTokenSource requestCancellation,
            AutoCloseable parentRegistration,
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream,
            ModelEventSink sink) {
        AtomicReference<Throwable> sinkFailure = new AtomicReference<>();
        ModelEventSink guardedSink = guardedSink(sink, requestCancellation, sinkFailure);
        AssistantMessageAccumulator accumulator =
                new AssistantMessageAccumulator(request, stream, guardedSink);
        try {
            requestCancellation.throwIfCancelled();
            validateRequest(request);
            String credential = resolveCredential(request);
            accumulator.start();
            int attempt = 1;
            while (true) {
                requestCancellation.throwIfCancelled();
                StreamParser parser = createParser(request, accumulator);
                try {
                    HttpRequestSpec httpRequest = buildRequest(request, credential);
                    transport.streamSse(httpRequest, parser::onEvent, requestCancellation);
                    requestCancellation.throwIfCancelled();
                    AssistantMessage message = parser.complete();
                    requestCancellation.throwIfCancelled();
                    accumulator.completeStream(
                            new AssistantMessageEvent.Done(message.stopReason(), message), message);
                    return;
                } catch (Throwable error) {
                    Throwable recordedSinkFailure = sinkFailure.get();
                    if (recordedSinkFailure != null) {
                        JaException terminal = normalizeSinkFailure(recordedSinkFailure);
                        try {
                            parser.onError(terminal);
                        } catch (RuntimeException parserError) {
                            terminal.addSuppressed(parserError);
                        }
                        failTerminal(accumulator, stream, terminal, sinkFailure);
                        return;
                    }
                    JaException failure = normalize(error, requestCancellation);
                    try {
                        parser.onError(failure);
                    } catch (RuntimeException parserError) {
                        failure.addSuppressed(parserError);
                    }
                    failure = finalizeFailure(failure, requestCancellation);
                    Instant now = Instant.now();
                    Duration remainingDeadline = remainingDeadline(request, now);
                    if (remainingDeadline != null
                            && (remainingDeadline.isZero() || remainingDeadline.isNegative())) {
                        LOGGER.debug(
                                "Model request attempt {} failed with {} and deadline is exhausted; not retrying",
                                attempt,
                                failure.code());
                        failTerminal(accumulator, stream, failure, sinkFailure);
                        return;
                    }
                    RetryDecision decision = Objects.requireNonNull(
                            retryPolicy.evaluate(new RetryContext(
                                    attempt,
                                    failure,
                                    accumulator.hasEmittedVisibleOutput(),
                                    remainingDeadline,
                                    now)),
                            "retryPolicy.evaluate returned null");
                    if (decision.retry()) {
                        Duration delay = decision.delay();
                        LOGGER.warn(
                                "Model request attempt {} failed with {}; retrying in {} ms",
                                attempt,
                                failure.code(),
                                delay.toMillis());
                        awaitDelay(delay, requestCancellation);
                        attempt++;
                        continue;
                    }
                    failure = finalizeFailure(failure, requestCancellation);
                    failTerminal(accumulator, stream, failure, sinkFailure);
                    return;
                }
            }
        } catch (Throwable error) {
            Throwable recordedSinkFailure = sinkFailure.get();
            JaException failure = recordedSinkFailure != null
                    ? normalizeSinkFailure(recordedSinkFailure)
                    : finalizeFailure(normalize(error, requestCancellation), requestCancellation);
            failTerminal(accumulator, stream, failure, sinkFailure);
        } finally {
            closeRegistration(parentRegistration);
            requestCancellation.close();
        }
    }

    /**
     * Computes remaining deadline budget relative to {@code now}, or {@code null} when unbounded.
     *
     * @param request completion request carrying optional {@link CompletionRequest#DEADLINE_METADATA_KEY}
     * @param now evaluation timestamp
     * @return duration until deadline, possibly zero or negative when expired, or {@code null}
     */
    private static Duration remainingDeadline(CompletionRequest request, Instant now) {
        Instant deadline = request.deadline();
        return deadline == null ? null : Duration.between(now, deadline);
    }

    /** Resolves a secret without logging its value or retaining it in the model reference. */
    private String resolveCredential(CompletionRequest request) {
        if (request.model().isAnonymous()) {
            return null;
        }
        String credentialId = request.model().credentialId();
        if (credentialId == null || credentialId.isBlank()) {
            throw JaException.unauthorized(
                    "No credential id configured for model provider (configure credentialId or call withoutCredential() for keyless endpoints)");
        }
        Optional<String> credential = credentialResolver.resolve(credentialId);
        if (credential == null || credential.isEmpty() || credential.get().isBlank()) {
            throw JaException.unauthorized("Credential not found: " + credentialId);
        }
        return credential.get();
    }

    /** Converts arbitrary adapter failures to stable errors and unwraps asynchronous wrappers. */
    private JaException normalize(Throwable error, CancellationToken cancellation) {
        if (cancellation.isCancelled()) {
            return cancelled(cancellation, error);
        }
        Throwable unwrapped = error;
        while (unwrapped instanceof CompletionException && unwrapped.getCause() != null) {
            unwrapped = unwrapped.getCause();
        }
        if (unwrapped instanceof JaException jaException) {
            return sanitizeFailure(jaException);
        }
        if (unwrapped instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return JaException.cancelled("Provider thread was interrupted", unwrapped);
        }
        if (unwrapped instanceof SocketTimeoutException) {
            return JaException.networkTimeout("Provider request timed out", unwrapped);
        }
        if (unwrapped instanceof IOException) {
            return JaException.providerError(
                    "Provider I/O failed: " + SensitiveDataSanitizer.sanitize(unwrapped.getMessage()),
                    true,
                    null,
                    unwrapped);
        }
        return JaException.internalError(
                "Provider adapter failed: " + SensitiveDataSanitizer.sanitize(unwrapped.getMessage()),
                unwrapped);
    }

    /** Builds the deterministic cancellation error with a non-null reason fallback. */
    private static JaException cancelled(CancellationToken cancellation, Throwable cause) {
        String reason = cancellation.reason();
        return JaException.cancelled(
                reason == null || reason.isBlank() ? "Cancelled" : reason, cause);
    }

    /**
     * Re-checks cancellation at terminal classification boundaries so a failure racing with
     * cancellation cannot surface as PROVIDER_ERROR or another protocol error.
     */
    private static JaException finalizeFailure(
            JaException failure, CancellationToken cancellation) {
        if (!cancellation.isCancelled()) {
            return failure;
        }
        String reason = cancellation.reason();
        String effectiveReason = reason == null || reason.isBlank() ? "Cancelled" : reason;
        if (failure.errorCode() == JaErrorCode.CANCELLED
                && Objects.equals(failure.getMessage(), effectiveReason)) {
            return failure;
        }
        return JaException.cancelled(effectiveReason, failure);
    }

    /** Preserves provider error metadata while ensuring diagnostic messages never expose credentials. */
    private static JaException sanitizeFailure(JaException failure) {
        String original = failure.getMessage();
        String sanitized = SensitiveDataSanitizer.sanitizeDiagnostic(original, 1_024);
        if (Objects.equals(original, sanitized)) {
            return failure;
        }
        return new JaException(
                failure.errorCode(),
                failure.retryable(),
                failure.httpStatus(),
                failure.retryAfter(),
                sanitized,
                failure.getCause());
    }

    /**
     * Waits for backoff with a latch so cancellation does not need to wait for the full delay; the
     * latch result provides a fast path and the final token check closes the timeout race.
     */
    private static void awaitDelay(Duration delay, CancellationToken cancellation) {
        cancellation.throwIfCancelled();
        if (delay.isZero()) {
            return;
        }
        CountDownLatch cancelled = new CountDownLatch(1);
        AutoCloseable registration = cancellation.onCancel(cancelled::countDown);
        long timeoutNanos;
        try {
            timeoutNanos = delay.toNanos();
        } catch (ArithmeticException error) {
            // Extreme server hints remain cancellable instead of overflowing before the wait starts.
            timeoutNanos = Long.MAX_VALUE;
        }
        try {
            if (cancelled.await(timeoutNanos, TimeUnit.NANOSECONDS)) {
                cancellation.throwIfCancelled();
            }
            cancellation.throwIfCancelled();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw JaException.cancelled("Retry backoff was interrupted", error);
        } finally {
            closeRegistration(registration);
        }
    }

    /**
     * Wraps a caller sink so the first thrown error cancels the request immediately and blocks all
     * subsequent deliveries to that sink, preventing retries or late events after sink failure.
     */
    static ModelEventSink guardedSink(
            ModelEventSink delegate,
            CancellationTokenSource requestCancellation,
            AtomicReference<Throwable> sinkFailure) {
        return event -> {
            Throwable existing = sinkFailure.get();
            if (existing != null) {
                throw existing instanceof RuntimeException runtimeError
                        ? runtimeError
                        : JaException.internalError("Model event sink already failed", existing);
            }
            try {
                delegate.accept(event);
            } catch (Throwable error) {
                sinkFailure.compareAndSet(null, error);
                requestCancellation.cancel("Model event sink failed");
                throw error;
            }
        };
    }

    /** Maps a sink failure to a non-retryable diagnostic exception while preserving JaException codes. */
    static JaException normalizeSinkFailure(Throwable sinkError) {
        Throwable unwrapped = sinkError;
        while (unwrapped instanceof CompletionException && unwrapped.getCause() != null) {
            unwrapped = unwrapped.getCause();
        }
        if (unwrapped instanceof JaException jaException) {
            return sanitizeFailure(jaException);
        }
        return JaException.internalError(
                "Model event sink failed: "
                        + SensitiveDataSanitizer.sanitizeDiagnostic(unwrapped.getMessage(), 256),
                unwrapped);
    }

    /**
     * Terminates the stream on failure while ensuring a throwing sink never leaves
     * {@link EventStream#result()} hung or causes duplicate calls to a failed sink.
     */
    static void failTerminal(
            AssistantMessageAccumulator accumulator,
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream,
            JaException failure,
            AtomicReference<Throwable> sinkFailure) {
        AssistantMessage errorMessage = accumulator.error(failure);
        AssistantMessageEvent.Error errorEvent = new AssistantMessageEvent.Error(
                errorMessage.stopReason(), errorMessage, failure);
        if (sinkFailure.get() != null) {
            stream.fail(errorEvent, failure);
            return;
        }
        try {
            if (!accumulator.failStream(errorEvent, failure)) {
                stream.fail(errorEvent, failure);
            }
        } catch (Throwable sinkError) {
            sinkFailure.compareAndSet(null, sinkError);
            failure.addSuppressed(sinkError);
            stream.fail(errorEvent, failure);
        }
    }

    /** Closes a registration without replacing the actual provider outcome. */
    private static void closeRegistration(AutoCloseable registration) {
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn("Failed to close provider cancellation registration", error);
        }
    }

    /**
     * Per-attempt protocol parser contract.
     *
     * @author kongweiguang
     */
    protected interface StreamParser {
        /** Handles one decoded upstream event. */
        void onEvent(SseEvent event);

        /** Validates terminal markers and builds the successful final message. */
        AssistantMessage complete();

        /** Finalizes invalid partial tool calls before an error becomes visible. */
        default void onError(JaException error) {
            // Protocols with partial tool state override this hook.
        }
    }
}
