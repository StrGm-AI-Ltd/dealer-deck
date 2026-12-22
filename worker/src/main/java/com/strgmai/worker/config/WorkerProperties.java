package com.strgmai.worker.config;

import com.strgmai.types.IpAddress;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.model.ModelFile;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * The worker's configuration: its keys, its addresses, what it reports of its hardware, where llama.cpp is, and the
 * models that it runs itself. DECK names a model, never a command. A main instance's model comes from {@code models},
 * and a helper is the same program whatever the model (D421). So nobody can run anything else through the worker's API.
 *
 * <p>A key that the worker doesn't bind stops the worker at startup. Examples are a model's {@code helper-args} from
 * before D421, and a misspelt key.
 *
 * @param keyFile the file that holds the worker's own key, which only its DECK server has
 * @param inferenceKeyFile the file that holds the key that its main instances answer to
 * @param host the IP address that a main instance listens on, and reports
 * @param link the link that a split model's parts reach each other on, where helpers listen
 * @param gpu what the worker reports of its GPU
 * @param storageReadBytesPerSecond how fast the drive that holds the models reads them, measured beforehand
 * @param llamaCpp where llama.cpp's servers are, and how to start them
 * @param mainPorts the ports main instances listen on
 * @param helperPorts the ports helpers listen on
 * @param stateFile where the worker keeps its instances, so it finds the instances again after it restarts
 * @param logDirectory where each instance's output goes
 * @param readinessInterval how often a starting instance is asked whether it's ready
 * @param probeTimeout how long that question may take
 * @param stopGrace how long a stopping instance gets before it's killed
 * @param models the models that this worker runs itself, as main instances, by the name that DECK uses
 */
@ConfigurationProperties(prefix = "worker", ignoreUnknownFields = false)
public record WorkerProperties(
        Path keyFile,
        Path inferenceKeyFile,
        IpAddress host,
        Link link,
        Gpu gpu,
        long storageReadBytesPerSecond,
        // TODO(#204): QuarkStar as a second inference engine, beside llama.cpp (v0.7)
        LlamaCpp llamaCpp,
        PortRange mainPorts,
        PortRange helperPorts,
        Path stateFile,
        Path logDirectory,
        Duration readinessInterval,
        Duration probeTimeout,
        Duration stopGrace,
        // TODO(#204): each model's inference engine, which the worker receives (v0.7)
        @DefaultValue Map<WorkerModelName, WorkerModel> models
) {
    /**
     * The link that a worker uses for inference: its address on the link, and its speed each way, measured beforehand.
     */
    public record Link(IpAddress address, long bytesPerSecond) {}

    /**
     * The GPU: what was measured beforehand, and the files that say how much memory is free now. The measured figures
     * are the memory that models can use, the GPU's bandwidth and its performance. {@code usedMemoryFiles} hold the
     * bytes in use. Examples are amdgpu's {@code mem_info_vram_used} and {@code mem_info_gtt_used}.
     *
     * <p>On some boards, the CPU shares the memory, for example on a BC-250. On such a board, {@code memInfoFile}
     * ({@code /proc/meminfo}) also caps the free memory at what the system has available.
     */
    public record Gpu(
            long memoryBytes,
            long memoryBandwidthBytesPerSecond,
            double fp16Teraflops,
            List<Path> usedMemoryFiles,
            @Nullable Path memInfoFile
    ) {
        public Gpu {
            if (usedMemoryFiles.isEmpty()) {
                throw new IllegalArgumentException(
                        "worker.gpu.used-memory-files must name the files that say how much GPU memory is in use"
                );
            }
        }
    }

    /**
     * llama.cpp's servers. {@code libraryPath} is the directory of their shared libraries, if they need one.
     * {@code launchPrefix} goes before each command. A prefix such as {@code setsid} lets an inference server outlive a
     * restart of the worker's own service.
     *
     * <p>A helper is the same program whatever the model, since it gets its share of the model over the link (D421). So
     * {@code helperArgs} go to every helper.
     */
    public record LlamaCpp(
            Path llamaServer,
            Path rpcServer,
            @Nullable Path libraryPath,
            @DefaultValue List<String> launchPrefix,
            @DefaultValue List<String> helperArgs
    ) {}

    /** A range of ports, both ends included. */
    public record PortRange(int first, int last) {
        public PortRange {
            if (first > last) {
                throw new IllegalArgumentException(
                        "A port range's first port (%s) is after its last (%s)"
                                .formatted(first, last)
                );
            }
        }
    }

    /**
     * A model that this worker runs itself: its file, the most context that a main instance of it may hold, and its
     * arguments. The model's main instances get these arguments, besides the ones that the worker sets itself. The
     * model's arguments are llama.cpp's arguments, which {@code LlamaCppArguments} checks at startup.
     *
     * @param maxContextWindow the most tokens of context that DECK may ask for: the model's own limit, or less. A lower
     *        value bounds the memory that the context takes, since llama.cpp's fit to the board's memory never shrinks
     *        a context that it's given. Every model needs a maximum of at least 1, checked at startup
     */
    // TODO(#204): a model's arguments for each engine it runs on
    public record WorkerModel(
            ModelFile file,
            int maxContextWindow,
            @DefaultValue List<String> mainArgs
    ) {
        public WorkerModel {
            if (maxContextWindow < 1) {
                throw new IllegalArgumentException(
                        "A model needs its max-context-window, the most tokens of context DECK may ask "
                                + "for: at least 1, not " + maxContextWindow
                );
            }
        }
    }
}
