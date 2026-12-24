package com.strgmai.worker.process;

import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;

import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.model.InstanceRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * llama.cpp's command for an instance. A main instance is {@code llama-server}, which answers with the inference key. A
 * split model's main instance also names its helpers ({@code --rpc}).
 *
 * <p>A main instance maps its model file ({@code --load-mode mmap}, D428), unless its model's {@code main-args} set a
 * load mode. llama.cpp's {@code auto} mode stops mapping when any device lacks mmap support, such as a split's helper.
 * It then reads each tensor that stays on the CPU into the process's own memory. On a board, that's the memory that the
 * GPU borrows, so DECK's memory plan assumes the map.
 *
 * <p>A helper is {@code rpc-server}. llama.cpp calls this server insecure, so it listens only on the link between the
 * workers. Neither server is told how to place the layers: llama.cpp's own memory fit places them (D398).
 */
public final class LlamaCppCommands {
    private static final String LOAD_MODE = "--load-mode";
    /** llama.cpp's two spellings of the load mode's option. */
    private static final Set<String> LOAD_MODE_OPTIONS = Set.of(LOAD_MODE, "-lm");
    private static final String MAPPED = "mmap";

    private LlamaCppCommands() {}

    public static List<String> command(
            final WorkerProperties properties,
            final InstanceRequest request,
            final int port
    ) {
        final var command = new ArrayList<>(properties.llamaCpp().launchPrefix());
        switch (request.role()) {
            case MAIN -> {
                final var workerModel = requireNonNull(
                        properties.models().get(request.model()),
                        "a model the worker runs"
                );
                command.addAll(
                        List.of(
                                properties.llamaCpp().llamaServer().toString(),
                                "-m",
                                workerModel.file().toString(),
                                "-c",
                                String.valueOf(
                                        requireNonNull(
                                                request.contextWindow(),
                                                "a main instance's context window"
                                        )
                                ),
                                "--host",
                                properties.host().value(),
                                "--port",
                                String.valueOf(port),
                                "--api-key-file",
                                properties.inferenceKeyFile().toString()
                        )
                );
                if (!request.helpers().isEmpty()) {
                    command.addAll(List.of("--rpc", request.helpers().stream()
                            .map(helper -> helper.address().value())
                            .collect(joining(","))));
                }
                if (!setsLoadMode(workerModel.mainArgs())) {
                    command.addAll(List.of(LOAD_MODE, MAPPED));
                }
                command.addAll(workerModel.mainArgs());
            }
            case HELPER -> {
                command.addAll(
                        List.of(
                                properties.llamaCpp().rpcServer().toString(),
                                "--host",
                                properties.link().address().value(),
                                "--port",
                                String.valueOf(port)
                        )
                );
                command.addAll(properties.llamaCpp().helperArgs());
            }
        }
        return command;
    }

    /** Whether a model's {@code main-args} set a load mode, in either of llama.cpp's spellings. */
    private static boolean setsLoadMode(final List<String> mainArgs) {
        return mainArgs.stream()
                .anyMatch(LOAD_MODE_OPTIONS::contains);
    }
}
