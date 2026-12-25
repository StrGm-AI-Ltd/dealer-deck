package com.strgmai.deck.local.service;

import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.api.model.InstanceState.FAILED;
import static com.strgmai.worker.api.model.InstanceState.RUNNING;
import static com.strgmai.worker.api.model.InstanceState.STARTING;
import static com.strgmai.worker.api.model.InstanceState.STOPPING;
import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.api.model.LinkState.UP;
import static com.strgmai.worker.api.model.ModelFileState.MISSING;
import static com.strgmai.worker.api.model.ModelFileState.PRESENT;
import static java.lang.Math.max;
import static java.lang.Thread.currentThread;
import static java.util.Optional.empty;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.Objects.requireNonNull;
import static java.util.function.Function.identity;
import static java.util.stream.Collectors.toMap;

import com.strgmai.deck.local.model.InferenceServer;
import com.strgmai.deck.local.model.InferenceServerStartRequest;
import com.strgmai.deck.local.exception.InferenceServerStartRefusedException;
import com.strgmai.deck.local.exception.LinkDownException;
import com.strgmai.deck.local.exception.ModelFilesMissingException;
import com.strgmai.deck.local.exception.WorkerKeyRefusedException;
import com.strgmai.deck.local.exception.WorkerUnavailableException;
import com.strgmai.deck.local.exception.WorkerUnreachableException;
import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.deck.local.model.WorkerReading;
import com.strgmai.deck.model.Engine;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.ConfigurationRevision;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.IpAddress;
import com.strgmai.types.MemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceRole;
import com.strgmai.worker.api.model.InstanceState;
import com.strgmai.worker.api.model.LinkState;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.Nullable;

/**
 * Workers' programs, simulated: an inference server a test starts loads after {@link #pollsToLoad} questions about it,
 * then runs at a port of its own; a stopped one is stopping for {@link #pollsToStop} more questions, as a real worker's
 * is until its memory is free, then it's gone. A test can make a worker unreachable, its starts fail,
 * or the next load fail.
 */
final class FakeWorkerPrograms implements WorkerPrograms {
    static final Instant CREATED_AT = Instant.parse("2026-12-12T12:00:00Z");
    private static final int FIRST_PORT = 20000;
    /** Where a board's main instances answer: its address on the LAN. */
    private static final IpAddress LAN_ADDRESS = new IpAddress("192.0.2.11");
    /** Where a board's helpers listen: its address on the link between the boards, apart from the LAN. */
    private static final IpAddress LINK_ADDRESS = new IpAddress("10.0.0.1");
    /** The most a held status reply waits for the test, so a test that forgets to release it fails rather than hangs. */
    private static final Duration STATUS_HOLD_LIMIT = Duration.ofSeconds(10);
    /** The client's failure behind a simulated one. */
    private static final Exception SIMULATED_FAULT = new IllegalStateException("simulated");
    /** What a worker reports free unless a test says otherwise: more than any board has, so the plan decides. */
    private static final FreeMemoryBytes PLENTY_OF_MEMORY = new FreeMemoryBytes(1L << 40);

    /** A simulated inference server: its start request, its state, and how many questions it has had while loading. */
    private static final class FakeServer {
        private final ModelInstanceId instanceId;
        private final InferenceServerStartRequest startRequest;
        private final InferenceServerAddress address;
        private InstanceState state = STARTING;
        private @Nullable String failure;
        private int polls;
        /** It reports itself running with no address, outside worker.yaml. */
        private boolean reportsNoAddress;
        /** How many more questions it's stopping for before it's gone; negative while it isn't being stopped. */
        private int questionsUntilGone = -1;

        private FakeServer(
                final ModelInstanceId instanceId,
                final InferenceServerStartRequest startRequest,
                final InferenceServerAddress address
        ) {
            this.instanceId = instanceId;
            this.startRequest = startRequest;
            this.address = address;
        }

        private InferenceServer report() {
            return new InferenceServer(
                    instanceId,
                    startRequest.role(),
                    startRequest.model(),
                    startRequest.share(),
                    state,
                    state == RUNNING && !reportsNoAddress ? address : null,
                    failure,
                    CREATED_AT
            );
        }
    }

    private final Map<WorkerId, Map<ModelInstanceId, FakeServer>> serversByWorker = new ConcurrentHashMap<>();
    private final Set<WorkerId> unreachable = ConcurrentHashMap.newKeySet();
    private final Set<WorkerId> refusingStarts = ConcurrentHashMap.newKeySet();
    /** The workers that refuse every HELPER start, as for helper arguments their engine doesn't take. */
    private final Set<WorkerId> refusingHelperStarts = ConcurrentHashMap.newKeySet();
    /** The workers whose disks lack the files of every model, which report them missing and refuse every main start. */
    private final Set<WorkerId> missingModelFiles = ConcurrentHashMap.newKeySet();
    /** The models in every worker's configuration, by the names the tests' profiles give them (D403). */
    private final Set<WorkerModelName> configuredModels = ConcurrentHashMap.newKeySet();
    /** The workers whose programs report running no engine, as one from before engines were reported does (D421). */
    private final Set<WorkerId> reportingNoEngines = ConcurrentHashMap.newKeySet();
    /** The workers whose list of models can't be read. */
    private final Set<WorkerId> withoutModelsList = ConcurrentHashMap.newKeySet();
    /** The workers whose disks lost every model's files after the report DECK reads, which they still give. */
    private final Set<WorkerId> missingModelFilesSinceTheReport = ConcurrentHashMap.newKeySet();
    private final Set<WorkerId> failingNextLoad = ConcurrentHashMap.newKeySet();
    private final Set<WorkerId> unreachableAtNextStart = ConcurrentHashMap.newKeySet();
    private final Set<WorkerId> refusingKeyAtStarts = ConcurrentHashMap.newKeySet();
    private final List<ModelInstanceId> refusedStartInstanceIds = new CopyOnWriteArrayList<>();
    private final Map<WorkerId, ConfigurationRevision> configurationRevisions =
            new ConcurrentHashMap<>();
    /** Each worker's link state as its readings report it (D429); up for a worker that isn't in it. */
    private final Map<WorkerId, LinkState> linkStates = new ConcurrentHashMap<>();
    /** The workers whose link went down just after the reading DECK has, which still says it's up. */
    private final Set<WorkerId> linkDownSinceTheReading = ConcurrentHashMap.newKeySet();
    private final Map<WorkerId, FreeMemoryBytes> reportedFreeMemory = new ConcurrentHashMap<>();
    private final Map<WorkerId, SimulatedMemory> simulatedMemory = new ConcurrentHashMap<>();
    private final Set<WorkerId> withoutStatus = ConcurrentHashMap.newKeySet();
    private final Map<WorkerId, AtomicInteger> statusReadsLeft = new ConcurrentHashMap<>();
    private final Map<WorkerId, AtomicInteger> statusReadsBeforeBreaking = new ConcurrentHashMap<>();
    /** Open unless a test holds the workers' status replies back. */
    private volatile CountDownLatch statusHold = new CountDownLatch(0);
    /** The status reads waiting, while a test holds the replies back, for it to release them. */
    private final AtomicInteger heldStatusReads = new AtomicInteger();

    /** A worker's memory, simulated: every server takes {@code perServer} once running or stopping, half while starting. */
    private record SimulatedMemory(long totalBytes, long perServerBytes) {
        long takenBy(final FakeServer server) {
            return server.state == STARTING ? perServerBytes / 2 : perServerBytes;
        }
    }
    private final Set<WorkerId> losingNextStartAnswer = ConcurrentHashMap.newKeySet();
    private final Set<WorkerId> ignoringStops = ConcurrentHashMap.newKeySet();
    private final Set<ModelInstanceId> ignoredStops = ConcurrentHashMap.newKeySet();
    private final Set<WorkerId> refusingStops = ConcurrentHashMap.newKeySet();
    /** The workers whose stops fail in a way the worker client doesn't turn into an unavailable worker. */
    private final Set<WorkerId> failingStopsUnexpectedly = ConcurrentHashMap.newKeySet();
    private final Map<WorkerId, Runnable> beforeNextList = new ConcurrentHashMap<>();
    private final Map<WorkerId, Runnable> beforeNextStop = new ConcurrentHashMap<>();
    private final Map<WorkerId, AtomicInteger> silentCalls = new ConcurrentHashMap<>();
    private final List<InferenceServerStartRequest> startRequests = new CopyOnWriteArrayList<>();
    private final List<ModelInstanceId> stopped = new CopyOnWriteArrayList<>();
    private final List<WorkerId> stopRequestWorkers = new CopyOnWriteArrayList<>();
    private final AtomicInteger nextPort = new AtomicInteger(FIRST_PORT);
    volatile int pollsToLoad = 1;
    volatile int pollsToStop = 1;

    private Map<ModelInstanceId, FakeServer> serversOn(final WorkerId workerId) {
        return serversByWorker.computeIfAbsent(workerId, id -> new LinkedHashMap<>());
    }

    private void answerOrThrow(final Worker worker) {
        if (unreachable.contains(worker.id())) {
            throw new WorkerUnreachableException(worker.name(), "unreachable (simulated)", SIMULATED_FAULT);
        }
        // each question is a moment later: a stopping server's memory frees up
        final var servers = serversOn(worker.id());
        servers.values().removeIf(server -> server.questionsUntilGone == 0);
        servers.values().stream()
                .filter(server -> server.questionsUntilGone > 0)
                .forEach(server -> server.questionsUntilGone--);
    }

    @Override
    public synchronized List<InferenceServer> inferenceServerInstances(final Worker worker) {
        final var action = beforeNextList.remove(worker.id());
        if (action != null) {
            action.run();
        }
        answerOrThrow(worker);
        return serversOn(worker.id()).values().stream()
                .map(FakeServer::report)
                .toList();
    }

    @Override
    public synchronized Optional<InferenceServer> inferenceServerInstance(
            final Worker worker,
            final ModelInstanceId instanceId
    ) {
        answerOrThrow(worker);
        final var silent = silentCalls.get(worker.id());
        if (silent != null && silent.getAndDecrement() > 0) {
            throw new WorkerUnreachableException(worker.name(), "no answer (simulated)", SIMULATED_FAULT);
        }
        final var server = serversOn(worker.id()).get(instanceId);
        if (server == null) {
            return empty();
        }
        if (server.state == STARTING && ++server.polls >= pollsToLoad) {
            if (failingNextLoad.remove(worker.id())) {
                server.state = FAILED;
                server.failure = "The inference server stopped with exit code 137";
            } else {
                server.state = RUNNING;
            }
        }
        return Optional.of(server.report());
    }

    @Override
    public synchronized InferenceServer startInferenceServerInstance(
            final Worker worker,
            final ModelInstanceId instanceId,
            final InferenceServerStartRequest startRequest
    ) {
        answerOrThrow(worker);
        if (unreachableAtNextStart.remove(worker.id())) {
            throw new WorkerUnreachableException(worker.name(), "unreachable (simulated)", SIMULATED_FAULT);
        }
        if (refusingKeyAtStarts.contains(worker.id())) {
            refusedStartInstanceIds.add(instanceId);
            throw new WorkerKeyRefusedException(worker.name(), SIMULATED_FAULT);
        }
        if (startRequest.role() == MAIN
                && (missingModelFiles.contains(worker.id())
                        || missingModelFilesSinceTheReport.contains(worker.id()))) {
            throw new ModelFilesMissingException(
                    worker.name(),
                    "the files of " + startRequest.model() + " aren't on it (simulated)",
                    SIMULATED_FAULT
            );
        }
        final var partOfASplit = startRequest.role() == HELPER || !startRequest.helpers().isEmpty();
        if (partOfASplit
                && (linkStates.getOrDefault(worker.id(), UP) == DOWN
                        || linkDownSinceTheReading.contains(worker.id()))) {
            throw new LinkDownException(
                    worker.name(),
                    "its link address is on no interface that is up (simulated)",
                    Instant.now(),
                    SIMULATED_FAULT
            );
        }
        if (startRequest.role() == HELPER && refusingHelperStarts.contains(worker.id())) {
            refusedStartInstanceIds.add(instanceId);
            throw new InferenceServerStartRefusedException(
                    worker.name(),
                    "the worker's engine refused the helper's arguments (simulated)",
                    SIMULATED_FAULT
            );
        }
        if (startRequest.role() == MAIN && refusingStarts.contains(worker.id())) {
            refusedStartInstanceIds.add(instanceId);
            throw new InferenceServerStartRefusedException(
                    worker.name(),
                    "the worker has no model " + startRequest.model() + " (simulated)",
                    SIMULATED_FAULT
            );
        }
        startRequests.add(startRequest);
        final var server = serversOn(worker.id())
                .computeIfAbsent(
                        instanceId,
                        id -> new FakeServer(
                                id,
                                startRequest,
                                InferenceServerAddress.of(
                                        addressOf(startRequest.role()),
                                        nextPort.getAndIncrement()
                                )
                        )
                );
        if (losingNextStartAnswer.remove(worker.id())) {
            throw new WorkerUnreachableException(worker.name(), "answer lost (simulated)", SIMULATED_FAULT);
        }
        return server.report();
    }

    @Override
    public synchronized void stopInferenceServerInstance(
            final Worker worker,
            final ModelInstanceId instanceId
    ) {
        final var action = beforeNextStop.remove(worker.id());
        if (action != null) {
            action.run();
        }
        answerOrThrow(worker);
        // a worker that refuses the stop, or fails it, was still asked
        stopRequestWorkers.add(worker.id());
        if (refusingStops.contains(worker.id())) {
            throw new WorkerUnavailableException(worker.name(), "stop refused (simulated)");
        }
        if (failingStopsUnexpectedly.contains(worker.id())) {
            throw new IllegalStateException("stop failed unexpectedly (simulated)");
        }
        if (ignoringStops.contains(worker.id()) || ignoredStops.contains(instanceId)) {
            return;
        }
        final var server = serversOn(worker.id()).get(instanceId);
        // stopping a stopping server again changes nothing, as worker.yaml says
        if (server != null && server.questionsUntilGone < 0) {
            server.state = STOPPING;
            server.failure = null;
            server.questionsUntilGone = pollsToStop;
            stopped.add(instanceId);
        }
    }

    /**
     * What {@code worker} reports. Its free memory is what its simulated memory has left, or what the test set, or
     * plenty. Its engine is llama.cpp, unless the test said it reports none. Its configuration revision is the one the
     * test set, or none, as a worker before 0.5.0 reports. Reading it isn't a question about a server, so it doesn't
     * move a stopping server along.
     */
    @Override
    public WorkerReading reading(final Worker worker) {
        awaitStatusRelease();
        final var engines = reportingNoEngines.contains(worker.id())
                ? Set.<Engine>of()
                : Set.of(LLAMA_CPP);
        return new WorkerReading(
                currentFreeMemory(worker),
                engines,
                configurationRevisions.get(worker.id()),
                linkStates.getOrDefault(worker.id(), UP)
        );
    }

    /** Every configured model, with its files present unless the test took them from {@code worker}'s disk. */
    @Override
    public WorkerModelFiles modelFiles(final Worker worker) {
        if (withoutModelsList.contains(worker.id())) {
            throw new WorkerUnavailableException(worker.name(), "no list of models (simulated)");
        }
        final var fileState = missingModelFiles.contains(worker.id()) ? MISSING : PRESENT;
        return new WorkerModelFiles(configuredModels.stream()
                .collect(toMap(identity(), modelName -> fileState)));
    }

    /** Waits, outside the fake's lock, until a test that held the workers' status replies releases them. */
    private void awaitStatusRelease() {
        final var currentHold = statusHold;
        if (currentHold.getCount() == 0) {
            return;
        }
        heldStatusReads.incrementAndGet();
        try {
            if (!currentHold.await(STATUS_HOLD_LIMIT.toMillis(), MILLISECONDS)) {
                throw new IllegalStateException("The test never released the workers' status replies");
            }
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            throw new IllegalStateException("Interrupted while the workers' status replies were held", exception);
        } finally {
            heldStatusReads.decrementAndGet();
        }
    }

    private synchronized FreeMemoryBytes currentFreeMemory(final Worker worker) {
        if (unreachable.contains(worker.id())) {
            throw new WorkerUnreachableException(
                    worker.name(),
                    "unreachable (simulated)",
                    SIMULATED_FAULT
            );
        }
        final var readsBeforeBreaking = statusReadsBeforeBreaking.get(worker.id());
        if (readsBeforeBreaking != null && readsBeforeBreaking.getAndDecrement() <= 0) {
            throw new IllegalStateException("a bug in reading the status (simulated)");
        }
        if (givesNoStatus(worker.id())) {
            throw new WorkerUnavailableException(
                    worker.name(),
                    "no status (simulated)",
                    SIMULATED_FAULT
            );
        }
        final var memory = simulatedMemory.get(worker.id());
        if (memory == null) {
            return reportedFreeMemory.getOrDefault(worker.id(), PLENTY_OF_MEMORY);
        }
        final long usedBytes = serversOn(worker.id()).values().stream()
                .mapToLong(memory::takenBy)
                .sum();
        return new FreeMemoryBytes(max(0, memory.totalBytes() - usedBytes));
    }

    /** Whether {@code worker}'s status fails now: always, or once its reads left are used up. */
    private boolean givesNoStatus(final WorkerId workerId) {
        final var readsLeft = statusReadsLeft.get(workerId);
        final var readsUsedUp = readsLeft != null && readsLeft.getAndDecrement() <= 0;
        return withoutStatus.contains(workerId) || readsUsedUp;
    }

    /** {@code worker} reports {@code freeMemory} free from now on. */
    void reportFreeMemory(final WorkerId workerId, final FreeMemoryBytes freeMemory) {
        reportedFreeMemory.put(workerId, freeMemory);
    }

    /** {@code worker} has {@code total} memory, and each server it runs takes {@code perServer}, half of it while starting. */
    void simulateMemory(
            final WorkerId workerId,
            final MemoryBytes total,
            final MemoryBytes perServer
    ) {
        simulatedMemory.put(workerId, new SimulatedMemory(total.value(), perServer.value()));
    }

    /** {@code worker} answers everything but its status, which fails. */
    void failStatus(final WorkerId workerId) {
        withoutStatus.add(workerId);
    }

    void restoreStatus(final WorkerId workerId) {
        withoutStatus.remove(workerId);
    }

    /** Every worker holds back its status replies until {@link #releaseStatusReplies()}: the readings stay as they were. */
    void holdStatusReplies() {
        statusHold = new CountDownLatch(1);
    }

    void releaseStatusReplies() {
        statusHold.countDown();
    }

    /** How many status reads wait for {@link #releaseStatusReplies()}. */
    int heldStatusReads() {
        return heldStatusReads.get();
    }

    /** {@code worker} gives its status {@code reads} more times, then reading it throws as a bug would, unexpectedly. */
    void breakStatusAfter(final WorkerId workerId, final int reads) {
        statusReadsBeforeBreaking.put(workerId, new AtomicInteger(reads));
    }

    /** {@code worker} gives its status {@code reads} more times, then its status fails. */
    void failStatusAfter(final WorkerId workerId, final int reads) {
        statusReadsLeft.put(workerId, new AtomicInteger(reads));
    }

    /** An inference server already on {@code worker}, as if started before: running, or in {@code state}. */
    synchronized void runs(
            final WorkerId workerId,
            final ModelInstanceId instanceId,
            final InstanceState state
    ) {
        runs(workerId, instanceId, state, MAIN);
    }

    /** {@code workerId} runs a part of {@code instanceId} in {@code role}, in {@code state}. */
    synchronized void runs(
            final WorkerId workerId,
            final ModelInstanceId instanceId,
            final InstanceState state,
            final InstanceRole role
    ) {
        final var server = new FakeServer(
                instanceId,
                new InferenceServerStartRequest(
                        role,
                        new WorkerModelName("qwen3-8b"),
                        role == MAIN ? 32768 : null,
                        Share.WHOLE,
                        List.of()
                ),
                InferenceServerAddress.of(addressOf(role), nextPort.getAndIncrement())
        );
        server.state = state;
        if (state == FAILED) {
            server.failure = "The inference server stopped with exit code 137";
        }
        serversOn(workerId).put(instanceId, server);
    }

    /** An inference server already on {@code worker} that reports itself running with no address, outside worker.yaml. */
    synchronized void runsWithoutAddress(final WorkerId workerId, final ModelInstanceId instanceId) {
        runs(workerId, instanceId, RUNNING);
        requireNonNull(serversOn(workerId).get(instanceId), "just added").reportsNoAddress = true;
    }

    /** The inference servers {@code worker} runs that aren't being stopped. */
    synchronized Set<ModelInstanceId> runningOn(final WorkerId workerId) {
        final Set<ModelInstanceId> running = new HashSet<>();
        serversOn(workerId).forEach((instanceId, server) -> {
            if (server.state != STOPPING) {
                running.add(instanceId);
            }
        });
        return running;
    }

    /** {@code worker}'s inference server for {@code instanceId} is gone at once, with no stop: it crashed. */
    synchronized void crashes(final WorkerId workerId, final ModelInstanceId instanceId) {
        serversOn(workerId).remove(instanceId);
    }

    /** {@code worker}'s own decision: its inference server for {@code instanceId} is stopping. */
    synchronized void stopsByItself(final WorkerId workerId, final ModelInstanceId instanceId) {
        final var server = serversOn(workerId).get(instanceId);
        if (server != null) {
            server.state = STOPPING;
        }
    }

    /** {@code worker} can't be reached for the next start: it never gets it. */
    void beUnreachableAtNextStart(final WorkerId workerId) {
        unreachableAtNextStart.add(workerId);
    }

    /** {@code worker} refuses DECK's key on every start. */
    void refuseKeyAtStarts(final WorkerId workerId) {
        refusingKeyAtStarts.add(workerId);
    }

    /** {@code worker} starts the next inference server it's asked for, but its answer is lost on the way. */
    void loseNextStartAnswer(final WorkerId workerId) {
        losingNextStartAnswer.add(workerId);
    }

    void ignoreStops(final WorkerId workerId) {
        ignoringStops.add(workerId);
    }

    void obeyStops(final WorkerId workerId) {
        ignoringStops.remove(workerId);
    }

    /** Stops of {@code instanceId}'s inference server are answered, but nothing stops. */
    void ignoreStopsOf(final ModelInstanceId instanceId) {
        ignoredStops.add(instanceId);
    }

    /** {@code worker} answers every question but a stop, which fails as if the worker had gone. */
    void refuseStops(final WorkerId workerId) {
        refusingStops.add(workerId);
    }

    void allowStops(final WorkerId workerId) {
        refusingStops.remove(workerId);
    }

    /** {@code worker}'s stops fail with an exception DECK doesn't expect from a worker, as a bug's would. */
    void failStopsUnexpectedly(final WorkerId workerId) {
        failingStopsUnexpectedly.add(workerId);
    }

    /** Runs {@code action} when {@code worker} is next asked to stop an inference server, before it stops it. */
    void onNextStop(final WorkerId workerId, final Runnable action) {
        beforeNextStop.put(workerId, action);
    }

    /** Runs {@code action} when {@code worker} is next asked for its inference servers, before it answers. */
    void onNextList(final WorkerId workerId, final Runnable action) {
        beforeNextList.put(workerId, action);
    }

    /** The next {@code calls} questions to {@code worker} about one of its inference servers get no answer. */
    void silenceFor(final WorkerId workerId, final int calls) {
        silentCalls.put(workerId, new AtomicInteger(calls));
    }

    void makeUnreachable(final WorkerId workerId) {
        unreachable.add(workerId);
    }

    void makeReachable(final WorkerId workerId) {
        unreachable.remove(workerId);
    }

    /**
     * {@code worker} refuses every MAIN start as invalid, as one whose configuration has no such model does; a helper
     * needs no entry there, so it still starts (D421).
     */
    void refuseStarts(final WorkerId workerId) {
        refusingStarts.add(workerId);
    }

    /** {@code worker} refuses every HELPER start, and still takes MAIN starts. */
    void refuseHelperStarts(final WorkerId workerId) {
        refusingHelperStarts.add(workerId);
    }

    void allowStarts(final WorkerId workerId) {
        refusingStarts.remove(workerId);
    }

    /**
     * {@code worker}'s disk lacks the files of every model: its report says so from DECK's next reading, and it refuses
     * each main start; a helper needs none (D421).
     */
    void loseModelFiles(final WorkerId workerId) {
        missingModelFiles.add(workerId);
    }

    /**
     * {@code worker}'s disk loses every model's files just after the report DECK reads, which still says they're there:
     * it refuses each main start for want of them (D422).
     */
    void loseModelFilesSinceTheReport(final WorkerId workerId) {
        missingModelFilesSinceTheReport.add(workerId);
    }

    /** Where a part in {@code role} listens: a helper on the link, a main instance on the LAN. */
    private static IpAddress addressOf(final InstanceRole role) {
        return role == HELPER ? LINK_ADDRESS : LAN_ADDRESS;
    }

    /** {@code workerId}'s link is down: its readings say so, and it refuses each part of a split (D429). */
    void takeLinkDown(final WorkerId workerId) {
        linkStates.put(workerId, DOWN);
    }

    /**
     * {@code workerId}'s link goes down just after the reading DECK has, which still says it's up. The worker refuses
     * each part of a split (D429).
     */
    void takeLinkDownSinceTheReading(final WorkerId workerId) {
        linkDownSinceTheReading.add(workerId);
    }

    /** {@code workerId}'s link is up again: its readings say so, and it takes parts of a split. */
    void bringLinkUp(final WorkerId workerId) {
        linkStates.remove(workerId);
        linkDownSinceTheReading.remove(workerId);
    }

    /** Every worker's configuration has model {@code modelName}, a profile's upstream model name (D403). */
    void configureModel(final WorkerModelName modelName) {
        configuredModels.add(modelName);
    }

    /** {@code worker}'s program reports running no engine, as one from before engines were reported does (D421). */
    void reportNoEngines(final WorkerId workerId) {
        reportingNoEngines.add(workerId);
    }

    /** {@code worker}'s list of models can't be read, while its status can. */
    void failModelsList(final WorkerId workerId) {
        withoutModelsList.add(workerId);
    }

    /** The files are back on {@code worker}'s disk. */
    void restoreModelFiles(final WorkerId workerId) {
        missingModelFiles.remove(workerId);
    }

    /**
     * {@code workerId}'s program reports {@code revision} from now on, as after it restarts with a new configuration.
     */
    void reportConfigurationRevision(
            final WorkerId workerId,
            final ConfigurationRevision revision
    ) {
        configurationRevisions.put(workerId, revision);
    }

    /** The ids of the instances whose starts the workers have refused, as invalid or for DECK's key, in order. */
    List<ModelInstanceId> refusedStartInstanceIds() {
        return List.copyOf(refusedStartInstanceIds);
    }

    void failNextLoad(final WorkerId workerId) {
        failingNextLoad.add(workerId);
    }

    List<InferenceServerStartRequest> startRequests() {
        return new ArrayList<>(startRequests);
    }

    List<ModelInstanceId> stopped() {
        return new ArrayList<>(stopped);
    }

    /** Where {@code workerId}'s inference server for {@code instanceId} listens. */
    synchronized InferenceServerAddress addressOf(final WorkerId workerId, final ModelInstanceId instanceId) {
        return requireNonNull(serversOn(workerId).get(instanceId), "a test asks only about a server it made").address;
    }

    /** The workers asked to stop an inference server, in the order they were asked, whether or not one ran there. */
    List<WorkerId> stopRequestWorkers() {
        return new ArrayList<>(stopRequestWorkers);
    }
}
