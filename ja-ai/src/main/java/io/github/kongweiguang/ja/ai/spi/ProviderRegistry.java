/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.spi;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.http.OkHttpTransportOptions;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thread-safe open provider registry; newest matching registration wins without modifying existing code.
 *
 * @author kongweiguang
 */
public final class ProviderRegistry implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProviderRegistry.class);

    private final CopyOnWriteArrayList<ModelProvider> providers = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<AutoCloseable> ownedResources = new CopyOnWriteArrayList<>();

    /** Creates an empty registry for explicit composition. */
    public ProviderRegistry() {
    }

    /** Creates built-in providers through the service-loaded infrastructure composition root. */
    public static ProviderRegistry createDefault(CredentialResolver credentials) {
        return factory().createDefault(credentials);
    }

    /** Creates built-in providers with an owned default transport tuned by the supplied options. */
    public static ProviderRegistry createDefault(
            CredentialResolver credentials, OkHttpTransportOptions transportOptions) {
        Objects.requireNonNull(credentials, "credentials");
        Objects.requireNonNull(transportOptions, "transportOptions");
        return factory().createDefault(credentials, transportOptions);
    }

    /** Creates built-in providers with a custom transport and default codec. */
    public static ProviderRegistry createDefault(
            HttpTransport transport, CredentialResolver credentials, RetryPolicy retryPolicy) {
        return factory().createDefault(transport, credentials, retryPolicy);
    }

    /** Creates built-in providers with fully explicit ports and no vendor types in this API. */
    public static ProviderRegistry createDefault(
            HttpTransport transport,
            JsonCodec codec,
            CredentialResolver credentials,
            RetryPolicy retryPolicy) {
        return factory().createDefault(transport, codec, credentials, retryPolicy);
    }

    /** Creates a registry from an initial provider snapshot. */
    public ProviderRegistry(Collection<? extends ModelProvider> initialProviders) {
        providers.addAll(initialProviders);
    }

    /** Registers a provider; a later matching registration takes precedence for open extension. */
    public ProviderRegistry register(ModelProvider provider) {
        providers.add(Objects.requireNonNull(provider, "provider"));
        return this;
    }

    /**
     * Registers an owned resource (for example, a factory-created default {@link HttpTransport})
     * to be closed when {@link #close()} runs.
     *
     * <p>Caller-owned transports must not be passed here so their lifecycle stays with the caller.
     */
    public ProviderRegistry ownResource(AutoCloseable resource) {
        ownedResources.add(Objects.requireNonNull(resource, "resource"));
        return this;
    }

    /**
     * Idempotently closes resources owned by this registry, leaving caller-owned transports open.
     */
    @Override
    public void close() {
        List<AutoCloseable> toClose = new ArrayList<>(ownedResources);
        ownedResources.clear();
        for (int index = toClose.size() - 1; index >= 0; index--) {
            try {
                toClose.get(index).close();
            } catch (Exception error) {
                LOGGER.warn("Failed to close provider registry resource", error);
            }
        }
    }

    /** Resolves the newest provider whose strategy accepts the model. */
    public ModelProvider resolve(ModelRef model) {
        Objects.requireNonNull(model, "model");
        List<ModelProvider> snapshot = new ArrayList<>(providers);
        for (int index = snapshot.size() - 1; index >= 0; index--) {
            ModelProvider provider = snapshot.get(index);
            if (provider.supports(model)) {
                return provider;
            }
        }
        throw JaException.providerNotFound(model.api());
    }

    /** Returns an immutable point-in-time provider snapshot. */
    public List<ModelProvider> providers() {
        return List.copyOf(providers);
    }

    /** Loads the composition factory while keeping this domain package infrastructure-neutral. */
    private static ProviderRegistryFactory factory() {
        try {
            return ServiceLoader.load(ProviderRegistryFactory.class)
                    .findFirst()
                    .orElseThrow(() -> JaException.internalError(
                            "No ProviderRegistryFactory service is installed", null));
        } catch (ServiceConfigurationError error) {
            throw JaException.internalError("Invalid ProviderRegistryFactory service", error);
        }
    }
}
