/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import java.time.Duration;

/**
 * ServiceLoader adapter between the domain factory SPI and the infrastructure composition root.
 *
 * @author kongweiguang
 */
public final class DefaultProviderRegistryFactory
        implements io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistryFactory {
    /** Creates defaults sharing one owned transport across all built-in providers including Gemini. */
    @Override
    public ProviderRegistry createDefault(CredentialResolver credentials) {
        return createDefault(
                new OkHttpTransport(),
                new JacksonJsonCodec(),
                credentials,
                RetryPolicy.exponential(3, Duration.ofMillis(200), Duration.ofSeconds(5)));
    }

    /** Creates defaults with a custom transport and the default Jackson 2 codec. */
    @Override
    public ProviderRegistry createDefault(
            HttpTransport transport, CredentialResolver credentials, RetryPolicy retryPolicy) {
        return createDefault(transport, new JacksonJsonCodec(), credentials, retryPolicy);
    }

    /** Delegates fully explicit ports and registers the native Google Gemini provider. */
    @Override
    public ProviderRegistry createDefault(
            HttpTransport transport,
            JsonCodec codec,
            CredentialResolver credentials,
            RetryPolicy retryPolicy) {
        return ProviderRegistryFactory.createDefault(transport, codec, credentials, retryPolicy);
    }
}
