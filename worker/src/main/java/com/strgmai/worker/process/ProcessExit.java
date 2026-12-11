package com.strgmai.worker.process;

import org.jspecify.annotations.Nullable;

/** How an inference server's process ended: its exit code, when the worker started it and so could read it. */
public record ProcessExit(@Nullable Integer exitCode) {
    /** The reason a failed instance gives. */
    public String failure() {
        return exitCode == null ? "The inference server stopped" : "The inference server stopped with exit code " + exitCode;
    }
}
