/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.http;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.time.Duration;
import java.util.Objects;

/**
 * Tuning and timeout configuration for OkHttp-backed transports.
 *
 * @author kongweiguang
 * @param connectTimeout TCP/TLS connect timeout (positive)
 * @param readTimeout socket read timeout (positive)
 * @param writeTimeout socket write timeout (positive)
 * @param callTimeout optional overall call timeout, or {@code null} for no transport-level cap
 * @param maxRequests maximum total concurrent dispatcher requests
 * @param maxRequestsPerHost maximum concurrent dispatcher requests per host
 * @param maxIdleConnections maximum idle pooled connections
 * @param keepAliveDuration idle connection keep-alive duration (positive)
 */
public record OkHttpTransportOptions(
        Duration connectTimeout,
        Duration readTimeout,
        Duration writeTimeout,
        Duration callTimeout,
        int maxRequests,
        int maxRequestsPerHost,
        int maxIdleConnections,
        Duration keepAliveDuration) {
    /** Default TCP/TLS connect timeout. */
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    /** Default socket read timeout. */
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(120);
    /** Default socket write timeout. */
    public static final Duration DEFAULT_WRITE_TIMEOUT = Duration.ofSeconds(30);
    /** Default total concurrent dispatcher requests. */
    public static final int DEFAULT_MAX_REQUESTS = 128;
    /** Default concurrent dispatcher requests per host. */
    public static final int DEFAULT_MAX_REQUESTS_PER_HOST = 64;
    /** Default idle pooled connections. */
    public static final int DEFAULT_MAX_IDLE_CONNECTIONS = 16;
    /** Default idle connection keep-alive duration. */
    public static final Duration DEFAULT_KEEP_ALIVE_DURATION = Duration.ofMinutes(5);

    private static final OkHttpTransportOptions DEFAULTS = new OkHttpTransportOptions(
            DEFAULT_CONNECT_TIMEOUT,
            DEFAULT_READ_TIMEOUT,
            DEFAULT_WRITE_TIMEOUT,
            null,
            DEFAULT_MAX_REQUESTS,
            DEFAULT_MAX_REQUESTS_PER_HOST,
            DEFAULT_MAX_IDLE_CONNECTIONS,
            DEFAULT_KEEP_ALIVE_DURATION);

    /** Enforces strictly positive timeouts and consistent dispatcher/pool bounds. */
    public OkHttpTransportOptions {
        requirePositive(connectTimeout, "connectTimeout");
        requirePositive(readTimeout, "readTimeout");
        requirePositive(writeTimeout, "writeTimeout");
        if (callTimeout != null) {
            requirePositive(callTimeout, "callTimeout");
        }
        if (maxRequests < 1) {
            throw JaException.invalidArgument("maxRequests must be >= 1");
        }
        if (maxRequestsPerHost < 1) {
            throw JaException.invalidArgument("maxRequestsPerHost must be >= 1");
        }
        if (maxRequestsPerHost > maxRequests) {
            throw JaException.invalidArgument("maxRequestsPerHost must be <= maxRequests");
        }
        if (maxIdleConnections < 0) {
            throw JaException.invalidArgument("maxIdleConnections must be >= 0");
        }
        requirePositive(keepAliveDuration, "keepAliveDuration");
    }

    /** Returns the shared production default transport options. */
    public static OkHttpTransportOptions defaults() {
        return DEFAULTS;
    }

    /** Creates a new builder initialized with {@link #defaults()}. */
    public static Builder builder() {
        return new Builder();
    }

    /** Validates that a required duration is non-null and strictly greater than zero. */
    private static void requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw JaException.invalidArgument(name + " must be positive");
        }
    }

    /** Mutable builder initialized from {@link #defaults()}. */
    public static final class Builder {
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
        private Duration readTimeout = DEFAULT_READ_TIMEOUT;
        private Duration writeTimeout = DEFAULT_WRITE_TIMEOUT;
        private Duration callTimeout;
        private int maxRequests = DEFAULT_MAX_REQUESTS;
        private int maxRequestsPerHost = DEFAULT_MAX_REQUESTS_PER_HOST;
        private int maxIdleConnections = DEFAULT_MAX_IDLE_CONNECTIONS;
        private Duration keepAliveDuration = DEFAULT_KEEP_ALIVE_DURATION;

        private Builder() {
        }

        /** Sets the TCP/TLS connect timeout. */
        public Builder connectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
            return this;
        }

        /** Sets the socket read timeout. */
        public Builder readTimeout(Duration readTimeout) {
            this.readTimeout = readTimeout;
            return this;
        }

        /** Sets the socket write timeout. */
        public Builder writeTimeout(Duration writeTimeout) {
            this.writeTimeout = writeTimeout;
            return this;
        }

        /** Sets the optional overall call timeout ({@code null} disables it). */
        public Builder callTimeout(Duration callTimeout) {
            this.callTimeout = callTimeout;
            return this;
        }

        /** Sets the maximum total concurrent dispatcher requests. */
        public Builder maxRequests(int maxRequests) {
            this.maxRequests = maxRequests;
            return this;
        }

        /** Sets the maximum concurrent dispatcher requests per host. */
        public Builder maxRequestsPerHost(int maxRequestsPerHost) {
            this.maxRequestsPerHost = maxRequestsPerHost;
            return this;
        }

        /** Sets the maximum idle pooled connections. */
        public Builder maxIdleConnections(int maxIdleConnections) {
            this.maxIdleConnections = maxIdleConnections;
            return this;
        }

        /** Sets the idle connection keep-alive duration. */
        public Builder keepAliveDuration(Duration keepAliveDuration) {
            this.keepAliveDuration = keepAliveDuration;
            return this;
        }

        /** Builds and validates an immutable {@link OkHttpTransportOptions} instance. */
        public OkHttpTransportOptions build() {
            return new OkHttpTransportOptions(
                    connectTimeout,
                    readTimeout,
                    writeTimeout,
                    callTimeout,
                    maxRequests,
                    maxRequestsPerHost,
                    maxIdleConnections,
                    keepAliveDuration);
        }
    }
}
