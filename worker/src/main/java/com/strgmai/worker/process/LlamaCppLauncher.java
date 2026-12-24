package com.strgmai.worker.process;

import static com.strgmai.worker.api.model.InstanceRole.MAIN;

import com.strgmai.types.ModelInstanceId;
import com.strgmai.worker.api.model.InstanceRole;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.model.InstanceRequest;
import com.strgmai.worker.service.InferenceServerLauncher;
import com.strgmai.worker.service.InferenceServerProcess;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Starts llama.cpp's servers as processes of their own, with their output in a log file per instance. A process
 * outlives the worker. After the worker restarts, it finds the process again by the process id. The worker finds the
 * process only while its command line still names the instance's server and port. So a process that took the id after
 * the server ended is never mistaken for the server.
 */
// TODO(#204): a launcher for each engine that the worker runs, chosen by the engine that the start names (D421)
@Component
public class LlamaCppLauncher implements InferenceServerLauncher {
    private static final Logger log = LoggerFactory.getLogger(LlamaCppLauncher.class);
    private static final String LIBRARY_PATH_VARIABLE = "LD_LIBRARY_PATH";
    /** llama.cpp reads its arguments from these variables too, which could turn its memory fit off (D398). */
    private static final String LLAMA_ARGUMENT_VARIABLES = "LLAMA_ARG_";
    /** llama-server's {@code --api-key} reads this variable too: a second key that DECK doesn't hold (#528). */
    private static final String LLAMA_API_KEY_VARIABLE = "LLAMA_API_KEY";

    private final WorkerProperties properties;

    /**
     * Checks the models' arguments and the helpers' arguments against llama.cpp's rules, and the inference key file.
     * Any argument that breaks the rules stops the worker, and so does a key file that doesn't hold the key alone
     * (#528). Each main start checks the key file again.
     */
    public LlamaCppLauncher(final WorkerProperties properties) {
        LlamaCppArguments.check(properties.models(), properties.llamaCpp().helperArgs());
        try {
            LlamaCppKeyFile.check(properties.inferenceKeyFile());
        } catch (IOException exception) {
            throw new UncheckedIOException(exception.getMessage(), exception);
        }
        log.info("The inference key file {} holds a key", properties.inferenceKeyFile());
        this.properties = properties;
    }

    @Override
    public InferenceServerProcess start(
            final ModelInstanceId instanceId,
            final InstanceRequest request,
            final int port
    ) throws IOException {
        // the file may have changed since the worker started, and llama-server reads it again at each start (#528)
        if (request.role() == MAIN) {
            LlamaCppKeyFile.check(properties.inferenceKeyFile());
        }
        Files.createDirectories(properties.logDirectory());
        final var logFile = properties.logDirectory()
                .resolve(instanceId + "-" + request.role().getValue() + ".log");
        final var command = LlamaCppCommands.command(properties, request, port);
        final var processBuilder = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(Redirect.appendTo(logFile.toFile()));
        withoutLlamaArguments(processBuilder.environment());
        final var libraryPath = properties.llamaCpp().libraryPath();
        if (libraryPath != null) {
            processBuilder.environment().put(LIBRARY_PATH_VARIABLE, libraryPath.toString());
        }
        final var process = processBuilder.start();
        log.info(
                "Started {} for instance {} on port {}: process {}, its output in {}",
                serverOf(request.role()).getFileName(),
                instanceId,
                port,
                process.pid(),
                logFile
        );
        log.debug("Instance {}'s command: {}", instanceId, String.join(" ", command));
        return new OsProcess(process.toHandle(), process);
    }

    /** Removes the variables that llama.cpp would read as arguments, which the worker's own environment may hold. */
    static void withoutLlamaArguments(final Map<String, String> environment) {
        environment.keySet().removeIf(name -> name.startsWith(LLAMA_ARGUMENT_VARIABLES)
                || name.equals(LLAMA_API_KEY_VARIABLE));
    }

    @Override
    public Optional<InferenceServerProcess> find(
            final long pid,
            final InstanceRole role,
            final int port
    ) {
        final var server = serverOf(role);
        return ProcessHandle.of(pid)
                .filter(ProcessHandle::isAlive)
                .filter(handle -> runsServer(handle, server, port))
                .map(handle -> new OsProcess(handle, null));
    }

    /** The server that a role's instance runs: llama-server for a main instance, rpc-server for a helper. */
    private Path serverOf(final InstanceRole role) {
        return role == MAIN ? properties.llamaCpp().llamaServer() : properties.llamaCpp().rpcServer();
    }

    /** Whether the process's command line names {@code server} and {@code port}. */
    private static boolean runsServer(
            final ProcessHandle handle,
            final Path server,
            final int port
    ) {
        final var commandLine = handle.info().commandLine();
        if (commandLine.isEmpty()) {
            log.warn(
                    "Process {}'s command line can't be read, so it isn't taken for an inference server",
                    handle.pid()
            );
            return false;
        }
        final var words = Arrays.asList(commandLine.get().split(" "));
        return words.contains(server.toString()) && words.contains(String.valueOf(port));
    }
}
