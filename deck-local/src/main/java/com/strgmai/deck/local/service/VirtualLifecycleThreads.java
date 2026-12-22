package com.strgmai.deck.local.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Starts each piece of the LOCAL server's background work on a virtual thread of its own. Nothing else handles an
 * exception that ends such a thread, so the exception is a bug. It's logged, so that an operator sees it in the log
 * rather than on standard error.
 */
@Component
final class VirtualLifecycleThreads implements LifecycleThreads {
    private static final Logger log = LoggerFactory.getLogger(VirtualLifecycleThreads.class);

    @Override
    public Thread startThread(final String threadName, final Runnable work) {
        return Thread.ofVirtual()
                .name(threadName)
                .uncaughtExceptionHandler(VirtualLifecycleThreads::logUnexpectedEnd)
                .start(work);
    }

    private static void logUnexpectedEnd(final Thread thread, final Throwable exception) {
        log.error("Thread {} ended with an unexpected error", thread.getName(), exception);
    }
}
