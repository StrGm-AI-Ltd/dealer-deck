package com.strgmai.worker.process;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/** An inference server's process, which the worker started, or found again after it restarted. */
public interface InferenceServerProcess {
    long pid();

    /** When the process started, if the system says; it tells this process from a later one with the same id. */
    @Nullable Instant startedAt();

    boolean isAlive();

    /** Asks the process to stop. */
    void stop();

    /** Kills the process. */
    void kill();

    /** Completes once the process has ended. */
    CompletableFuture<ProcessExit> onExit();
}
