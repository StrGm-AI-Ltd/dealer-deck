package com.strgmai.deck.local.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Starts each piece of the LOCAL server's background work on a virtual thread of its own. An exception that ends a
 * thread, which nothing else handles, is a bug: it's logged, so that an operator sees it in the log rather than on
 * standard error.
 */
@Component
final class VirtualLifecycleThreads implements LifecycleThreads {
    private static final Logger log = LoggerFactory.getLogger(VirtualLifecycleThreads.class);

    @Override
    public void start(final String name, final Runnable work) {
        Thread.ofVirtual()
                .name(name)
                .uncaughtExceptionHandler(VirtualLifecycleThreads::logUnexpectedEnd)
                .start(work);
    }

    private static void logUnexpectedEnd(final Thread thread, final Throwable exception) {
        log.error("Thread {} ended with an unexpected error", thread.getName(), exception);
    }
}
