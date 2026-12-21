/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Composable credential resolver factories for environment, maps, fixed values, and fallback chains.
 *
 * @author kongweiguang
 */
public final class Credentials implements CredentialResolver {
    private final List<CredentialResolver> delegates;

    /** Creates a composite which preserves resolver priority. */
    private Credentials(List<CredentialResolver> delegates) {
        this.delegates = List.copyOf(delegates);
    }

    /** Resolves each non-blank credential id directly from a process environment variable. */
    public static Credentials fromEnvironment() {
        return new Credentials(List.of(credentialId -> {
            if (credentialId == null || credentialId.isBlank()) {
                return Optional.empty();
            }
            return Optional.ofNullable(System.getenv(credentialId))
                    .filter(value -> !value.isBlank());
        }));
    }

    /** Creates a resolver from an immutable snapshot of credential-id values. */
    public static Credentials ofMap(Map<String, String> values) {
        Objects.requireNonNull(values, "values");
        Map<String, String> copy = new LinkedHashMap<>(values);
        return new Credentials(List.of(credentialId -> Optional.ofNullable(copy.get(credentialId))
                .filter(value -> !value.isBlank())));
    }

    /** Creates a resolver which returns the same secret for every non-blank id. */
    public static Credentials fixed(String credential) {
        Objects.requireNonNull(credential, "credential");
        return new Credentials(List.of(credentialId -> credentialId == null || credentialId.isBlank()
                ? Optional.empty()
                : Optional.of(credential).filter(value -> !value.isBlank())));
    }

    /** Creates a resolver for one explicit credential id. */
    public static Credentials fixed(String credentialId, String credential) {
        return ofMap(Map.of(credentialId, credential));
    }

    /** Creates a first-present-wins fallback chain. */
    public static Credentials composite(CredentialResolver... resolvers) {
        return composite(Arrays.asList(resolvers));
    }

    /** Creates a first-present-wins fallback chain from a list snapshot. */
    public static Credentials composite(List<? extends CredentialResolver> resolvers) {
        Objects.requireNonNull(resolvers, "resolvers");
        return new Credentials(new ArrayList<>(resolvers));
    }

    /** Returns the first present non-blank credential without exposing values in logs. */
    @Override
    public Optional<String> resolve(String credentialId) {
        for (CredentialResolver delegate : delegates) {
            Optional<String> resolved = delegate.resolve(credentialId);
            if (resolved != null && resolved.isPresent() && !resolved.get().isBlank()) {
                return resolved;
            }
        }
        return Optional.empty();
    }
}
