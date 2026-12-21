/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Transport-neutral HTTP request value.
 *
 * @author kongweiguang
 * @param uri absolute request URI
 * @param method HTTP method
 * @param headers request headers
 * @param body optional UTF-8 request body
 */
public record HttpRequestSpec(URI uri, String method, Map<String, String> headers, String body) {
    /** Copies headers and normalizes the method without imposing a transport implementation. */
    public HttpRequestSpec {
        Objects.requireNonNull(uri, "uri");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(headers, "headers");
        if (method.isBlank()) {
            throw new IllegalArgumentException("method cannot be blank");
        }
        method = method.toUpperCase(Locale.ROOT);
        headers = Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }

    /** Creates a JSON-style POST request; the transport owns the actual media type. */
    public static HttpRequestSpec post(URI uri, Map<String, String> headers, String body) {
        return new HttpRequestSpec(uri, "POST", headers, body);
    }
}
