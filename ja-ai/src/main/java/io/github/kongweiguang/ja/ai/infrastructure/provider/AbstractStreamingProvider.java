/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.domain.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.domain.spi.SseEvent;
import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.domain.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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

    /** Returns the codec for protocol request and argument mapping. */
    protected final JsonCodec codec() {
        return codec;
    }

    /**
     * Starts the template on a virtual thread and returns its observable stream immediately.
     *
     * <p>The method is final so no protocol adapter can accidentally bypass the visible-output retry
     * boundary or the atomic terminal event/result handling.
     */
    @Override
    public final EventStream<AssistantMessageEvent, AssistantMessage> stream(
            CompletionRequest request, CancellationToken cancellation) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(cancellation, "cancellation");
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
        Thread.startVirtualThread(() -> execute(request, requestCancellation, parentRegistration, stream));
        return stream;
    }

    /** Executes the retry loop and guarantees exactly one terminal transition. */
    private void execute(
            CompletionRequest request,
            CancellationTokenSource requestCancellation,
            AutoCloseable parentRegistration,
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream) {
        AssistantMessageAccumulator accumulator = new AssistantMessageAccumulator(request, stream);
        try {
            String credential = resolveCredential(request);
            accumulator.start();
            int attempt = 1;
            while (true) {
                requestCancellation.throwIfCancelled();
                StreamParser parser = createParser(request, accumulator);
                try {
                    HttpRequestSpec httpRequest = buildRequest(request, credential);
                    transport.streamSse(httpRequest, parser::onEvent, requestCancellation);
                    AssistantMessage message = parser.complete();
                    requestCancellation.throwIfCancelled();
                    stream.complete(new AssistantMessageEvent.Done(message.stopReason(), message), message);
                    return;
                } catch (Throwable error) {
                    JaException failure = normalize(error, requestCancellation);
                    try {
                        parser.onError(failure);
                    } catch (RuntimeException parserError) {
                        failure.addSuppressed(parserError);
                    }
                    if (retryPolicy.shouldRetry(
                            attempt, failure, accumulator.hasEmittedVisibleOutput())) {
                        Duration delay = retryPolicy.nextDelay(attempt, failure);
                        LOGGER.warn(
                                "Model request attempt {} failed with {}; retrying in {} ms",
                                attempt,
                                failure.code(),
                                delay.toMillis());
                        awaitDelay(delay, requestCancellation);
                        attempt++;
                        continue;
                    }
                    AssistantMessage errorMessage = accumulator.error(failure);
                    stream.fail(
                            new AssistantMessageEvent.Error(
                                    errorMessage.stopReason(), errorMessage, failure),
                            failure);
                    return;
                }
            }
        } catch (Throwable error) {
            JaException failure = normalize(error, requestCancellation);
            AssistantMessage errorMessage = accumulator.error(failure);
            stream.fail(
                    new AssistantMessageEvent.Error(errorMessage.stopReason(), errorMessage, failure),
                    failure);
        } finally {
            closeRegistration(parentRegistration);
            requestCancellation.close();
        }
    }

    /** Resolves a secret without logging its value or retaining it in the model reference. */
    private String resolveCredential(CompletionRequest request) {
        String credentialId = request.model().credentialId();
        if (credentialId == null || credentialId.isBlank()) {
            throw JaException.unauthorized("No credential id configured for model provider");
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
            return JaException.cancelled(cancellation.reason(), error);
        }
        Throwable unwrapped = error;
        while (unwrapped instanceof CompletionException && unwrapped.getCause() != null) {
            unwrapped = unwrapped.getCause();
        }
        if (unwrapped instanceof JaException jaException) {
            return jaException;
        }
        if (unwrapped instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return JaException.cancelled("Provider thread was interrupted", unwrapped);
        }
        if (unwrapped instanceof SocketTimeoutException) {
            return JaException.networkTimeout("Provider request timed out", unwrapped);
        }
        if (unwrapped instanceof IOException) {
            return JaException.providerError("Provider I/O failed: " + unwrapped.getMessage(), true, null, unwrapped);
        }
        return JaException.internalError("Provider adapter failed: " + unwrapped.getMessage(), unwrapped);
    }

    /** Waits for backoff with a latch so cancellation does not need to wait for the full delay. */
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
            cancelled.await(timeoutNanos, TimeUnit.NANOSECONDS);
            cancellation.throwIfCancelled();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw JaException.cancelled("Retry backoff was interrupted", error);
        } finally {
            closeRegistration(registration);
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
