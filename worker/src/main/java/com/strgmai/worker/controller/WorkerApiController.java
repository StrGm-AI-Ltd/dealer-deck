package com.strgmai.worker.controller;

import static org.springframework.http.HttpStatus.ACCEPTED;

import com.strgmai.types.ModelInstanceId;
import com.strgmai.worker.api.model.ConfiguredModels;
import com.strgmai.worker.api.model.Instance;
import com.strgmai.worker.api.model.InstanceStart;
import com.strgmai.worker.api.model.Instances;
import com.strgmai.worker.api.model.WorkerStatus;
import com.strgmai.worker.api.server.InstancesApi;
import com.strgmai.worker.api.server.ModelsApi;
import com.strgmai.worker.api.server.StatusApi;
import com.strgmai.worker.mapper.WorkerApiMapper;
import com.strgmai.worker.service.InstanceService;
import com.strgmai.worker.service.ModelFileService;
import com.strgmai.worker.service.WorkerStatusService;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/**
 * The worker API (worker.yaml): its status, its models and their files, and the instances that DECK starts, lists and
 * stops.
 */
@RestController
public class WorkerApiController implements StatusApi, ModelsApi, InstancesApi {
    private final InstanceService instanceService;
    private final WorkerStatusService workerStatusService;
    private final ModelFileService modelFileService;

    public WorkerApiController(
            final InstanceService instanceService,
            final WorkerStatusService workerStatusService,
            final ModelFileService modelFileService
    ) {
        this.instanceService = instanceService;
        this.workerStatusService = workerStatusService;
        this.modelFileService = modelFileService;
    }

    @Override
    public ResponseEntity<WorkerStatus> getWorkerStatus() {
        return ResponseEntity.ok(WorkerApiMapper.workerStatus(workerStatusService.resources()));
    }

    @Override
    public ResponseEntity<ConfiguredModels> listModels() {
        return ResponseEntity.ok(WorkerApiMapper.configuredModels(modelFileService.modelFiles()));
    }

    @Override
    public ResponseEntity<Instances> listInstances() {
        return ResponseEntity.ok(WorkerApiMapper.instances(instanceService.instances()));
    }

    @Override
    public ResponseEntity<Instance> getInstance(final ModelInstanceId instanceId) {
        return ResponseEntity.ok(WorkerApiMapper.instance(instanceService.instance(instanceId)));
    }

    @Override
    public ResponseEntity<Instance> startInstance(
            final ModelInstanceId instanceId,
            final InstanceStart instanceStart
    ) {
        final var started = instanceService.start(
                instanceId,
                WorkerApiMapper.instanceRequest(InstanceStartChecks.checked(instanceStart))
        );
        final var instance = WorkerApiMapper.instance(started.instance());
        return started.created() ? ResponseEntity.created(URI.create("/instances/" + instanceId)).body(instance)
                : ResponseEntity.ok(instance);
    }

    @Override
    public ResponseEntity<Instance> stopInstance(final ModelInstanceId instanceId) {
        return ResponseEntity.status(ACCEPTED)
                .body(WorkerApiMapper.instance(instanceService.stop(instanceId)));
    }
}
