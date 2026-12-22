/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.error;

import java.util.List;
import java.util.Locale;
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
    private static final List<String> SENSITIVE_KEY_SUFFIXES = List.of(
            "apikey", "authorization", "token", "secret", "secrets", "password",
            "passwd", "pwd", "credential", "credentials", "privatekey", "secretkey", "cookie");

    private static final Pattern AUTHORIZATION_SCHEME = Pattern.compile(
            "(?i)\\b(bearer|basic)\\s+[^\\s,;}\"']+");
    private static final Pattern SK_KEY = Pattern.compile(
            "(?i)\\bsk-[A-Za-z0-9_-]+");
    private static final Pattern URL_CREDENTIAL = Pattern.compile(
            "(?i)\\b([a-z][a-z0-9+.-]*://)([^\\s/@?#\"'<>]+)@");
    private static final Pattern KEY_VALUE_CANDIDATE = Pattern.compile(
            "(?<![A-Za-z0-9_.-])([A-Za-z][A-Za-z0-9_.-]*)(\\s*[:=]\\s*)");

    /** Prevents instantiation of this stateless utility. */
    private SensitiveDataSanitizer() {
    }

    /**
     * Returns whether a field or header name conventionally carries a credential.
     *
     * <p>Names are compared case-insensitively after removing separators and punctuation, so
     * {@code x-api-key}, {@code api_key}, and {@code apiKey} share one classification rule with
     * JSON and key-value redaction. Plural token-accounting names such as {@code max_tokens}
     * remain non-sensitive.
     *
     * @param key field, header, or JSON key name, possibly {@code null}
     * @return {@code true} when the key name is credential-bearing
     */
    public static boolean isSensitiveKeyName(String key) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        StringBuilder normalized = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (c >= 'a' && c <= 'z' || c >= '0' && c <= '9') {
                normalized.append(c);
            }
        }
        if (normalized.length() == 0) {
            return false;
        }
        String compact = normalized.toString();
        for (String suffix : SENSITIVE_KEY_SUFFIXES) {
            if (compact.endsWith(suffix)) {
                return true;
            }
        }
        return false;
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
        sanitized = replaceAuthorizationSchemes(sanitized);
        sanitized = replaceSkKeys(sanitized);
        sanitized = replaceUrlCredentials(sanitized);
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

    /**
     * Replaces quoted JSON credential values while preserving the key name for readability.
     *
     * <p>Uses a linear character scan instead of a regex alternation loop so long quoted JSON
     * strings (e.g. 8 KB tool summaries) never trigger {@link StackOverflowError} in Java's
     * backtracking {@code Pattern} engine.
     */
    private static String replaceJsonSecrets(String text) {
        StringBuilder output = new StringBuilder(text.length());
        int length = text.length();
        int scanPosition = 0;
        int copyPosition = 0;
        while (scanPosition < length) {
            int keyQuoteStart = text.indexOf('"', scanPosition);
            if (keyQuoteStart < 0) {
                break;
            }
            int keyEndExclusive = scanQuoted(text, keyQuoteStart, '"');
            // Unterminated quote at EOF cannot be a JSON object key.
            if (keyEndExclusive <= keyQuoteStart + 1 || text.charAt(keyEndExclusive - 1) != '"') {
                break;
            }
            int colonIndex = keyEndExclusive;
            while (colonIndex < length && Character.isWhitespace(text.charAt(colonIndex))) {
                colonIndex++;
            }
            if (colonIndex >= length || text.charAt(colonIndex) != ':') {
                // Step back onto the closing quote so an unmatched quote like
                // size=5" payload={"password":"x"} restarts at the real key's opening quote
                // instead of skipping past it, while staying strictly O(n).
                scanPosition = Math.max(keyQuoteStart + 1, keyEndExclusive - 1);
                continue;
            }
            int valueStart = colonIndex + 1;
            while (valueStart < length && Character.isWhitespace(text.charAt(valueStart))) {
                valueStart++;
            }
            String keyName = text.substring(keyQuoteStart + 1, keyEndExclusive - 1);
            if (!isSensitiveKeyName(keyName)) {
                // Resume at the value so credentials nested inside non-sensitive objects remain visible.
                scanPosition = valueStart;
                continue;
            }
            if (valueStart >= length) {
                break;
            }
            char first = text.charAt(valueStart);
            if (first == '"') {
                int valueEnd = scanQuoted(text, valueStart, '"');
                output.append(text, copyPosition, valueStart);
                output.append('"').append(PLACEHOLDER).append('"');
                copyPosition = valueEnd;
                scanPosition = valueEnd;
            } else {
                int valueEnd = scanJsonUnquoted(text, valueStart);
                if (valueEnd == valueStart) {
                    scanPosition = valueStart;
                    continue;
                }
                output.append(text, copyPosition, valueStart);
                output.append('"').append(PLACEHOLDER).append('"');
                copyPosition = valueEnd;
                scanPosition = valueEnd;
            }
        }
        output.append(text, copyPosition, length);
        return output.toString();
    }

    /** Keeps the Bearer or Basic scheme marker but removes the credential value. */
    private static String replaceAuthorizationSchemes(String text) {
        Matcher matcher = AUTHORIZATION_SCHEME.matcher(text);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            String replacement = matcher.group(1) + " " + PLACEHOLDER;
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

    /**
     * Replaces URL userinfo credentials without matching plain email addresses: a scheme prefix and
     * an {@code @} before any path or query delimiter are both required.
     */
    private static String replaceUrlCredentials(String text) {
        Matcher matcher = URL_CREDENTIAL.matcher(text);
        StringBuffer output = new StringBuffer();
        while (matcher.find()) {
            String replacement = matcher.group(1) + PLACEHOLDER + "@";
            matcher.appendReplacement(output, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(output);
        return output.toString();
    }

    /**
     * Replaces {@code key=value} and header-style credential assignments using the shared key predicate.
     * Non-sensitive keys advance only past their separator so nested assignments in values remain visible.
     */
    private static String replaceKeyValueSecrets(String text) {
        Matcher matcher = KEY_VALUE_CANDIDATE.matcher(text);
        StringBuilder output = new StringBuilder(text.length());
        int scanPosition = 0;
        int copyPosition = 0;
        while (matcher.find(scanPosition)) {
            if (!isSensitiveKeyName(matcher.group(1))) {
                scanPosition = matcher.end();
                continue;
            }
            int valueStart = matcher.end();
            if (valueStart >= text.length()) {
                break;
            }
            if (startsWithAuthorizationScheme(text, valueStart)) {
                scanPosition = valueStart;
                continue;
            }
            char first = text.charAt(valueStart);
            if (first == '"' || first == '\'') {
                int valueEnd = scanQuoted(text, valueStart, first);
                output.append(text, copyPosition, valueStart);
                output.append(first).append(PLACEHOLDER).append(first);
                copyPosition = valueEnd;
                scanPosition = valueEnd;
            } else {
                int valueEnd = scanUnquoted(text, valueStart);
                if (valueEnd == valueStart) {
                    scanPosition = valueStart;
                    continue;
                }
                output.append(text, copyPosition, valueStart);
                output.append(PLACEHOLDER);
                copyPosition = valueEnd;
                scanPosition = valueEnd;
            }
        }
        output.append(text, copyPosition, text.length());
        return output.toString();
    }

    /** Detects an authorization scheme word so its credential token is redacted only once. */
    private static boolean startsWithAuthorizationScheme(String text, int start) {
        return startsWithWord(text, start, "bearer") || startsWithWord(text, start, "basic");
    }

    /** Checks a case-insensitive word at {@code start} followed by whitespace or end of text. */
    private static boolean startsWithWord(String text, int start, String word) {
        int end = start + word.length();
        return end <= text.length()
                && text.regionMatches(true, start, word, 0, word.length())
                && (end == text.length() || Character.isWhitespace(text.charAt(end)));
    }

    /** Finds the end of a quoted assignment value while respecting escaped quote characters. */
    private static int scanQuoted(String text, int start, char quote) {
        int index = start + 1;
        while (index < text.length()) {
            char c = text.charAt(index);
            if (c == '\\' && index + 1 < text.length()) {
                index += 2;
                continue;
            }
            if (c == quote) {
                return index + 1;
            }
            index++;
        }
        return text.length();
    }

    /** Finds the end of an unquoted assignment value using the diagnostic delimiter set. */
    private static int scanUnquoted(String text, int start) {
        int index = start;
        while (index < text.length()) {
            char c = text.charAt(index);
            if (Character.isWhitespace(c) || c == ',' || c == ';' || c == '}') {
                break;
            }
            index++;
        }
        return index;
    }

    /** Finds the end of an unquoted JSON scalar before the next structural delimiter. */
    private static int scanJsonUnquoted(String text, int start) {
        int index = start;
        while (index < text.length()) {
            char c = text.charAt(index);
            if (Character.isWhitespace(c) || c == ',' || c == '}' || c == ']') {
                break;
            }
            index++;
        }
        return index;
    }
}
