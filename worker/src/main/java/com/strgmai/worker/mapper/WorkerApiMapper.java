package com.strgmai.worker.mapper;

import static java.util.Objects.requireNonNullElse;

import com.strgmai.worker.api.model.ConfiguredModel;
import com.strgmai.worker.api.model.ConfiguredModels;
import com.strgmai.worker.api.model.ErrorBody;
import com.strgmai.worker.api.model.ErrorResponse;
import com.strgmai.worker.api.model.GpuStatus;
import com.strgmai.worker.api.model.Instance;
import com.strgmai.worker.api.model.InstanceHelper;
import com.strgmai.worker.api.model.InstanceStart;
import com.strgmai.worker.api.model.Instances;
import com.strgmai.worker.api.model.NetworkLink;
import com.strgmai.worker.api.model.StorageStatus;
import com.strgmai.worker.api.model.WorkerStatus;
import com.strgmai.worker.model.ConfiguredModelFiles;
import com.strgmai.worker.model.HelperRef;
import com.strgmai.worker.model.InstanceRequest;
import com.strgmai.worker.model.InstanceSnapshot;
import com.strgmai.worker.model.WorkerResources;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Between the worker API's models and the worker's domain records. */
public final class WorkerApiMapper {
    /** A part's share when the request names none: a model on one worker has all of it. */
    private static final double WHOLE_MODEL = 1.0;

    private WorkerApiMapper() {}

    public static InstanceRequest instanceRequest(final InstanceStart instanceStart) {
        final var helpers = requireNonNullElse(instanceStart.getHelpers(), List.<InstanceHelper>of()).stream()
                .map(helper -> new HelperRef(helper.getAddress(), helper.getShare()))
                .toList();
        return new InstanceRequest(
                instanceStart.getRole(),
                instanceStart.getModel(),
                instanceStart.getContextWindow(),
                requireNonNullElse(instanceStart.getShare(), WHOLE_MODEL),
                helpers
        );
    }

    public static Instance instance(final InstanceSnapshot snapshot) {
        return new Instance(
                snapshot.id(),
                snapshot.request().role(),
                snapshot.request().model(),
                snapshot.request().share(),
                snapshot.state(),
                snapshot.address(),
                snapshot.failure(),
                snapshot.createdAt().toEpochMilli()
        );
    }

    public static Instances instances(final List<InstanceSnapshot> snapshots) {
        return new Instances(snapshots.stream()
                .map(WorkerApiMapper::instance)
                .toList());
    }

    public static ConfiguredModels configuredModels(
            final List<ConfiguredModelFiles> allModelFiles
    ) {
        return new ConfiguredModels(allModelFiles.stream()
                .map(modelFiles -> new ConfiguredModel(
                        modelFiles.modelName(),
                        modelFiles.fileState()
                ))
                .toList());
    }

    public static WorkerStatus workerStatus(final WorkerResources resources) {
        final var engines = resources.engines().stream()
                .sorted()
                .toList();
        return new WorkerStatus(
                new GpuStatus(resources.memoryBytes(), resources.freeMemoryBytes(), resources.memoryBandwidthBytesPerSecond(),
                        resources.fp16Teraflops()),
                new NetworkLink(
                        resources.linkAddress(),
                        resources.linkBytesPerSecond(),
                        resources.linkState()
                ),
                new StorageStatus(resources.storageReadBytesPerSecond()),
                engines,
                resources.configurationRevision());
    }

    public static ErrorResponse errorResponse(
            final String message,
            final String type,
            final @Nullable String param
    ) {
        return errorResponse(message, type, param, null);
    }

    public static ErrorResponse errorResponse(
            final String message,
            final String type,
            final @Nullable String param,
            final @Nullable String code
    ) {
        return new ErrorResponse(new ErrorBody(message, type).param(param).code(code));
    }
}
