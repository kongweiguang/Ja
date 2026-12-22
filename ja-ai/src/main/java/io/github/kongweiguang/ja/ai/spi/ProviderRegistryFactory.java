/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.spi;

import io.github.kongweiguang.ja.ai.http.OkHttpTransportOptions;
import io.github.kongweiguang.ja.ai.json.JsonCodec;

/**
 * Service-loaded composition SPI allowing the domain registry to obtain defaults without infrastructure imports.
 *
 * @author kongweiguang
 */
public interface ProviderRegistryFactory {
    /** Creates built-in providers with implementation-selected default transport and codec. */
    ProviderRegistry createDefault(CredentialResolver credentials);

    /**
     * Creates built-in providers with an owned default transport tuned by the supplied options.
     *
     * <p>The default delegates to {@link #createDefault(CredentialResolver)} so existing custom SPI
     * implementations stay source-compatible.
     */
    default ProviderRegistry createDefault(
            CredentialResolver credentials, OkHttpTransportOptions transportOptions) {
        return createDefault(credentials);
    }

    /** Creates built-in providers with a custom transport and default codec. */
    ProviderRegistry createDefault(
            HttpTransport transport, CredentialResolver credentials, RetryPolicy retryPolicy);

    /** Creates built-in providers with fully explicit ports. */
    ProviderRegistry createDefault(
            HttpTransport transport,
            JsonCodec codec,
            CredentialResolver credentials,
            RetryPolicy retryPolicy);
}
