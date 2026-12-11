package com.strgmai.worker.process;

import java.util.concurrent.CompletableFuture;

/** An inference server's process, which the worker started, or found again after it restarted. */
public interface InferenceServerProcess {
    long pid();

    boolean isAlive();

    /** Asks the process to stop. */
    void stop();

    /** Kills the process. */
    void kill();

    /** Completes once the process has ended. */
    CompletableFuture<ProcessExit> onExit();
}
