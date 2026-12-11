package ai.strgm.worker.mapper;

import static java.util.Objects.requireNonNullElse;

import ai.strgm.worker.api.model.ErrorBody;
import ai.strgm.worker.api.model.ErrorResponse;
import ai.strgm.worker.api.model.GpuStatus;
import ai.strgm.worker.api.model.Instance;
import ai.strgm.worker.api.model.InstanceHelper;
import ai.strgm.worker.api.model.InstanceStart;
import ai.strgm.worker.api.model.Instances;
import ai.strgm.worker.api.model.NetworkLink;
import ai.strgm.worker.api.model.StorageStatus;
import ai.strgm.worker.api.model.WorkerStatus;
import ai.strgm.worker.model.HelperRef;
import ai.strgm.worker.model.InstanceRequest;
import ai.strgm.worker.model.InstanceSnapshot;
import ai.strgm.worker.model.WorkerResources;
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
        return new InstanceRequest(instanceStart.getRole(), instanceStart.getModel(), instanceStart.getContextWindow(),
                requireNonNullElse(instanceStart.getShare(), WHOLE_MODEL), helpers);
    }

    public static Instance instance(final InstanceSnapshot snapshot) {
        return new Instance(snapshot.id(), snapshot.request().role(), snapshot.request().model(), snapshot.request().share(),
                snapshot.state(), snapshot.address(), snapshot.failure(), snapshot.createdAt().toEpochMilli());
    }

    public static Instances instances(final List<InstanceSnapshot> snapshots) {
        return new Instances(snapshots.stream()
                .map(WorkerApiMapper::instance)
                .toList());
    }

    public static WorkerStatus workerStatus(final WorkerResources resources) {
        return new WorkerStatus(
                new GpuStatus(resources.memoryBytes(), resources.freeMemoryBytes(), resources.memoryBandwidthBytesPerSecond(),
                        resources.fp16Teraflops()),
                new NetworkLink(resources.linkAddress(), resources.linkBytesPerSecond()),
                new StorageStatus(resources.storageReadBytesPerSecond()));
    }

    public static ErrorResponse errorResponse(
            final String message,
            final String type,
            final @Nullable String param
    ) {
        return new ErrorResponse(new ErrorBody(message, type).param(param));
    }
}
