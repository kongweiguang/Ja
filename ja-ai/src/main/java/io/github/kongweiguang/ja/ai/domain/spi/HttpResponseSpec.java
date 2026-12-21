/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable transport-neutral HTTP response.
 *
 * @author kongweiguang
 * @param statusCode HTTP status code
 * @param headers response headers
 * @param body response body, possibly empty
 */
public record HttpResponseSpec(int statusCode, Map<String, String> headers, String body) {
    /** Takes a defensive header snapshot. */
    public HttpResponseSpec {
        Objects.requireNonNull(headers, "headers");
        headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        body = body == null ? "" : body;
    }

    /** Returns whether the status is in the 2xx range. */
    public boolean isSuccessful() {
        return statusCode >= 200 && statusCode < 300;
    }

    /** Returns a header using case-insensitive HTTP semantics, or null when absent. */
    public String header(String name) {
        return headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElse(null);
    }
}
