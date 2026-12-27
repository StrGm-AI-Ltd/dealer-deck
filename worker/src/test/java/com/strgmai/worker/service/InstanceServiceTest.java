package com.strgmai.worker.service;

import static com.strgmai.worker.WorkerFixtures.FIRST_HELPER_PORT;
import static com.strgmai.worker.WorkerFixtures.FIRST_MAIN_PORT;
import static com.strgmai.worker.WorkerFixtures.QWEN_35B;
import static com.strgmai.worker.WorkerFixtures.QWEN_8B;
import static com.strgmai.worker.WorkerFixtures.QWEN_8B_MAX_CONTEXT;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.api.model.InstanceState.FAILED;
import static com.strgmai.worker.api.model.InstanceState.RUNNING;
import static com.strgmai.worker.api.model.InstanceState.STARTING;
import static com.strgmai.worker.api.model.InstanceState.STOPPING;
import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.api.model.LinkState.UP;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.FakeModelFileStore;
import com.strgmai.worker.WorkerFixtures;
import com.strgmai.worker.api.model.InstanceRole;
import com.strgmai.worker.api.model.InstanceState;
import com.strgmai.worker.api.model.LinkState;
import com.strgmai.worker.config.WorkerProperties;
import com.strgmai.worker.config.WorkerProperties.PortRange;
import com.strgmai.worker.exception.InstanceConflictException;
import com.strgmai.worker.exception.InvalidInstanceStartException;
import com.strgmai.worker.exception.LinkDownException;
import com.strgmai.worker.exception.ModelFilesMissingException;
import com.strgmai.worker.exception.UnknownInstanceException;
import com.strgmai.worker.model.HelperRef;
import com.strgmai.worker.model.InstanceRequest;
import com.strgmai.worker.model.StoredInstance;
import com.strgmai.worker.model.ProcessExit;
import com.strgmai.worker.repository.JsonFileInstanceStore;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

/**
 * The instances' lives: started, ready, failed, stopped, and found again after the worker restarts. The inference
 * servers are fakes. The tests decide when each fake is ready and when it ends.
 */
@ExtendWith(OutputCaptureExtension.class)
@Tag("concurrency")
class InstanceServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final ModelInstanceId FIRST = instanceId(1);
    private static final ModelInstanceId SECOND = instanceId(2);
    private static final InstanceRequest SMALL_MODEL = new InstanceRequest(
            MAIN,
            QWEN_8B,
            32768,
            1.0,
            List.of()
    );
    private static final InstanceRequest SPLIT_MAIN = new InstanceRequest(
            MAIN,
            QWEN_35B,
            65536,
            0.55,
            List.of(new HelperRef(new InferenceServerAddress("10.0.0.2:50052"), 0.45))
    );
    private static final InstanceRequest HELPER = new InstanceRequest(
            InstanceRole.HELPER,
            QWEN_35B,
            null,
            0.45,
            List.of()
    );

    @TempDir
    private Path directory;

    private final FakeLauncher launcher = new FakeLauncher();
    private final FakeModelFileStore modelFileStore = new FakeModelFileStore();
    private final AtomicBoolean ready = new AtomicBoolean();
    private final ReadinessProbe readinessProbe = (role, host, port) -> ready.get();
    /** What the host's interfaces say of the link's address. */
    private final AtomicReference<LinkState> linkState = new AtomicReference<>(UP);
    private WorkerProperties properties;
    private InstanceService service;

    @BeforeEach
    void startTheWorker() {
        properties = WorkerFixtures.properties(directory);
        WorkerFixtures.modelFiles(directory).forEach(modelFileStore::put);
        service = restartedService();
    }

    private InstanceService restartedService() {
        return new InstanceService(
                properties,
                launcher,
                readinessProbe,
                new JsonFileInstanceStore(properties, JSON),
                new ModelFileService(properties, modelFileStore),
                linkAddress -> linkState.get()
        );
    }

    private static ModelInstanceId instanceId(final int number) {
        return new ModelInstanceId(
                UUID.fromString(
                        String.format(Locale.ROOT, "019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d%02d", number)
                )
        );
    }

    private void awaitState(final ModelInstanceId instanceId, final InstanceState state) {
        await()
                .atMost(WAIT)
                .untilAsserted(
                        () -> assertThat(service.instance(instanceId).state()).isEqualTo(state)
                );
    }

    private void awaitGone(final ModelInstanceId instanceId) {
        await()
                .atMost(WAIT)
                .untilAsserted(
                        () -> assertThatThrownBy(() -> service.instance(instanceId)).isInstanceOf(UnknownInstanceException.class)
                );
    }

    @Test
    void aStartedInstanceRunsOnceItsServerAnswersAndThenHasAnAddress() {
        final var started = service.start(FIRST, SMALL_MODEL);
        assertThat(started.created()).isTrue();
        assertThat(started.instance().state()).isEqualTo(STARTING);
        assertThat(started.instance().address()).isNull();
        assertThat(launcher.started)
                .containsExactly(new Launch(FIRST, SMALL_MODEL, FIRST_MAIN_PORT));

        ready.set(true);

        awaitState(FIRST, RUNNING);
        assertThat(service.instance(FIRST).address()).hasToString("192.0.2.11:" + FIRST_MAIN_PORT);
        assertThat(service.instances())
                .extracting(snapshot -> snapshot.id())
                .containsExactly(FIRST);
    }

    /** An operator follows an instance's life in the log: its start, its readiness, its stop and its end, by its id. */
    @Test
    void anInstancesLifeIsLoggedByItsId(final CapturedOutput output) {
        service.start(FIRST, SMALL_MODEL);
        ready.set(true);
        awaitState(FIRST, RUNNING);
        service.stop(FIRST);
        launcher.process(FIRST).end(0);
        awaitGone(FIRST);

        assertThat(output.getOut())
                .contains("Instance %s is starting: main of qwen3-8b, share 1.0, port %s"
                        .formatted(FIRST, FIRST_MAIN_PORT))
                .contains("Instance %s is running at 192.0.2.11:%s"
                        .formatted(FIRST, FIRST_MAIN_PORT))
                .contains("Instance " + FIRST + " is stopping")
                .contains("Instance " + FIRST + " is gone");
    }

    @Test
    void aHelperListensOnTheLinkFromTheHelpersPorts() {
        ready.set(true);
        service.start(FIRST, HELPER);

        awaitState(FIRST, RUNNING);
        assertThat(service.instance(FIRST).address()).hasToString("10.0.0.1:" + FIRST_HELPER_PORT);
    }

    @Test
    void startingAnInstanceAgainTheSameWayChangesNothingButAnotherWayConflicts() {
        service.start(FIRST, SPLIT_MAIN);

        final var again = service.start(FIRST, SPLIT_MAIN);
        assertThat(again.created()).isFalse();
        assertThat(again.instance().request()).isEqualTo(SPLIT_MAIN);
        assertThat(launcher.started).hasSize(1);
        assertThatThrownBy(
                () -> service.start(FIRST, new InstanceRequest(MAIN, QWEN_35B, 65536, 0.6, SPLIT_MAIN.helpers()))
        )
                .isInstanceOf(InstanceConflictException.class)
                .hasMessage("Instance " + FIRST + " was started differently");
    }

    @Test
    void aMainInstanceOfAModelTheWorkerIsntConfiguredForOrWithoutAContextIsRefused() {
        assertThatThrownBy(
                () -> service.start(FIRST, new InstanceRequest(MAIN, new WorkerModelName("qwen5"), 32768, 1.0, List.of()))
        )
                .isInstanceOfSatisfying(
                        InvalidInstanceStartException.class,
                        refusal -> assertThat(refusal.param()).isEqualTo("model")
                )
                .hasMessage("This worker isn't configured to run qwen5");
        assertThatThrownBy(
                () -> service.start(FIRST, new InstanceRequest(MAIN, QWEN_8B, null, 1.0, List.of()))
        )
                .isInstanceOfSatisfying(
                        InvalidInstanceStartException.class,
                        refusal -> assertThat(refusal.param()).isEqualTo("contextWindow")
                );
        assertThat(launcher.started).isEmpty();
    }

    /**
     * A main instance reads the model's file. If the model's second shard isn't on the disk, the instance is refused,
     * and the refusal names the shard.
     */
    @Test
    void aMainInstanceOfAModelWithAShardMissingIsRefused() {
        final var secondShard = directory.resolve("models/qwen4-35b-a3b-00002-of-00002.gguf");
        modelFileStore.lose(secondShard);

        final var request = new InstanceRequest(MAIN, QWEN_35B, 65536, 1.0, List.of());
        assertThatThrownBy(() -> service.start(FIRST, request))
                .isInstanceOf(ModelFilesMissingException.class)
                .hasMessage("Model qwen4-35b-a3b's file isn't on this worker: %s is missing"
                        .formatted(secondShard));
        assertThat(launcher.started).isEmpty();
    }

    /**
     * A repeat of a start whose answer was lost returns the running instance unchanged, even if its file has gone since
     * then. llama.cpp has the file open, and the refusal is only for a new instance.
     */
    @Test
    void aRepeatedStartReturnsTheRunningInstanceThoughItsFileHasGone() {
        final var request = new InstanceRequest(MAIN, QWEN_8B, 32768, 1.0, List.of());
        service.start(FIRST, request);
        modelFileStore.lose(directory.resolve("models/qwen3-8b.gguf"));

        final var repeated = service.start(FIRST, request);

        assertThat(repeated.created()).isFalse();
        assertThat(launcher.started).hasSize(1);
    }

    /** A helper gets its share of the model over the link, so it starts without any of the model's files. */
    @Test
    void aHelperStartsWithoutTheModelsFiles() {
        WorkerFixtures.modelFiles(directory).forEach(modelFileStore::lose);

        service.start(FIRST, HELPER);

        assertThat(launcher.started).hasSize(1);
    }

    /** D429: a part of a split reaches the others on the link, so a helper is refused while the link is down. */
    @Test
    void aHelperIsRefusedWhileTheLinkIsDown() {
        linkState.set(DOWN);

        assertThatThrownBy(() -> service.start(FIRST, HELPER))
                .isInstanceOf(LinkDownException.class)
                .hasMessage("This worker's link address 10.0.0.1 is on no interface that is up, "
                        + "so it takes no part in a split");
        assertThat(launcher.started).isEmpty();
    }

    /** D429: a split's main instance reaches its helpers on the link, so it's refused while the link is down too. */
    @Test
    void aSplitsMainInstanceIsRefusedWhileTheLinkIsDown() {
        linkState.set(DOWN);

        assertThatThrownBy(() -> service.start(FIRST, SPLIT_MAIN))
                .isInstanceOf(LinkDownException.class);
        assertThat(launcher.started).isEmpty();
    }

    /** D429: a one-board instance doesn't use the link, so it starts while the link is down. */
    @Test
    void aOneBoardInstanceStartsWhileTheLinkIsDown() {
        linkState.set(DOWN);

        service.start(FIRST, SMALL_MODEL);

        assertThat(launcher.started).hasSize(1);
    }

    /** A repeat of a helper's start returns the running helper unchanged, even if the link went down since then. */
    @Test
    void aRepeatedStartReturnsTheRunningHelperThoughTheLinkWentDown() {
        service.start(FIRST, HELPER);
        linkState.set(DOWN);

        final var repeated = service.start(FIRST, HELPER);

        assertThat(repeated.created()).isFalse();
        assertThat(launcher.started).hasSize(1);
    }

    /** D421: a helper is the same program whatever the model, so it starts for one the configuration doesn't name. */
    @Test
    void aHelperStartsForAModelTheWorkerIsntConfiguredToRun() {
        final var unconfiguredModelName = new WorkerModelName("qwen5");

        service.start(
                FIRST,
                new InstanceRequest(InstanceRole.HELPER, unconfiguredModelName, null, 0.45, List.of())
        );

        assertThat(launcher.started).hasSize(1);
        assertThat(service.instance(FIRST).request().model()).isEqualTo(unconfiguredModelName);
    }

    /**
     * llama.cpp's fit never shrinks a context that it's given, so more than the model's configured maximum is refused.
     */
    @Test
    void aMainInstanceMayHoldAtMostItsModelsMaximumContext() {
        final var tooMuch = QWEN_8B_MAX_CONTEXT + 1;
        assertThatThrownBy(
                () -> service.start(
                        FIRST,
                        new InstanceRequest(MAIN, QWEN_8B, tooMuch, 1.0, List.of())
                )
        )
                .isInstanceOfSatisfying(
                        InvalidInstanceStartException.class,
                        refusal -> assertThat(refusal.param()).isEqualTo("contextWindow")
                )
                .hasMessage("Model qwen3-8b takes at most 32768 tokens of context, not 32769");
        assertThat(launcher.started).isEmpty();

        service.start(
                FIRST,
                new InstanceRequest(MAIN, QWEN_8B, QWEN_8B_MAX_CONTEXT, 1.0, List.of())
        );

        assertThat(launcher.started).hasSize(1);
    }

    @Test
    void eachInstanceTakesTheLowestFreePortOfItsRoleAndAStoppedOneGivesItsBack() {
        service.start(FIRST, SMALL_MODEL);
        service.start(SECOND, SPLIT_MAIN);
        service.start(instanceId(3), HELPER);
        assertThat(launcher.started)
                .extracting(Launch::port)
                .containsExactly(FIRST_MAIN_PORT, FIRST_MAIN_PORT + 1, FIRST_HELPER_PORT);

        service.stop(FIRST);
        launcher.process(FIRST).end(0);
        awaitGone(FIRST);
        service.start(instanceId(4), SMALL_MODEL);

        assertThat(launcher.started.getLast().port()).isEqualTo(FIRST_MAIN_PORT);
    }

    @Test
    void whenEveryPortIsTakenAStartFails() {
        properties = WorkerFixtures.properties(
                directory,
                new PortRange(FIRST_MAIN_PORT, FIRST_MAIN_PORT),
                List.of(directory.resolve("used")),
                null
        );
        service = restartedService();
        service.start(FIRST, SMALL_MODEL);

        assertThatThrownBy(() -> service.start(SECOND, SMALL_MODEL))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("in use");
    }

    @Test
    void aServerThatEndsByItselfLeavesAFailedInstanceWithItsExitCode() {
        service.start(FIRST, SMALL_MODEL);

        launcher.process(FIRST).end(137);

        awaitState(FIRST, FAILED);
        assertThat(service.instance(FIRST).failure())
                .isEqualTo("The inference server stopped with exit code 137");
        assertThat(service.instance(FIRST).address()).isNull();
    }

    @Test
    void aServerThatCantBeStartedLeavesAFailedInstance() {
        launcher.failNextStart = true;

        final var started = service.start(FIRST, SMALL_MODEL);

        assertThat(started.created()).isTrue();
        assertThat(started.instance().state()).isEqualTo(FAILED);
        assertThat(started.instance().failure())
                .isEqualTo("The inference server couldn't be started: no such file");
    }

    @Test
    void aStoppedInstanceIsStoppingUntilItsServerEndsThenGone() {
        ready.set(true);
        service.start(FIRST, SMALL_MODEL);
        awaitState(FIRST, RUNNING);

        assertThat(service.stop(FIRST).state()).isEqualTo(STOPPING);
        assertThat(launcher.process(FIRST).stopRequested).isTrue();
        assertThat(service.stop(FIRST).state()).isEqualTo(STOPPING);
        assertThat(service.instance(FIRST).address()).isNull();

        launcher.process(FIRST).end(0);

        awaitGone(FIRST);
        assertThatThrownBy(() -> service.stop(FIRST)).isInstanceOf(UnknownInstanceException.class);
    }

    @Test
    void aServerThatIgnoresTheStopIsKilledAfterTheGracePeriod() {
        service.start(FIRST, SMALL_MODEL);
        launcher.process(FIRST).ignoresStop = true;

        service.stop(FIRST);

        await().atMost(WAIT).until(() -> launcher.process(FIRST).killed);
        awaitGone(FIRST);
    }

    @Test
    void stoppingAFailedInstanceRemovesItAtOnce() {
        service.start(FIRST, SMALL_MODEL);
        launcher.process(FIRST).end(1);
        awaitState(FIRST, FAILED);

        assertThat(service.stop(FIRST).state()).isEqualTo(STOPPING);
        assertThatThrownBy(() -> service.instance(FIRST))
                .isInstanceOf(UnknownInstanceException.class);
    }

    /** What the worker lists after it restarts: its instances whose servers still run, and why the others failed. */
    @Test
    void afterARestartTheWorkerFindsTheServersThatStillRunAndFailsTheOthers() {
        ready.set(true);
        service.start(FIRST, SMALL_MODEL);
        service.start(SECOND, HELPER);
        awaitState(FIRST, RUNNING);
        awaitState(SECOND, RUNNING);
        launcher.process(SECOND).alive = false;

        service = restartedService();

        assertThat(service.instance(FIRST).state()).isEqualTo(RUNNING);
        assertThat(service.instance(FIRST).address()).hasToString("192.0.2.11:" + FIRST_MAIN_PORT);
        assertThat(service.instance(SECOND).state()).isEqualTo(FAILED);
        assertThat(service.instance(SECOND).failure())
                .isEqualTo("The inference server stopped while the worker wasn't running");
        launcher.process(FIRST).end(9);
        awaitState(FIRST, FAILED);
    }

    @Test
    void afterARestartAStartingInstanceIsAskedAgainAndAStoppingOneIsStoppedAgain() {
        service.start(FIRST, SMALL_MODEL);
        service.start(SECOND, SPLIT_MAIN);
        service.stop(SECOND);
        launcher.process(SECOND).stopRequested = false;

        service = restartedService();

        assertThat(service.instance(FIRST).state()).isEqualTo(STARTING);
        assertThat(launcher.process(SECOND).stopRequested).isTrue();
        ready.set(true);
        awaitState(FIRST, RUNNING);
        launcher.process(SECOND).end(0);
        awaitGone(SECOND);
    }

    @Test
    void afterARestartAStoppingInstanceWhoseServerEndedMeanwhileIsGoneAndAFailedOneStaysFailed() {
        service.start(FIRST, SMALL_MODEL);
        launcher.process(FIRST).ignoresStop = true;
        service.stop(FIRST);
        launcher.process(FIRST).alive = false;
        launcher.failNextStart = true;
        service.start(SECOND, SMALL_MODEL);

        service = restartedService();

        assertThatThrownBy(() -> service.instance(FIRST))
                .isInstanceOf(UnknownInstanceException.class);
        assertThat(service.instance(SECOND).state()).isEqualTo(FAILED);
        assertThat(service.instance(SECOND).failure())
                .startsWith("The inference server couldn't be started");
    }

    /**
     * #198's review: a failed instance forgets its server's process id. So, after a restart, a process that took the id
     * meanwhile is never mistaken for the server. That other process isn't stopped with the instance either.
     */
    @Test
    void afterARestartAFailedInstancesOldProcessIdIsNeverTakenForItsServer() {
        service.start(FIRST, SMALL_MODEL);
        final var ended = launcher.process(FIRST);
        ended.end(137);
        awaitState(FIRST, FAILED);
        final var unrelated = launcher.anotherProcessWithTheId(ended.pid());

        service = restartedService();
        service.stop(FIRST);

        assertThat(launcher.foundPids).doesNotContain(ended.pid());
        assertThat(unrelated.stopRequested).isFalse();
        assertThatThrownBy(() -> service.instance(FIRST))
                .isInstanceOf(UnknownInstanceException.class);
    }

    /**
     * #198's review: a server that has already ended when it's watched still fails its instance. It never leaves the
     * instance starting.
     */
    @Test
    void aServerThatEndsAtOnceFailsItsInstance() {
        launcher.endsAtOnce = true;

        service.start(FIRST, SMALL_MODEL);

        awaitState(FIRST, FAILED);
        assertThat(service.instance(FIRST).failure())
                .isEqualTo("The inference server stopped with exit code 1");
    }

    @Test
    void anEndThatComesAfterTheInstanceWasReplacedChangesNothing() {
        service.start(FIRST, SMALL_MODEL);
        final var firstProcess = launcher.process(FIRST);
        service.stop(FIRST);
        firstProcess.end(0);
        awaitGone(FIRST);
        service.start(FIRST, SMALL_MODEL);

        firstProcess.end(1);

        assertThat(service.instance(FIRST).state()).isEqualTo(STARTING);
    }

    private record Launch(ModelInstanceId instanceId, InstanceRequest request, int port) {}

    /** Starts fake servers, and finds those still alive by their id and start time, as the real launcher does. */
    private static final class FakeLauncher implements InferenceServerLauncher {
        final List<Launch> started = new CopyOnWriteArrayList<>();
        final Map<Long, FakeProcess> processes = new ConcurrentHashMap<>();
        final Map<ModelInstanceId, FakeProcess> latestByInstance = new ConcurrentHashMap<>();
        final Map<Long, Launch> launchesByPid = new ConcurrentHashMap<>();
        final List<Long> foundPids = new CopyOnWriteArrayList<>();
        private final AtomicLong nextPid = new AtomicLong(1000);
        volatile boolean failNextStart;
        volatile boolean endsAtOnce;

        @Override
        public InferenceServerProcess start(
                final ModelInstanceId instanceId,
                final InstanceRequest request,
                final int port
        ) throws IOException {
            if (failNextStart) {
                failNextStart = false;
                throw new IOException("no such file");
            }
            final var launch = new Launch(instanceId, request, port);
            started.add(launch);
            final var process = new FakeProcess(nextPid.getAndIncrement());
            processes.put(process.pid(), process);
            launchesByPid.put(process.pid(), launch);
            latestByInstance.put(instanceId, process);
            if (endsAtOnce) {
                process.end(1);
            }
            return process;
        }

        /** As the real launcher: only a live process that runs the role's server on the port. */
        @Override
        public Optional<InferenceServerProcess> find(
                final long pid,
                final InstanceRole role,
                final int port
        ) {
            foundPids.add(pid);
            final var launch = launchesByPid.get(pid);
            return Optional.ofNullable(processes.get(pid))
                    .filter(process -> process.alive && launch != null && launch.request().role() == role && launch.port() == port)
                    .map(InferenceServerProcess.class::cast);
        }

        /** A process that has taken {@code pid} but is unrelated to any instance, as after a reboot. */
        FakeProcess anotherProcessWithTheId(final long pid) {
            final var unrelated = new FakeProcess(pid);
            processes.put(pid, unrelated);
            launchesByPid.remove(pid);
            return unrelated;
        }

        FakeProcess process(final ModelInstanceId instanceId) {
            return requireNonNull(latestByInstance.get(instanceId), "a started instance's process");
        }
    }

    /**
     * A server that ends when the test says so. It also ends when it's asked to stop, unless it ignores the request.
     */
    private static final class FakeProcess implements InferenceServerProcess {
        private final long pid;
        private final CompletableFuture<ProcessExit> exit = new CompletableFuture<>();
        volatile boolean alive = true;
        volatile boolean stopRequested;
        volatile boolean ignoresStop;
        volatile boolean killed;

        FakeProcess(final long pid) {
            this.pid = pid;
        }

        void end(final int exitCode) {
            alive = false;
            exit.complete(new ProcessExit(exitCode));
        }

        @Override
        public long pid() {
            return pid;
        }

        @Override
        public boolean isAlive() {
            return alive;
        }

        @Override
        public void stop() {
            stopRequested = true;
        }

        @Override
        public void kill() {
            killed = true;
            end(137);
        }

        @Override
        public CompletableFuture<ProcessExit> onExit() {
            return exit;
        }
    }
}
