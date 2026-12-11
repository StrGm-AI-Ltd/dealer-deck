package com.strgmai.worker.process;

import static java.time.temporal.ChronoUnit.MILLIS;

import com.strgmai.types.InstanceId;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.model.InstanceRequest;
import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * Starts llama.cpp's servers as processes of their own, with their output in a log file per instance. A process
 * outlives the worker, so the worker finds it again by its id and start time after it restarts.
 */
@Component
public class LlamaCppLauncher implements InferenceServerLauncher {
    private static final String LIBRARY_PATH_VARIABLE = "LD_LIBRARY_PATH";

    private final WorkerProperties properties;

    public LlamaCppLauncher(final WorkerProperties properties) {
        this.properties = properties;
    }

    @Override
    public InferenceServerProcess start(
            final InstanceId instanceId,
            final InstanceRequest request,
            final int port
    ) throws IOException {
        Files.createDirectories(properties.logDirectory());
        final var log = properties.logDirectory().resolve(instanceId + "-" + request.role().getValue() + ".log");
        final var processBuilder = new ProcessBuilder(LlamaCppCommands.command(properties, request, port))
                .redirectErrorStream(true)
                .redirectOutput(Redirect.appendTo(log.toFile()));
        final var libraryPath = properties.llamaCpp().libraryPath();
        if (libraryPath != null) {
            processBuilder.environment().put(LIBRARY_PATH_VARIABLE, libraryPath.toString());
        }
        final var process = processBuilder.start();
        return new OsProcess(process.toHandle(), process);
    }

    @Override
    public Optional<InferenceServerProcess> find(final long pid, final @Nullable Instant startedAt) {
        return ProcessHandle.of(pid)
                .filter(ProcessHandle::isAlive)
                .filter(handle -> startedAt == null || handle.info().startInstant()
                        .map(start -> start.truncatedTo(MILLIS).equals(startedAt.truncatedTo(MILLIS)))
                        .orElse(false))
                .map(handle -> new OsProcess(handle, null));
    }
}
