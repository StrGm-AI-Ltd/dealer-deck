package com.strgmai.deck.local.service.capacity;

import static com.strgmai.deck.model.LifecycleState.ACTIVE;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.api.model.LinkState.UP;
import static java.lang.Math.min;
import static java.util.Comparator.comparing;
import static java.util.Comparator.comparingInt;
import static java.util.Comparator.comparingLong;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.empty;
import static java.util.stream.Collectors.toMap;

import com.strgmai.deck.model.Engine;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.LeaseId;
import com.strgmai.types.MemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceRole;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * The domain model's "Choosing workers for a lease", splits included, over a snapshot of the workers, their instances,
 * their readings of their real free memory, what DECK keeps of their reports (engines, link and models' files), and the
 * profiles' parts they refused, by role (D424). The snapshot is immutable, so the rules need no lock, and the same
 * snapshot always gives the same choice: {@link LocalCapacity} takes one under the server's lock for each decision,
 * and acts on the choice in the same lock hold.
 * <p>
 * A worker takes a part of an instance only where the deployment authorizes the profile's engine and its program
 * reports running it: both say so (D421). A one-worker instance, or a split's MAIN part, goes only on a worker whose
 * program reports the model's files present, since it reads them; a HELPER gets its share over the link (D419).
 * <p>
 * A worker's memory is free, idle or taken: an idle instance (no lease, nothing under way, starting or running) is the
 * only kind that may be stopped to make room. Any other holds its memory, including one left stopping, which keeps it
 * until reconciliation finds it gone.
 */
final class WorkerChoice {
    /** A split has a MAIN part and at least one HELPER. */
    private static final int MIN_SPLIT_WORKERS = 2;
    /** A running instance before one still loading: false sorts before true. */
    private static final Comparator<InstanceFacts> LOADED_FIRST =
            comparing(instance -> instance.state() != RUNNING);

    private final List<Worker> workers;
    private final List<InstanceFacts> instances;
    /**
     * Each worker's real free memory, from its last reading (D408); none for a worker whose last reading of its status
     * or its models failed (D411, D419).
     */
    private final Map<WorkerId, FreeMemoryBytes> readings;
    /**
     * What DECK keeps of each worker's last reading that worked: its engines, its link's state and its models' files
     * (D419, D421, D429). A worker that hasn't reported has none.
     */
    private final Map<WorkerId, KeptReport> keptReports;
    /**
     * For each worker, its refusals: the profiles' parts it isn't given again, by role. They last until it reports a
     * changed configuration, or until the server restarts (D424, D426).
     */
    private final Map<WorkerId, Set<Refusal>> refusals;

    WorkerChoice(
            final List<Worker> workers,
            final List<InstanceFacts> instances,
            final Map<WorkerId, FreeMemoryBytes> readings,
            final Map<WorkerId, KeptReport> keptReports,
            final Map<WorkerId, Set<Refusal>> refusals
    ) {
        this.workers = List.copyOf(workers);
        this.instances = List.copyOf(instances);
        this.readings = Map.copyOf(readings);
        this.keptReports = Map.copyOf(keptReports);
        this.refusals = refusals.entrySet().stream()
                .collect(toMap(Map.Entry::getKey, refused -> Set.copyOf(refused.getValue())));
    }

    /** A worker chosen for a new instance, and the idle instances to stop there first, the one unused longest first. */
    record Choice(Worker worker, List<ModelInstanceId> victimIds) {
        Choice {
            victimIds = List.copyOf(victimIds);
        }
    }

    /**
     * A free instance of {@code profileId} for a new lease of {@code sessionRef}, only on active workers whose reports
     * DECK still keeps (D419): the one the session used last, whose cache may still hold its prompt; otherwise a
     * running one before one still loading (D270: a model already loaded first), then the one unused longest. A split
     * takes no new lease while DECK counts one of its workers' links as down, from a reading or a later answer (D429).
     */
    Optional<ModelInstanceId> freeInstanceOf(
            final ModelProfileId profileId,
            final SessionRef sessionRef
    ) {
        final var freeInstances = instances.stream()
                .filter(instance -> instance.profileId().equals(profileId)
                        && instance.free()
                        && isOnActiveWorkers(instance)
                        && isOnReportingWorkers(instance)
                        && (!instance.isSplit() || isOnWorkersWithTheirLinkUp(instance)))
                .toList();
        return lastUsedBy(sessionRef, freeInstances)
                .or(() -> loadedOrUnusedLongest(freeInstances))
                .map(InstanceFacts::id);
    }

    /** The one of {@code freeInstances} that {@code sessionRef} used last, if it used any. */
    private static Optional<InstanceFacts> lastUsedBy(
            final SessionRef sessionRef,
            final List<InstanceFacts> freeInstances
    ) {
        return freeInstances.stream()
                .filter(instance -> instance.wasLastUsedBy(sessionRef))
                .max(comparing(InstanceFacts::lastUsedAt));
    }

    /** The first of {@code freeInstances} by D270: a running one before one still loading, then the one unused longest. */
    private static Optional<InstanceFacts> loadedOrUnusedLongest(
            final List<InstanceFacts> freeInstances
    ) {
        return freeInstances.stream()
                .min(LOADED_FIRST.thenComparing(InstanceFacts::lastUsedAt));
    }

    /** The instances on a disabled worker with nothing under way that can still serve, which reconciliation stops. */
    List<ModelInstanceId> onDisabledWorkers() {
        return instances.stream()
                .filter(instance -> !instance.operationUnderWay()
                        && instance.state().canServe()
                        && !isOnActiveWorkers(instance))
                .map(InstanceFacts::id)
                .toList();
    }

    /** Whether every worker {@code instance} has a part on is active: one on a disabled worker takes no new lease. */
    private boolean isOnActiveWorkers(final InstanceFacts instance) {
        return instance.parts().stream()
                .allMatch(part -> worker(part.workerId())
                        .map(worker -> worker.state() == ACTIVE)
                        .orElse(false));
    }

    /** Whether every worker {@code instance} has a part on still has its last report kept (D419). */
    private boolean isOnReportingWorkers(final InstanceFacts instance) {
        return instance.parts().stream()
                .allMatch(part -> keptReports.containsKey(part.workerId()));
    }

    /** Whether DECK counts the link of each worker that {@code instance} is on as up (D429). */
    private boolean isOnWorkersWithTheirLinkUp(final InstanceFacts instance) {
        return instance.parts().stream()
                .allMatch(part -> linkIsUp(part.workerId()));
    }

    private Optional<Worker> worker(final WorkerId workerId) {
        return workers.stream()
                .filter(worker -> worker.id().equals(workerId))
                .findFirst();
    }

    /**
     * Whether some worker could hold an instance that needs {@code needs} on its own, by the deployment's record alone:
     * whether or not it refused one, runs the engine by its own report, or holds the model's files.
     */
    boolean fitsOneWorker(final LocalProfileNeeds needs) {
        return workers.stream()
                .anyMatch(worker -> worker.couldHold(needs));
    }

    /**
     * Whether some worker that may take a part of an instance needing {@code needs}, holds the files of
     * {@code modelName} and hasn't refused a MAIN start of {@code profileId} could hold one on its own: one-worker
     * instances go there.
     */
    boolean fitsOneWorkerHoldingModelFiles(
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs
    ) {
        return !candidatesFor(profileId, modelName, needs).isEmpty();
    }

    /**
     * Whether some worker that may take a part of an instance needing {@code needs}, and hasn't refused a MAIN start of
     * {@code profileId}, could hold one on its own, whether or not it holds the model's files: if so, the profile isn't
     * split, since a split slows every token while a copy of the files costs once (D270, D420, D424).
     */
    boolean fitsOneWorkerThatMayTakeIt(
            final ModelProfileId profileId,
            final LocalProfileNeeds needs
    ) {
        return workers.stream()
                .anyMatch(worker -> mayTakeAPart(worker, needs.engine())
                        && worker.couldHold(needs)
                        && !hasRefused(worker, profileId, MAIN));
    }

    /**
     * Whether some worker that may take a part needing the engine {@code needs} name holds the files of
     * {@code modelName}.
     */
    boolean hasWorkerHoldingModelFiles(
            final WorkerModelName modelName,
            final LocalProfileNeeds needs
    ) {
        return workers.stream()
                .anyMatch(worker -> mayTakeAPart(worker, needs.engine())
                        && holdsModelFiles(worker, modelName));
    }

    /**
     * Whether an instance of {@code profileId} that can serve runs on active workers whose reports DECK still keeps. It
     * keeps its profile offered, whatever those reports say now (D423). A split whose link counts as down still counts
     * here, though it takes no new lease (D429). One on a worker whose report went, as it stayed away for the report
     * retention, doesn't count: the worker may be off (D419).
     */
    boolean hasServingInstanceOf(final ModelProfileId profileId) {
        return instances.stream()
                .anyMatch(instance -> instance.profileId().equals(profileId)
                        && instance.state().canServe()
                        && isOnActiveWorkers(instance)
                        && isOnReportingWorkers(instance));
    }

    /**
     * Whether an instance of {@code profileId} runs that takes a new lease, so its profile is LOADED (D429). A split
     * whose worker's link DECK counts as down doesn't count, since DECK would refuse its lease.
     */
    boolean hasLoadedInstanceOf(final ModelProfileId profileId) {
        return instances.stream()
                .anyMatch(instance -> instance.profileId().equals(profileId)
                        && instance.state() == RUNNING
                        && (!instance.isSplit() || isOnWorkersWithTheirLinkUp(instance)));
    }

    /**
     * Whether the workers could ever hold a split of an instance of {@code profileId} that needs {@code needs}, by
     * their size alone (D409, D419). If they could, the profile is offered, though no one worker holding the files
     * could hold it. Only workers that may take a part count, whatever their link: a link that is down doesn't hide the
     * profile (D429). The MAIN part goes on one that holds the files of {@code modelName} and hasn't refused a MAIN
     * start of the profile. The HELPER parts go on ones that haven't refused a HELPER start (D424).
     */
    boolean couldSplit(
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs,
            final MemoryBytes overheadPerExtraWorker
    ) {
        final var mayTakeAPart = workers.stream()
                .filter(worker -> mayTakeAPart(worker, needs.engine()))
                .toList();
        return splitOver(
                mayTakeAPart,
                needs,
                overheadPerExtraWorker,
                worker -> worker.memoryBytes().value(),
                mayTakeTheMainPart(profileId, modelName, ExcludedWorkers.NONE),
                mayTakeAHelperPart(profileId)
        ).isPresent();
    }

    /**
     * Whether the workers the deployment authorizes for its engine could ever hold a split of an instance that needs
     * {@code needs}, by size alone, whatever they report.
     */
    boolean fitsSplit(final LocalProfileNeeds needs, final MemoryBytes overheadPerExtraWorker) {
        final var mayRunItsEngine = workers.stream()
                .filter(worker -> worker.mayRun(needs.engine()))
                .toList();
        return splitOver(
                mayRunItsEngine,
                needs,
                overheadPerExtraWorker,
                worker -> worker.memoryBytes().value(),
                worker -> true,
                worker -> true
        ).isPresent();
    }

    /**
     * The workers that could ever hold an instance of {@code profileId}, whose model is {@code modelName} and which
     * needs {@code needs}: they may take a part, are large enough, hold the model's files, and haven't refused a MAIN
     * start of it, which a one-worker instance's one part is (D424).
     */
    private List<Worker> candidatesFor(
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs
    ) {
        return workers.stream()
                .filter(worker -> mayTakeAPart(worker, needs.engine())
                        && worker.couldHold(needs)
                        && holdsModelFiles(worker, modelName)
                        && !hasRefused(worker, profileId, MAIN))
                .toList();
    }

    /**
     * Whether a worker that may take a part may take the MAIN part of a split of {@code profileId}: it holds the files
     * of {@code modelName}, hasn't refused a MAIN start of it, and {@code excludedWorkers} don't leave it out of it.
     */
    private Predicate<Worker> mayTakeTheMainPart(
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final ExcludedWorkers excludedWorkers
    ) {
        return worker -> holdsModelFiles(worker, modelName)
                && !hasRefused(worker, profileId, MAIN)
                && excludedWorkers.mayTakeTheMainPart(worker.id());
    }

    /** Whether a worker that may take a part may take a HELPER part of a split of {@code profileId} (D424). */
    private Predicate<Worker> mayTakeAHelperPart(final ModelProfileId profileId) {
        return worker -> !hasRefused(worker, profileId, HELPER);
    }

    /**
     * Whether {@code worker} may take a part that needs {@code engine}: the deployment authorizes it there, and its
     * program reports running it (D421).
     */
    private boolean mayTakeAPart(final Worker worker, final Engine engine) {
        return worker.mayRun(engine)
                && keptReportOf(worker)
                        .map(keptReport -> keptReport.engines().contains(engine))
                        .orElse(false);
    }

    /** Whether {@code worker}'s program last reported the files of model {@code modelName} present (D419). */
    private boolean holdsModelFiles(final Worker worker, final WorkerModelName modelName) {
        return keptReportOf(worker)
                .map(keptReport -> keptReport.modelFiles().holds(modelName))
                .orElse(false);
    }

    /** Whether {@code worker} refused to start a part of {@code profileId} in {@code role} (D424). */
    private boolean hasRefused(
            final Worker worker,
            final ModelProfileId profileId,
            final InstanceRole role
    ) {
        return refusals.getOrDefault(worker.id(), Set.of()).contains(new Refusal(profileId, role));
    }

    /**
     * Where a new instance of {@code profileId}, whose model is {@code modelName} and which needs {@code needs},
     * goes, on a worker {@code excludedWorkers} don't leave out of its one part, the MAIN part: a candidate worker
     * with that much memory free before one
     * where room must be made, each by the fewest model instances (D412), then the most free memory. Where room must be
     * made, idle instances are stopped, the one unused longest first. A worker that hasn't given a reading of its real
     * free memory gets nothing (D411).
     */
    Optional<Choice> placementFor(
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs,
            final ExcludedWorkers excludedWorkers
    ) {
        final var candidates = candidatesFor(profileId, modelName, needs).stream()
                .filter(worker -> hasReading(worker)
                        && excludedWorkers.mayTakeTheMainPart(worker.id()))
                .sorted(fewestInstancesThenMostFreeMemory())
                .toList();
        final var workerWithRoom = candidates.stream()
                .filter(worker -> freeMemoryOn(worker) >= needs.memoryBytes().value())
                .findFirst();
        if (workerWithRoom.isPresent()) {
            return Optional.of(new Choice(workerWithRoom.get(), List.of()));
        }
        return candidates.stream()
                .flatMap(worker -> choiceMakingRoomOn(worker, needs.memoryBytes()).stream())
                .findFirst();
    }

    /**
     * How an instance of {@code profileId}, which needs {@code needs} and fits on no one worker, is split over several
     * (D409), and the idle instances to stop first, if room must be made. A split over workers with room comes before
     * one where room must be made, as on one worker: first over the fewest workers whose free memory covers its memory
     * plus {@code overheadPerExtraWorker} for each worker past the first, which are those with the most free memory; if
     * none, over the fewest whose free memory and idle instances together cover it. Each part's memory is in proportion
     * to its worker's memory counted so (free, or free and idle), and its share of the layers in proportion to its
     * memory; the MAIN part goes on the worker holding the files of {@code modelName} with the most, first in
     * the list (D419), and that hasn't refused a MAIN start of it, its HELPER parts on workers that haven't refused a
     * HELPER start (D424). A worker takes a part only if it may take a part (D421), has a reading (D411) and has its
     * link up (D429). {@code excludedWorkers} mustn't leave it out either, and the MAIN part goes only on a worker that
     * they don't leave out of it. A worker with no more memory than the overhead can't help, since it would add more
     * to the split than it holds. None if no workers can hold it.
     */
    Optional<SplitChoice> splitFor(
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs,
            final MemoryBytes overheadPerExtraWorker,
            final ExcludedWorkers excludedWorkers
    ) {
        final var candidates = workers.stream()
                .filter(worker -> mayTakeAPart(worker, needs.engine())
                        && hasReading(worker)
                        && linkIsUp(worker)
                        && excludedWorkers.mayTakeAPart(worker.id()))
                .toList();
        final var splitWithRoom = splitOver(
                candidates,
                needs,
                overheadPerExtraWorker,
                this::freeMemoryOn,
                mayTakeTheMainPart(profileId, modelName, excludedWorkers),
                mayTakeAHelperPart(profileId)
        );
        return splitWithRoom
                .map(parts -> new SplitChoice(parts, List.of()))
                .or(() -> splitOver(
                        candidates,
                        needs,
                        overheadPerExtraWorker,
                        this::roomOn,
                        mayTakeTheMainPart(profileId, modelName, excludedWorkers),
                        mayTakeAHelperPart(profileId)
                ).map(parts -> new SplitChoice(parts, victimsFor(parts))));
    }

    /** A split chosen for a new instance: its parts, MAIN first, and the idle instances to stop first, each once. */
    record SplitChoice(List<ModelInstancePart> parts, List<ModelInstanceId> victimIds) {
        SplitChoice {
            parts = List.copyOf(parts);
            victimIds = List.copyOf(victimIds);
        }
    }

    /**
     * The parts of a split over the fewest of {@code candidates} whose memory, as {@code memoryOf} counts it, covers
     * the model's memory plus the overhead for each worker past the first, with the MAIN part on the one with the most
     * memory that {@code mayTakeMain}, and the HELPER parts on the others that {@code mayTakeHelper} with the most;
     * none if there's no such worker, or all of them together don't cover it.
     */
    private Optional<List<ModelInstancePart>> splitOver(
            final List<Worker> candidates,
            final LocalProfileNeeds needs,
            final MemoryBytes overheadPerExtraWorker,
            final ToLongFunction<Worker> memoryOf,
            final Predicate<Worker> mayTakeMain,
            final Predicate<Worker> mayTakeHelper
    ) {
        final var mostMemoryFirst = candidates.stream()
                .filter(worker -> memoryOf.applyAsLong(worker) > overheadPerExtraWorker.value())
                .sorted(comparingLong(memoryOf)
                        .reversed()
                        .thenComparing(worker -> worker.id().value()))
                .toList();
        return mostMemoryFirst.stream()
                .filter(mayTakeMain)
                .findFirst()
                .flatMap(mainWorker -> splitAround(
                        mainWorker,
                        helperWorkers(mainWorker, mostMemoryFirst, mayTakeHelper),
                        needs,
                        overheadPerExtraWorker,
                        memoryOf
                ));
    }

    /** Those of {@code mostMemoryFirst}, in that order, other than {@code mainWorker}, that {@code mayTakeHelper}. */
    private static List<Worker> helperWorkers(
            final Worker mainWorker,
            final List<Worker> mostMemoryFirst,
            final Predicate<Worker> mayTakeHelper
    ) {
        return mostMemoryFirst.stream()
                .filter(worker -> !worker.id().equals(mainWorker.id())
                        && mayTakeHelper.test(worker))
                .toList();
    }

    /**
     * The parts of a split with its MAIN part on {@code mainWorker} and its HELPER parts on the fewest of
     * {@code helperWorkers}, the first, the ones with the most memory, so that their memory covers the split's; none if
     * all of them don't.
     */
    private Optional<List<ModelInstancePart>> splitAround(
            final Worker mainWorker,
            final List<Worker> helperWorkers,
            final LocalProfileNeeds needs,
            final MemoryBytes overheadPerExtraWorker,
            final ToLongFunction<Worker> memoryOf
    ) {
        return IntStream.rangeClosed(MIN_SPLIT_WORKERS, helperWorkers.size() + 1)
                .mapToObj(workerCount -> splitWorkers(mainWorker, helperWorkers, workerCount))
                .filter(splitWorkers -> totalMemoryOn(splitWorkers, memoryOf)
                        >= splitMemory(needs, overheadPerExtraWorker, splitWorkers.size()))
                .findFirst()
                .map(splitWorkers -> splitParts(
                        splitWorkers,
                        splitMemory(needs, overheadPerExtraWorker, splitWorkers.size()),
                        memoryOf
                ));
    }

    /** {@code workerCount} workers for a split: {@code mainWorker} first, then the first of {@code helperWorkers}. */
    private static List<Worker> splitWorkers(
            final Worker mainWorker,
            final List<Worker> helperWorkers,
            final int workerCount
    ) {
        final var helpers = helperWorkers.stream()
                .limit(workerCount - 1L);
        return Stream.concat(Stream.of(mainWorker), helpers)
                .toList();
    }

    /** The memory a split over {@code workerCount} workers needs: the model's, plus the overhead for each extra worker. */
    private static long splitMemory(
            final LocalProfileNeeds needs,
            final MemoryBytes overheadPerExtraWorker,
            final int workerCount
    ) {
        return needs.memoryBytes().value() + overheadPerExtraWorker.value() * (workerCount - 1);
    }

    private static long totalMemoryOn(final List<Worker> splitWorkers, final ToLongFunction<Worker> memoryOf) {
        return splitWorkers.stream()
                .mapToLong(memoryOf)
                .sum();
    }

    /** {@code worker}'s free memory, and what stopping its idle instances would free: the most a part there can have. */
    private long roomOn(final Worker worker) {
        return freeMemoryOn(worker) + idleMemoryOn(worker);
    }

    /**
     * The parts of a split of {@code splitMemory} over {@code splitWorkers}, the MAIN part's worker first: a HELPER
     * on each worker after the first, with memory in proportion to its memory as {@code memoryOf} counts it, and the MAIN
     * part on the first with the rest, so the parts' memory adds up to {@code splitMemory} and their shares to 1.
     */
    private List<ModelInstancePart> splitParts(
            final List<Worker> splitWorkers,
            final long splitMemory,
            final ToLongFunction<Worker> memoryOf
    ) {
        final long totalMemory = totalMemoryOn(splitWorkers, memoryOf);
        final var helpers = splitWorkers.subList(1, splitWorkers.size()).stream()
                .map(worker -> {
                    final long helperMemory = inProportion(splitMemory, memoryOf.applyAsLong(worker), totalMemory);
                    return new ModelInstancePart(
                            worker.id(),
                            HELPER,
                            new MemoryBytes(helperMemory),
                            new Share((double) helperMemory / splitMemory)
                    );
                })
                .toList();
        final var main = new ModelInstancePart(
                splitWorkers.getFirst().id(),
                MAIN,
                new MemoryBytes(splitMemory - helpers.stream()
                        .mapToLong(helper -> helper.memoryBytes().value())
                        .sum()),
                new Share(1 - helpers.stream()
                        .mapToDouble(helper -> helper.share().value())
                        .sum())
        );
        return Stream.concat(Stream.of(main), helpers.stream())
                .toList();
    }

    /**
     * The idle instances to stop so each of {@code parts} has its memory free on its worker, MAIN's worker first, the one
     * unused longest first on each. An instance stopped for one part frees its memory on every worker it's on, so it
     * counts on each of them, and is named once. Each part fits its worker's free and idle memory, so there's always enough.
     */
    private List<ModelInstanceId> victimsFor(final List<ModelInstancePart> parts) {
        final List<InstanceFacts> victims = new ArrayList<>();
        parts.forEach(part -> victims.addAll(idleToStopOn(
                worker(part.workerId()).orElseThrow(),
                part.memoryBytes(),
                victims
        ).orElseThrow()));
        return victims.stream()
                .map(InstanceFacts::id)
                .toList();
    }

    /** {@code amount} × {@code part} ÷ {@code whole}, rounded down: bytes times bytes overflows a {@code long}. */
    private static long inProportion(
            final long amount,
            final long part,
            final long whole
    ) {
        return BigInteger.valueOf(amount)
                .multiply(BigInteger.valueOf(part))
                .divide(BigInteger.valueOf(whole))
                .longValueExact();
    }

    /**
     * Whether {@code worker}'s last reading, of its status and its models, worked: nothing is placed on it otherwise
     * (D411).
     */
    private boolean hasReading(final Worker worker) {
        return readings.containsKey(worker.id());
    }

    /**
     * Whether DECK counts {@code worker}'s link as up, so it may take a part of a split (D429). The state comes from
     * its last reading, or from a later {@code link_down} answer.
     */
    private boolean linkIsUp(final Worker worker) {
        return linkIsUp(worker.id());
    }

    /** Whether DECK counts the link of worker {@code workerId} as up; not if it has no kept report (D429). */
    private boolean linkIsUp(final WorkerId workerId) {
        return keptReportOf(workerId)
                .map(keptReport -> keptReport.linkState() == UP)
                .orElse(false);
    }

    /** What DECK keeps of {@code worker}'s last reading that worked; none if it hasn't reported. */
    private Optional<KeptReport> keptReportOf(final Worker worker) {
        return keptReportOf(worker.id());
    }

    /** What DECK keeps of worker {@code workerId}'s last reading that worked; none if it hasn't reported. */
    private Optional<KeptReport> keptReportOf(final WorkerId workerId) {
        return Optional.ofNullable(keptReports.get(workerId));
    }

    /** The workers that may take a part with {@code engine} but whose link DECK counts as down (D429). */
    List<WorkerName> workersWhoseLinkIsDown(final Engine engine) {
        return workers.stream()
                .filter(worker -> mayTakeAPart(worker, engine) && !linkIsUp(worker))
                .map(Worker::name)
                .toList();
    }

    /** Workers by D412's order: the fewest model instances first, then the most free memory. */
    private Comparator<Worker> fewestInstancesThenMostFreeMemory() {
        return comparingLong(this::modelInstanceCountOn)
                .thenComparing(comparingLong(this::freeMemoryOn).reversed());
    }

    private Optional<Choice> choiceMakingRoomOn(
            final Worker worker,
            final MemoryBytes neededMemory
    ) {
        return victimsOn(worker, neededMemory)
                .map(victimIds -> new Choice(worker, victimIds));
    }

    /**
     * The idle instances on {@code worker} to stop, the one unused longest first, for it to have {@code neededMemory}
     * free; none if stopping all of them wouldn't be enough.
     */
    private Optional<List<ModelInstanceId>> victimsOn(
            final Worker worker,
            final MemoryBytes neededMemory
    ) {
        return idleToStopOn(worker, neededMemory, List.of())
                .map(victims -> victims.stream()
                        .map(InstanceFacts::id)
                        .toList());
    }

    /**
     * The idle instances on {@code worker}, other than {@code stopping}, to stop, the one unused longest first, for it to
     * have {@code neededMemory} free, counting what {@code stopping} frees there; none if all of them wouldn't be enough.
     */
    private Optional<List<InstanceFacts>> idleToStopOn(
            final Worker worker,
            final MemoryBytes neededMemory,
            final List<InstanceFacts> stopping
    ) {
        final var idleOnWorker = instances.stream()
                .filter(instance -> instance.idle()
                        && instance.memoryOn(worker.id()) > 0
                        && !stopping.contains(instance))
                .sorted(comparing(InstanceFacts::lastUsedAt))
                .toList();
        final List<InstanceFacts> victims = new ArrayList<>();
        long freeMemory = freeMemoryOn(worker) + stopping.stream()
                .mapToLong(instance -> instance.memoryOn(worker.id()))
                .sum();
        for (final var idleInstance : idleOnWorker) {
            if (freeMemory >= neededMemory.value()) {
                break;
            }
            victims.add(idleInstance);
            freeMemory += idleInstance.memoryOn(worker.id());
        }
        return freeMemory >= neededMemory.value()
                ? Optional.of(List.copyOf(victims))
                : empty();
    }

    /** How many model instances have a part on {@code worker}: its models in use. */
    private long modelInstanceCountOn(final Worker worker) {
        return instances.stream()
                .filter(instance -> instance.memoryOn(worker.id()) > 0)
                .count();
    }

    /**
     * {@code worker}'s memory that no instance takes: the least of DECK's plan and the worker's last reading of its real
     * free memory, less what's planned or starting there, which the reading may not count yet (D408, D411). That's
     * conservative: a starting instance's memory that the reading already counts is taken off again. Only a worker with a
     * reading is ever asked about.
     */
    // TODO(#434): each instance's real memory, in place of its plan, once the worker reports it
    private long freeMemoryOn(final Worker worker) {
        final long plannedFreeMemory = worker.memoryBytes().value() - instances.stream()
                .mapToLong(instance -> instance.memoryOn(worker.id()))
                .sum();
        final var lastReading = requireNonNull(
                readings.get(worker.id()),
                "only a worker with a reading is placed on"
        );
        return min(
                plannedFreeMemory,
                lastReading.value() - plannedOrStartingMemoryOn(worker.id())
        );
    }

    /** The memory on {@code workerId} of the instances that are planned or starting, not all of it in use yet. */
    private long plannedOrStartingMemoryOn(final WorkerId workerId) {
        return instances.stream()
                .filter(instance -> instance.state().isBeforeRunning())
                .mapToLong(instance -> instance.memoryOn(workerId))
                .sum();
    }

    /** {@code worker}'s memory that idle instances take, which stopping them would free. */
    private long idleMemoryOn(final Worker worker) {
        return instances.stream()
                .filter(InstanceFacts::idle)
                .mapToLong(instance -> instance.memoryOn(worker.id()))
                .sum();
    }

    /**
     * The leases whose end would make room for an instance of {@code profileId}, whose model is {@code modelName} and
     * which needs {@code needs}: the fewest on one candidate worker, the largest first, which with its free
     * memory and idle instances would then free enough. None if no worker can make room that way. An ended lease's
     * instance goes on running, idle, so the next attempt can stop it; one still loading can't be, so its lease isn't
     * named.
     */
    // TODO(#172): DECK ends the leases DEALER allows itself, as few as it can, instead of naming them
    List<LeaseId> leasesInTheWay(
            final ModelProfileId profileId,
            final WorkerModelName modelName,
            final LocalProfileNeeds needs
    ) {
        return candidatesFor(profileId, modelName, needs).stream()
                .filter(this::hasReading)
                .flatMap(worker -> leasesToEndOn(worker, needs.memoryBytes()).stream())
                .min(comparingInt(List::size))
                .orElse(List.of());
    }

    private Optional<List<LeaseId>> leasesToEndOn(
            final Worker worker,
            final MemoryBytes neededMemory
    ) {
        final var leasedOnWorker = instances.stream()
                .filter(instance -> instance.leaseId() != null
                        && !instance.operationUnderWay()
                        && instance.memoryOn(worker.id()) > 0)
                .sorted(comparingLong(
                        (InstanceFacts instance) -> instance.memoryOn(worker.id())
                ).reversed())
                .toList();
        final List<LeaseId> leaseIds = new ArrayList<>();
        long freeMemory = freeMemoryOn(worker) + idleMemoryOn(worker);
        for (final var leasedInstance : leasedOnWorker) {
            if (freeMemory >= neededMemory.value()) {
                break;
            }
            leaseIds.add(requireNonNull(leasedInstance.leaseId(), "only instances with a lease"));
            freeMemory += leasedInstance.memoryOn(worker.id());
        }
        return freeMemory >= neededMemory.value()
                ? Optional.of(List.copyOf(leaseIds))
                : empty();
    }
}
