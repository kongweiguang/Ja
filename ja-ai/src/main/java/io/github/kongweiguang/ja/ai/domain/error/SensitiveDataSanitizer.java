/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.error;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared credential-redaction utility used by HTTP diagnostics, provider errors, tool results, and logs.
 *
 * <p>Redaction happens before optional truncation so a bounded diagnostic can never cut through a secret
 * and leave a partial credential behind.
 *
 * @author kongweiguang
 */
public final class SensitiveDataSanitizer {
    private static final String REDACTED = "[redacted]";
    private static final String PLACEHOLDER = "\u0001ja-redacted\u0001";
    private static final String SECRET_KEY_GROUP =
            "(?:api[_-]?key|x-api-key|authorization|access[_-]?token|refresh[_-]?token|id[_-]?token"
                    + "|token|client[_-]?secret|secret|password|passwd)";

    private static final Pattern JSON_SECRET = Pattern.compile(
            "(?i)(\"" + SECRET_KEY_GROUP + "\"\\s*:\\s*)"
                    + "(?:\"(?:[^\"\\\\]|\\\\.)*\"|[^,}\\]\\s]+)");
    private static final Pattern AUTHORIZATION_BEARER = Pattern.compile(
            "(?i)\\bbearer\\s+[A-Za-z0-9._~+/=\\[\\]-]+");
    private static final Pattern SK_KEY = Pattern.compile(
            "(?i)\\bsk-[A-Za-z0-9_-]+");
    private static final Pattern KEY_VALUE_SECRET = Pattern.compile(
            "(?i)\\b(" + SECRET_KEY_GROUP + ")\\b(\\s*[:=]\\s*)"
                    + "(?!(?:bearer|basic)\\b)(?!\\[redacted\\])"
                    + "(\"(?:[^\"\\\\]|\\\\.)*\"|'[^']*'|[^\\s,;}\\]]+)");

    /** Prevents instantiation of this stateless utility. */
    private SensitiveDataSanitizer() {
    }

    /**
     * Replaces common credential values with {@code [redacted]} while keeping surrounding diagnostic text.
     *
     * @param text diagnostic or error text, possibly {@code null}
     * @return redacted text, or {@code null} when supplied {@code null}
     */
    public static String sanitize(String text) {
        if (text == null) {
            return null;
        }
        String sanitized = replaceJsonSecrets(text);
        sanitized = replaceAuthorizationBearer(sanitized);
        sanitized = replaceSkKeys(sanitized);
        sanitized = replaceKeyValueSecrets(sanitized);
        return sanitized.replace(PLACEHOLDER, REDACTED);
    }

    /**
     * Redacts credentials first and then truncates to at most {@code maxChars} characters.
     *
     * @param text diagnostic text, possibly {@code null}
     * @param maxChars non-negative maximum result length
     * @return bounded redacted diagnostic, or {@code null} when supplied {@code null}
     */
    public static String sanitizeDiagnostic(String text, int maxChars) {
        if (text == null) {
            return null;
        }
        if (maxChars < 0) {
            throw new IllegalArgumentException("maxChars cannot be negative");
        }
        String sanitized = sanitize(text);
        if (sanitized.length() <= maxChars) {
            return sanitized;
        }
        if (maxChars <= 3) {
            return sanitized.substring(0, maxChars);
        }
        return sanitized.substring(0, maxChars - 3) + "...";
    }

    /** Replaces quoted JSON credential values while preserving the key name for readability. */
    private static String replaceJsonSecrets(String text) {
        Matcher matcher = JSON_SECRET.matcher(text);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            String replacement = matcher.group(1) + "\"" + PLACEHOLDER + "\"";
            matcher.appendReplacement(output, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(output);
        return output.toString();
    }

    /** Keeps the Bearer scheme marker but removes the token value. */
    private static String replaceAuthorizationBearer(String text) {
        Matcher matcher = AUTHORIZATION_BEARER.matcher(text);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            String matched = matcher.group();
            int schemeEnd = matched.indexOf(' ');
            String replacement = schemeEnd > 0
                    ? matched.substring(0, schemeEnd) + " " + PLACEHOLDER
                    : PLACEHOLDER;
            matcher.appendReplacement(output, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(output);
        return output.toString();
    }

    /** Removes bare upstream API keys beginning with the standard {@code sk-} prefix. */
    private static String replaceSkKeys(String text) {
        Matcher matcher = SK_KEY.matcher(text);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(output, Matcher.quoteReplacement(PLACEHOLDER));
        }
        matcher.appendTail(output);
        return output.toString();
    }

    /** Replaces {@code key=value} and header-style credential assignments. */
    private static String replaceKeyValueSecrets(String text) {
        Matcher matcher = KEY_VALUE_SECRET.matcher(text);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            String value = matcher.group(3);
            String replacement = matcher.group(1) + matcher.group(2);
            if (value.startsWith("\"")) {
                replacement += "\"" + PLACEHOLDER + "\"";
            } else if (value.startsWith("'")) {
                replacement += "'" + PLACEHOLDER + "'";
            } else {
                replacement += PLACEHOLDER;
            }
            matcher.appendReplacement(output, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(output);
        return output.toString();
    }
}
