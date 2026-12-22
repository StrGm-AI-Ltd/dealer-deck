package com.strgmai.worker.process;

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
 * <p>A helper is {@code rpc-server}. llama.cpp calls this server insecure, so it listens only on the link between the
 * workers. Neither server is told how to place the layers: llama.cpp's own memory fit places them (D398).
 */
public final class LlamaCppCommands {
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
