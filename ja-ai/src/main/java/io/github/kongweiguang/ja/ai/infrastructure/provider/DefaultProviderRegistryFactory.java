/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.infrastructure.provider;

import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;

/**
 * ServiceLoader adapter between the domain factory SPI and the infrastructure composition root.
 *
 * @author kongweiguang
 */
public final class DefaultProviderRegistryFactory
        implements io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistryFactory {
    /** Creates defaults through the infrastructure composition root. */
    @Override
    public ProviderRegistry createDefault(CredentialResolver credentials) {
        return ProviderRegistryFactory.createDefault(credentials);
    }

    /** Creates defaults with a custom transport and the default Jackson 2 codec. */
    @Override
    public ProviderRegistry createDefault(
            HttpTransport transport, CredentialResolver credentials, RetryPolicy retryPolicy) {
        return ProviderRegistryFactory.createDefault(
                transport, new JacksonJsonCodec(), credentials, retryPolicy);
    }

    /** Delegates fully explicit ports without introducing a domain-to-infrastructure dependency. */
    @Override
    public ProviderRegistry createDefault(
            HttpTransport transport,
            JsonCodec codec,
            CredentialResolver credentials,
            RetryPolicy retryPolicy) {
        return ProviderRegistryFactory.createDefault(transport, codec, credentials, retryPolicy);
    }
}
