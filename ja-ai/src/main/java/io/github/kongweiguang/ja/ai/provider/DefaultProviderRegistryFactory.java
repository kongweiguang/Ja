/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.provider;

import io.github.kongweiguang.ja.ai.http.OkHttpTransportOptions;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;

/**
 * ServiceLoader adapter between the domain factory SPI and the infrastructure composition root.
 *
 * @author kongweiguang
 */
public final class DefaultProviderRegistryFactory
        implements io.github.kongweiguang.ja.ai.spi.ProviderRegistryFactory {
    /** Creates defaults sharing one owned transport across all built-in providers including Gemini. */
    @Override
    public ProviderRegistry createDefault(CredentialResolver credentials) {
        return createDefault(credentials, OkHttpTransportOptions.defaults());
    }

    /** Creates defaults sharing one owned transport tuned by the supplied options. */
    @Override
    public ProviderRegistry createDefault(
            CredentialResolver credentials, OkHttpTransportOptions transportOptions) {
        return ProviderRegistryFactory.createDefault(credentials, transportOptions);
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
