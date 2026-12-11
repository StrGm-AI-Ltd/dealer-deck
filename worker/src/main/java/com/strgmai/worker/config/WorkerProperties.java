package com.strgmai.worker.config;

import com.strgmai.types.WorkerModelName;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The worker's configuration: its keys, its addresses, what it reports of its hardware, where llama.cpp is, and the
 * models it may run. DECK names a model from {@code models}, never a command, so nobody can run anything else through
 * the worker's API.
 *
 * @param keyFile the file holding the worker's own key, which only its DECK server has
 * @param inferenceKeyFile the file holding the key its main instances answer to
 * @param host the address a main instance listens on, and reports
 * @param link the link a split model's parts reach each other on, where helpers listen
 * @param gpu what the worker reports of its GPU
 * @param storageReadBytesPerSecond how fast the drive that holds the models reads them, measured beforehand
 * @param llamaCpp where llama.cpp's servers are, and how to start them
 * @param mainPorts the ports main instances listen on
 * @param helperPorts the ports helpers listen on
 * @param stateFile where the worker keeps its instances, so it finds them again after it restarts
 * @param logDirectory where each instance's output goes
 * @param readinessInterval how often a starting instance is asked whether it's ready
 * @param probeTimeout how long that question may take
 * @param stopGrace how long a stopping instance gets before it's killed
 * @param models the models this worker may run, by the name DECK uses
 */
@ConfigurationProperties("worker")
public record WorkerProperties(
        Path keyFile,
        Path inferenceKeyFile,
        String host,
        Link link,
        Gpu gpu,
        long storageReadBytesPerSecond,
        LlamaCpp llamaCpp,
        PortRange mainPorts,
        PortRange helperPorts,
        Path stateFile,
        Path logDirectory,
        Duration readinessInterval,
        Duration probeTimeout,
        Duration stopGrace,
        @DefaultValue Map<WorkerModelName, WorkerModel> models
) {
    /** The link a worker uses for inference: its address on it, and its speed each way, measured beforehand. */
    public record Link(String address, long bytesPerSecond) {}

    /**
     * The GPU: the memory models can use, its bandwidth and performance, measured beforehand, and the files that say
     * how much of its memory is in use now, such as amdgpu's {@code mem_info_vram_used} and {@code mem_info_gtt_used}.
     */
    public record Gpu(
            long memoryBytes,
            long memoryBandwidthBytesPerSecond,
            double fp16Teraflops,
            @DefaultValue List<Path> usedMemoryFiles
    ) {}

    /**
     * llama.cpp's servers. {@code libraryPath} is their shared libraries' directory, if they need one;
     * {@code launchPrefix} goes before each command, e.g. {@code setsid}, so an inference server outlives a restart of
     * the worker's own service.
     */
    public record LlamaCpp(
            Path llamaServer,
            Path rpcServer,
            @Nullable Path libraryPath,
            @DefaultValue List<String> launchPrefix
    ) {}

    /** A range of ports, both ends included. */
    public record PortRange(int first, int last) {
        public PortRange {
            if (first > last) {
                throw new IllegalArgumentException("A port range's first port (" + first + ") is after its last (" + last + ")");
            }
        }
    }

    /**
     * A model this worker may run: its file, and the arguments llama.cpp's servers get for it, besides those the worker
     * sets itself.
     */
    public record WorkerModel(
            Path file,
            @DefaultValue List<String> mainArgs,
            @DefaultValue List<String> helperArgs
    ) {
        /**
         * The arguments that set how the layers are placed: any of them turns llama.cpp's memory fit off, and a board
         * without it can run out of memory and freeze (D398).
         */
        static final Set<String> PLACEMENT_ARGS = Set.of("-ngl", "--n-gpu-layers", "--gpu-layers", "-ts", "--tensor-split", "-ot",
                "--override-tensor", "-fit", "--fit");

        public WorkerModel {
            final var placementArgs = mainArgs.stream()
                    .filter(PLACEMENT_ARGS::contains)
                    .toList();
            if (!placementArgs.isEmpty()) {
                throw new IllegalArgumentException("A model's arguments mustn't set how its layers are placed " + placementArgs
                        + ": llama.cpp's own memory fit does it (D398)");
            }
        }
    }
}
