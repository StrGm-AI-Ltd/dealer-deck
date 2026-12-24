package com.strgmai.worker.service;

import static com.strgmai.util.Nulls.mapNullable;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.api.model.InstanceState.FAILED;
import static com.strgmai.worker.api.model.InstanceState.STARTING;
import static com.strgmai.worker.api.model.InstanceState.STOPPING;
import static java.lang.Thread.currentThread;
import static java.time.Instant.now;
import static java.util.Optional.empty;

import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.IpAddress;
import com.strgmai.worker.api.model.InstanceRole;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import com.strgmai.worker.config.WorkerProperties.PortRange;
import com.strgmai.worker.exception.InstanceConflictException;
import com.strgmai.worker.exception.InvalidInstanceStartException;
import com.strgmai.worker.exception.LinkDownException;
import com.strgmai.worker.exception.ModelFilesMissingException;
import com.strgmai.worker.exception.UnknownInstanceException;
import com.strgmai.worker.model.InstanceRequest;
import com.strgmai.worker.model.InstanceSnapshot;
import com.strgmai.worker.model.StartedInstance;
import com.strgmai.worker.model.StoredInstance;
import com.strgmai.worker.model.ProcessExit;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The instances that this worker runs: starting, stopping and listing them, as DECK asks.
 * <ul>
 * <li>A start returns at once. A starting instance becomes {@code running} once its inference server answers. If the
 * server stops first, the instance becomes {@code failed}.</li>
 * <li>A stop asks the server to stop, and kills it after the grace period. Once the server has ended, the instance is
 * gone.</li>
 * <li>The instances are kept in a file with their processes, so the worker finds the instances again after it restarts.
 * A process that ended meanwhile is a failed instance.</li>
 * </ul>
 * One lock guards the instances. The lock is a {@code ReentrantLock}, not {@code synchronized}, because the file is
 * written under the lock. On Java 21, a virtual thread that waits for I/O inside {@code synchronized} keeps its carrier
 * thread.
 */
@Service
public class InstanceService {
    private static final Logger log = LoggerFactory.getLogger(InstanceService.class);
    private static final String STOPPED_WHILE_AWAY = "The inference server stopped while the worker wasn't running";

    private final WorkerProperties properties;
    private final ModelFileService modelFileService;
    private final InferenceServerLauncher launcher;
    private final ReadinessProbe readinessProbe;
    private final InstanceStore store;
    private final HostInterfaces hostInterfaces;
    private final ReentrantLock lock = new ReentrantLock();
    /** Every instance, oldest first. */
    private final Map<ModelInstanceId, InstanceRecord> instances = new LinkedHashMap<>();

    public InstanceService(
            final WorkerProperties properties,
            final InferenceServerLauncher launcher,
            final ReadinessProbe readinessProbe,
            final InstanceStore store,
            final ModelFileService modelFileService,
            final HostInterfaces hostInterfaces
    ) {
        this.properties = properties;
        this.modelFileService = modelFileService;
        this.launcher = launcher;
        this.readinessProbe = readinessProbe;
        this.store = store;
        this.hostInterfaces = hostInterfaces;
        log.info(
                "The worker runs {} on {} (main instances on ports {}–{}) and {} (helpers on ports {}–{})",
                properties.models().keySet(),
                properties.host(),
                properties.mainPorts().first(),
                properties.mainPorts().last(),
                properties.link().address(),
                properties.helperPorts().first(),
                properties.helperPorts().last()
        );
        lock.lock();
        try {
            store.load().forEach(this::findAgain);
            save();
            log.info(
                    "The worker found {} instances from its last run: {} still running or starting, {} failed",
                    instances.size(),
                    instances.values().stream()
                            .filter(instanceRecord -> instanceRecord.process() != null)
                            .count(),
                    instances.values().stream()
                            .filter(instanceRecord -> instanceRecord.state() == FAILED)
                            .count()
            );
        } finally {
            lock.unlock();
        }
    }

    /**
     * An instance that the worker kept from an earlier run: its process if the process still runs, or the reason that
     * it doesn't.
     */
    private void findAgain(final StoredInstance stored) {
        final var process = mapNullable(
                stored.pid(),
                pid -> launcher.find(pid, stored.request().role(), stored.port()).orElse(null)
        );
        if (stored.state() == STOPPING && process == null) {
            return;
        }
        final var instanceRecord = new InstanceRecord(
                stored.id(),
                stored.request(),
                stored.port(),
                stored.createdAt(),
                stored.state(),
                stored.failure(),
                process
        );
        instances.put(stored.id(), instanceRecord);
        if (process == null) {
            if (stored.state() != FAILED) {
                log.warn(
                        "Instance {}'s inference server stopped while the worker wasn't running",
                        stored.id()
                );
                instanceRecord.markFailed(STOPPED_WHILE_AWAY);
            }
            return;
        }
        log.info(
                "Instance {} ({} of {}, {}) found again: its server still runs as process {}",
                stored.id(),
                stored.request().role().getValue(),
                stored.request().model(),
                stored.state().getValue(),
                process.pid()
        );
        watchExit(instanceRecord, process);
        switch (stored.state()) {
            case STARTING -> awaitReady(instanceRecord, process);
            case STOPPING -> stopProcess(process);
            case RUNNING, FAILED -> {
                // nothing to wait for
            }
        }
    }

    /** Starts the instance, or returns it unchanged if it exists and was started the same way. */
    public StartedInstance start(final ModelInstanceId instanceId, final InstanceRequest request) {
        // a helper is the same program whatever the model, so only a main instance needs its model in the configuration
        // (D421). The model's files are read before the lock. Missing files refuse only a new instance: a repeat of a
        // running instance returns that instance unchanged
        final Optional<Path> missingFile = request.role() == MAIN
                ? modelFileService.missingFile(configuredMainModel(request).file())
                : empty();
        // a part of a split reaches the others on the link, so it needs the link up (D429). A one-board instance
        // doesn't
        final var linkDown = isPartOfASplit(request)
                && hostInterfaces.linkStateOf(properties.link().address()) == DOWN;
        lock.lock();
        try {
            final var existing = instances.get(instanceId);
            if (existing != null) {
                if (!existing.request().equals(request)) {
                    throw new InstanceConflictException(instanceId);
                }
                log.debug(
                        "Instance {} was already started the same way; it's unchanged",
                        instanceId
                );
                return new StartedInstance(snapshot(existing), false);
            }
            missingFile.ifPresent(file -> {
                throw new ModelFilesMissingException(request.model(), file);
            });
            if (linkDown) {
                throw new LinkDownException(properties.link().address());
            }
            final var instanceRecord = launch(instanceId, request, freePort(request.role()));
            save();
            return new StartedInstance(snapshot(instanceRecord), true);
        } finally {
            lock.unlock();
        }
    }

    /** Whether {@code request} starts a part of a split: a helper, or a main instance with helpers. */
    private static boolean isPartOfASplit(final InstanceRequest request) {
        return request.role() == HELPER || !request.helpers().isEmpty();
    }

    /**
     * The configured model that a main instance's request names. Throws if the configuration doesn't name the model.
     * Also throws if the request has no context window, or a context window above the model's maximum.
     */
    private WorkerModel configuredMainModel(final InstanceRequest request) {
        final var model = properties.models().get(request.model());
        if (model == null) {
            throw new InvalidInstanceStartException(
                    "This worker isn't configured to run " + request.model(),
                    "model"
            );
        }
        final var contextWindow = request.contextWindow();
        if (contextWindow == null) {
            throw new InvalidInstanceStartException(
                    "A main instance needs a contextWindow",
                    "contextWindow"
            );
        }
        if (contextWindow > model.maxContextWindow()) {
            throw new InvalidInstanceStartException(
                    "Model %s takes at most %s tokens of context, not %s"
                            .formatted(
                                    request.model(),
                                    model.maxContextWindow(),
                                    contextWindow
                            ),
                    "contextWindow"
            );
        }
        return model;
    }

    /**
     * Starts the instance's server, and records the instance before watching the server. So a server that ends at once
     * finds its instance, and fails it.
     */
    private InstanceRecord launch(
            final ModelInstanceId instanceId,
            final InstanceRequest request,
            final int port
    ) {
        try {
            final var process = launcher.start(instanceId, request, port);
            final var instanceRecord = new InstanceRecord(
                    instanceId,
                    request,
                    port,
                    now(),
                    STARTING,
                    null,
                    process
            );
            instances.put(instanceId, instanceRecord);
            log.info(
                    "Instance {} is starting: {} of {}, share {}, port {}, helpers: {}",
                    instanceId,
                    request.role().getValue(),
                    request.model(),
                    request.share(),
                    port,
                    request.helpers().size()
            );
            watchExit(instanceRecord, process);
            awaitReady(instanceRecord, process);
            return instanceRecord;
        } catch (IOException exception) {
            log.warn(
                    "The inference server for instance {} couldn't be started",
                    instanceId,
                    exception
            );
            final var instanceRecord = new InstanceRecord(instanceId, request, port, now(), FAILED,
                    "The inference server couldn't be started: " + exception.getMessage(), null);
            instances.put(instanceId, instanceRecord);
            return instanceRecord;
        }
    }

    /** The lowest port of the role's range that no instance uses. */
    private int freePort(final InstanceRole role) {
        final PortRange ports = role == MAIN ? properties.mainPorts() : properties.helperPorts();
        final var usedPorts = instances.values().stream()
                .filter(instanceRecord -> instanceRecord.request().role() == role)
                .map(InstanceRecord::port)
                .toList();
        return IntStream.rangeClosed(ports.first(), ports.last())
                .filter(port -> !usedPorts.contains(port))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Every port from %s to %s is in use".formatted(ports.first(), ports.last())
                ));
    }

    /** Once the process ends, a stopping instance is gone, and any other instance has failed. */
    private void watchExit(
            final InstanceRecord instanceRecord,
            final InferenceServerProcess process
    ) {
        process.onExit()
                .thenAccept(exit -> ended(instanceRecord, process, exit))
                .exceptionally(failure -> {
                    // for example, the state file couldn't be saved. The instance's end is in memory, and the next save
                    // keeps it
                    log.error(
                            "Instance {}'s end couldn't be recorded",
                            instanceRecord.id(),
                            failure
                    );
                    return null;
                });
    }

    private void ended(
            final InstanceRecord instanceRecord,
            final InferenceServerProcess process,
            final ProcessExit exit
    ) {
        lock.lock();
        try {
            if (instances.get(instanceRecord.id()) != instanceRecord || instanceRecord.process() != process) {
                return;
            }
            if (instanceRecord.state() == STOPPING) {
                instances.remove(instanceRecord.id());
                log.info(
                        "Instance {} is gone: its server has ended ({})",
                        instanceRecord.id(),
                        exit.failure()
                );
            } else if (instanceRecord.state() != FAILED) {
                log.warn(
                        "Instance {}'s inference server ended by itself: {}",
                        instanceRecord.id(),
                        exit.failure()
                );
                instanceRecord.markFailed(exit.failure());
            }
            save();
        } finally {
            lock.unlock();
        }
    }

    /**
     * At each interval, asks the starting instance's server whether it's ready, until the server is ready or the
     * instance stops starting.
     */
    private void awaitReady(
            final InstanceRecord instanceRecord,
            final InferenceServerProcess process
    ) {
        final var host = hostOf(instanceRecord.request().role());
        Thread.ofVirtual().name("ready-" + instanceRecord.id()).start(() -> {
            while (isStarting(instanceRecord)) {
                if (readinessProbe.isReady(instanceRecord.request().role(), host, instanceRecord.port())) {
                    markRunning(instanceRecord, process);
                    return;
                }
                try {
                    Thread.sleep(properties.readinessInterval());
                } catch (InterruptedException exception) {
                    currentThread().interrupt();
                    return;
                }
            }
        });
    }

    private boolean isStarting(final InstanceRecord instanceRecord) {
        lock.lock();
        try {
            return instanceRecord.state() == STARTING;
        } finally {
            lock.unlock();
        }
    }

    private void markRunning(
            final InstanceRecord instanceRecord,
            final InferenceServerProcess process
    ) {
        lock.lock();
        try {
            if (instanceRecord.process() == process && instanceRecord.state() == STARTING) {
                instanceRecord.markRunning();
                save();
                log.info(
                        "Instance {} is running at {}, {} s after it was started",
                        instanceRecord.id(),
                        snapshot(instanceRecord).address(),
                        Duration.between(instanceRecord.createdAt(), now()).toSeconds()
                );
            }
        } finally {
            lock.unlock();
        }
    }

    /** Stops the instance at once, whatever its state; stopping it again changes nothing. */
    public InstanceSnapshot stop(final ModelInstanceId instanceId) {
        lock.lock();
        try {
            final var instanceRecord = instanceRecord(instanceId);
            if (instanceRecord.state() == STOPPING) {
                return snapshot(instanceRecord);
            }
            instanceRecord.markStopping();
            final var stopping = snapshot(instanceRecord);
            final var process = instanceRecord.process();
            if (process != null && process.isAlive()) {
                log.info(
                        "Instance {} is stopping: its server, process {}, is asked to stop",
                        instanceId,
                        process.pid()
                );
                stopProcess(process);
            } else {
                instances.remove(instanceId);
                log.info("Instance {} is gone: it had no server running", instanceId);
            }
            save();
            return stopping;
        } finally {
            lock.unlock();
        }
    }

    /** Asks the process to stop. If the process hasn't stopped after the grace period, kills it. */
    private void stopProcess(final InferenceServerProcess process) {
        process.stop();
        Thread.ofVirtual().name("kill-" + process.pid()).start(() -> {
            try {
                Thread.sleep(properties.stopGrace());
            } catch (InterruptedException exception) {
                currentThread().interrupt();
                return;
            }
            if (process.isAlive()) {
                log.warn(
                        "Inference server process {} didn't stop within {}; killing it",
                        process.pid(),
                        properties.stopGrace()
                );
                process.kill();
            }
        });
    }

    public InstanceSnapshot instance(final ModelInstanceId instanceId) {
        lock.lock();
        try {
            return snapshot(instanceRecord(instanceId));
        } finally {
            lock.unlock();
        }
    }

    /** Every instance, oldest first, including those that failed and haven't been stopped yet. */
    public List<InstanceSnapshot> instances() {
        lock.lock();
        try {
            return instances.values().stream()
                    .map(this::snapshot)
                    .toList();
        } finally {
            lock.unlock();
        }
    }

    private InstanceRecord instanceRecord(final ModelInstanceId instanceId) {
        final var instanceRecord = instances.get(instanceId);
        if (instanceRecord == null) {
            throw new UnknownInstanceException(instanceId);
        }
        return instanceRecord;
    }

    /** Where an instance of the role listens: a main one on the worker's address, a helper on its link. */
    private IpAddress hostOf(final InstanceRole role) {
        return role == MAIN ? properties.host() : properties.link().address();
    }

    private InstanceSnapshot snapshot(final InstanceRecord instanceRecord) {
        return instanceRecord.snapshot(hostOf(instanceRecord.request().role()));
    }

    private void save() {
        store.save(instances.values().stream()
                .map(InstanceRecord::stored)
                .toList());
    }
}
