/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.internal;

import java.util.Objects;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Named virtual-thread factory for explicit bounded ThreadPoolExecutor construction.
 *
 * @author kongweiguang
 */
public final class NamedVirtualThreadFactory implements ThreadFactory {
    private final String prefix;
    private final AtomicLong sequence = new AtomicLong();

    /** Creates a factory with a diagnostic thread-name prefix. */
    public NamedVirtualThreadFactory(String prefix) {
        this.prefix = Objects.requireNonNull(prefix, "prefix");
    }

    /** Creates an unstarted virtual thread with a unique diagnostic name. */
    @Override
    public Thread newThread(Runnable runnable) {
        return Thread.ofVirtual()
                .name(prefix + sequence.incrementAndGet())
                .unstarted(Objects.requireNonNull(runnable, "runnable"));
    }
}
