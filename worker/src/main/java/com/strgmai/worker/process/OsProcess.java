package com.strgmai.worker.process;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;

/** An inference server's operating-system process; {@code process} is set when the worker started it in this run. */
final class OsProcess implements InferenceServerProcess {
    private final ProcessHandle handle;
    private final @Nullable Process process;

    OsProcess(final ProcessHandle handle, final @Nullable Process process) {
        this.handle = handle;
        this.process = process;
    }

    @Override
    public long pid() {
        return handle.pid();
    }

    @Override
    public @Nullable Instant startedAt() {
        return handle.info().startInstant().orElse(null);
    }

    @Override
    public boolean isAlive() {
        return handle.isAlive();
    }

    @Override
    public void stop() {
        handle.destroy();
    }

    @Override
    public void kill() {
        handle.destroyForcibly();
    }

    @Override
    public CompletableFuture<ProcessExit> onExit() {
        // only a child's exit code can be read; one found again after a restart just ends
        return process != null ? process.onExit().thenApply(ended -> new ProcessExit(ended.exitValue()))
                : handle.onExit().thenApply(ended -> new ProcessExit(null));
    }
}
