/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.governance;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.Objects;

/**
 * Non-negative monetary amount paired with a normalized three-letter ISO-like currency code.
 *
 * <p>Currency mismatches fail fast rather than silently combining incompatible units, and numeric
 * comparisons use {@link BigDecimal#compareTo(BigDecimal)} so trailing decimal zeros do not alter
 * budget decisions.
 *
 * @author kongweiguang
 * @param amount non-negative monetary amount
 * @param currency normalized uppercase three-letter currency code (for example {@code "USD"})
 */
public record MoneyAmount(BigDecimal amount, String currency) {
    /** Validates non-negative amount and normalizes currency to uppercase ASCII letters. */
    public MoneyAmount {
        Objects.requireNonNull(amount, "amount");
        if (amount.signum() < 0) {
            throw JaException.invalidArgument("amount cannot be negative");
        }
        Objects.requireNonNull(currency, "currency");
        String normalized = currency.trim().toUpperCase(Locale.ROOT);
        if (!isThreeLetterCurrencyCode(normalized)) {
            throw JaException.invalidArgument("currency must be a 3-letter ISO currency code");
        }
        currency = normalized;
    }

    /** Returns a zero amount in the given currency code. */
    public static MoneyAmount zero(String currency) {
        return new MoneyAmount(BigDecimal.ZERO, currency);
    }

    /**
     * Adds another monetary amount in the same currency.
     *
     * @param other amount to add
     * @return combined amount sharing this currency
     */
    public MoneyAmount plus(MoneyAmount other) {
        Objects.requireNonNull(other, "other");
        requireSameCurrency(other);
        return new MoneyAmount(amount.add(other.amount), currency);
    }

    /**
     * Compares this amount against another amount in the same currency using numeric value rather
     * than scale-sensitive equality.
     *
     * @param other threshold amount to compare against
     * @return {@code true} when this amount is strictly greater than {@code other}
     */
    public boolean isGreaterThan(MoneyAmount other) {
        Objects.requireNonNull(other, "other");
        requireSameCurrency(other);
        return amount.compareTo(other.amount) > 0;
    }

    private void requireSameCurrency(MoneyAmount other) {
        if (!currency.equals(other.currency)) {
            throw JaException.invalidArgument(
                    "Currency mismatch: " + currency + " vs " + other.currency);
        }
    }

    private static boolean isThreeLetterCurrencyCode(String value) {
        if (value.length() != 3) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 'A' || ch > 'Z') {
                return false;
            }
        }
        return true;
    }
}
