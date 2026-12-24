package com.strgmai.worker.process;

import static com.strgmai.worker.process.LlamaCppArguments.LOAD_MODE_ARG;
import static com.strgmai.worker.process.LlamaCppArguments.setsLoadMode;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;

import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.model.InstanceRequest;
import java.util.ArrayList;
import java.util.List;

/**
 * llama.cpp's command for an instance. A main instance is {@code llama-server}, which answers with the inference key. A
 * split model's main instance also names its helpers ({@code --rpc}).
 *
 * <p>A main instance maps its model file ({@code --load-mode mmap}, D428), unless its model's {@code main-args} set a
 * load mode. llama.cpp's default mode, {@code auto}, stops mapping when a device lacks mmap support, as a board's
 * integrated GPU does. llama.cpp then reads the tensors that stay on the CPU, such as Qwen4's n-gram table, into the
 * server's own memory. The board's GPU borrows that same memory, and DECK's memory plan assumes no second copy of the
 * weights in it (#462). The map costs a slower load: on a board, Qwen3.6-35B-A3B loaded in 115 s, against 73 s.
 *
 * <p>A helper is {@code rpc-server}. llama.cpp calls this server insecure, so it listens only on the link between the
 * workers. Neither server is told how to place the layers: llama.cpp's own memory fit places them (D398).
 */
public final class LlamaCppCommands {
    private static final String MMAP_LOAD_MODE = "mmap";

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
                    command.addAll(List.of(LOAD_MODE_ARG, MMAP_LOAD_MODE));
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
}
