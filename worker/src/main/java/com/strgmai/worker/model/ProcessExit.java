package com.strgmai.worker.model;

import org.jspecify.annotations.Nullable;

/**
 * How an inference server's process ended: its exit code, if the worker started the process and so could read the code.
 */
public record ProcessExit(@Nullable Integer exitCode) {
    /** The reason a failed instance gives. */
    public String failure() {
        return exitCode == null ? "The inference server stopped" : "The inference server stopped with exit code " + exitCode;
    }
}
