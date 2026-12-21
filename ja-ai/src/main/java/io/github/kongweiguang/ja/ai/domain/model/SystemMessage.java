/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * System instructions and ordered named prompt sections; null section values mean removal on replay.
 *
 * @author kongweiguang
 * @param content base instruction text
 * @param sections ordered named sections, with null representing removal
 * @param timestamp message creation time
 */
public record SystemMessage(String content, Map<String, String> sections, Instant timestamp)
        implements Message {
    /** Copies sections while deliberately permitting null removal markers. */
    public SystemMessage {
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(sections, "sections");
        Objects.requireNonNull(timestamp, "timestamp");
        LinkedHashMap<String, String> copy = new LinkedHashMap<>();
        sections.forEach((key, value) -> copy.put(Objects.requireNonNull(key, "section name"), value));
        sections = Collections.unmodifiableMap(copy);
    }

    /** Creates a system message without named sections. */
    public static SystemMessage of(String content) {
        return new SystemMessage(content, Map.of(), Instant.now());
    }
}
