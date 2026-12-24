package com.strgmai.worker.process;

import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * llama.cpp's rules for a model's arguments, which belong to llama.cpp: another engine has its own (#204). A model's
 * arguments mustn't place its layers or tensors. Any such argument turns off llama.cpp's memory fit. llama.cpp then
 * puts every layer on the GPU, and a board can run out of memory and freeze (D398). A model's arguments mustn't set
 * what the worker sets itself either, since llama.cpp takes an argument's last value. The load mode is the one
 * exception: the worker sets it only when a model's arguments don't (D428).
 */
public final class LlamaCppArguments {
    /** The arguments that place the layers or tensors, and so turn llama.cpp's memory fit off. */
    static final Set<String> PLACEMENT_ARGS = Set.of(
            "-ngl",
            "--n-gpu-layers",
            "--gpu-layers",
            "-ts",
            "--tensor-split",
            "-ot",
            "--override-tensor",
            "-cmoe",
            "--cpu-moe",
            "-ncmoe",
            "--n-cpu-moe",
            "-ncffn",
            "--n-cpu-ffn",
            "-sm",
            "--split-mode",
            "-fit",
            "--fit"
    );
    /**
     * What the worker sets itself on llama-server: its model, context, address, key and helpers. The load mode isn't
     * among them, since a model may set its own (D428).
     */
    static final Set<String> MAIN_ARGS_THE_WORKER_SETS = Set.of(
            "-m",
            "--model",
            "-c",
            "--ctx-size",
            "--host",
            "--port",
            "--api-key",
            "--api-key-file",
            "--rpc"
    );
    /** What the worker sets itself on rpc-server: its address on the link, and its port. */
    static final Set<String> HELPER_ARGS_THE_WORKER_SETS = Set.of("-H", "--host", "-p", "--port");
    /** The argument that sets llama-server's load mode, in the spelling the worker writes. */
    static final String LOAD_MODE_ARG = "--load-mode";
    /** llama.cpp's two names for the load mode's argument. */
    static final Set<String> LOAD_MODE_ARGS = Set.of(LOAD_MODE_ARG, "-lm");

    private LlamaCppArguments() {}

    /** Whether a model's arguments set a load mode, however they spell its argument (D428). */
    static boolean setsLoadMode(final List<String> mainArgs) {
        return mainArgs.stream()
                .anyMatch(arg -> LOAD_MODE_ARGS.contains(asLlamaCppReadsIt(arg)));
    }

    /**
     * Checks every model's arguments, and the helpers' arguments (D421). Throws for the first argument that breaks
     * llama.cpp's rules, so the worker doesn't start.
     */
    public static void check(
            final Map<WorkerModelName, WorkerModel> models,
            final List<String> helperArgs
    ) {
        models.forEach(LlamaCppArguments::check);
        refuse(
                "The helpers' arguments",
                helperArgs,
                HELPER_ARGS_THE_WORKER_SETS,
                "mustn't set what the worker sets itself"
        );
    }

    static void check(
            final WorkerModelName modelName,
            final WorkerModel workerModel
    ) {
        final var whoseArgs = "Model %s's arguments".formatted(modelName);
        refuse(
                whoseArgs,
                workerModel.mainArgs(),
                PLACEMENT_ARGS,
                "mustn't set how its layers are placed: llama.cpp's own memory fit does it (D398)"
        );
        refuse(
                whoseArgs,
                workerModel.mainArgs(),
                MAIN_ARGS_THE_WORKER_SETS,
                "mustn't set what the worker sets itself"
        );
    }

    private static void refuse(
            final String whoseArgs,
            final List<String> args,
            final Set<String> refusedArgs,
            final String reason
    ) {
        final var found = args.stream()
                .filter(arg -> refusedArgs.contains(asLlamaCppReadsIt(arg)))
                .toList();
        if (!found.isEmpty()) {
            throw new IllegalArgumentException(
                    "%s %s: %s".formatted(whoseArgs, reason, found)
            );
        }
    }

    /**
     * An argument's name as llama.cpp reads it: a long name's underscores become dashes, and a value after = is
     * dropped.
     */
    static String asLlamaCppReadsIt(final String arg) {
        final var name = arg.contains("=") ? arg.substring(0, arg.indexOf('=')) : arg;
        return name.startsWith("--") ? name.replace('_', '-') : name;
    }
}
