/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.infrastructure.provider.google.GoogleGeminiProvider;
import java.time.Duration;
import java.util.Objects;
import okhttp3.OkHttpClient;

/**
 * Composition root for default providers, keeping OkHttp and Jackson out of the domain registry API.
 *
 * @author kongweiguang
 */
public final class ProviderRegistryFactory {
    /** Prevents instantiation of this static composition root. */
    private ProviderRegistryFactory() {
    }

    /** Creates all built-in providers with a default owned OkHttp transport and bounded retries. */
    public static ProviderRegistry createDefault(CredentialResolver credentials) {
        return createDefault(
                new OkHttpTransport(),
                new JacksonJsonCodec(),
                credentials,
                RetryPolicy.exponential(3, Duration.ofMillis(200), Duration.ofSeconds(5)));
    }

    /** Creates all built-in providers around a caller-owned OkHttp client. */
    public static ProviderRegistry createDefault(
            OkHttpClient client, CredentialResolver credentials, RetryPolicy retryPolicy) {
        return createDefault(
                new OkHttpTransport(client), new JacksonJsonCodec(), credentials, retryPolicy);
    }

    /** Creates all built-in providers with fully explicit infrastructure ports. */
    public static ProviderRegistry createDefault(
            HttpTransport transport,
            JsonCodec codec,
            CredentialResolver credentials,
            RetryPolicy retryPolicy) {
        Objects.requireNonNull(transport, "transport");
        Objects.requireNonNull(codec, "codec");
        Objects.requireNonNull(credentials, "credentials");
        Objects.requireNonNull(retryPolicy, "retryPolicy");
        return new ProviderRegistry()
                .register(new OpenAiCompletionsProvider(transport, codec, credentials, retryPolicy))
                .register(new OpenAiResponsesProvider(transport, codec, credentials, retryPolicy))
                .register(new AnthropicMessagesProvider(transport, codec, credentials, retryPolicy))
                .register(new GoogleGeminiProvider(transport, codec, credentials, retryPolicy))
                .register(new MockModelProvider(codec));
    }
}
