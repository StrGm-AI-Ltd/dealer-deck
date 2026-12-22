package com.strgmai.deck.stub.service;

import static com.strgmai.deck.api.model.Implementation.STUB;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.deck.api.model.Readiness.UNLOADED;
import static com.strgmai.deck.api.model.WorkerState.IDLE;
import static com.strgmai.deck.api.model.WorkerState.LEASED;
import static com.strgmai.util.Nulls.mapNullable;
import static java.lang.Math.max;
import static java.lang.Math.min;
import static java.lang.Math.round;
import static java.lang.Thread.currentThread;
import static java.time.Instant.now;

import com.strgmai.deck.service.AbstractDeckServer;
import com.strgmai.deck.service.ChatStream;
import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.mapper.ChatChunkWriter;
import com.strgmai.deck.stub.config.StubProperties;
import com.strgmai.deck.util.TokenEstimates;
import com.strgmai.deck.exception.LeaseConflictException;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.OfferedProfile;
import com.strgmai.deck.model.OfferedProfile.LeaseReduction;
import com.strgmai.deck.model.OfferedProfile.Prices;
import com.strgmai.deck.model.OfferedProfile.Quantization;
import com.strgmai.deck.model.OfferedProfile.SpeedPoint;
import com.strgmai.deck.model.OfferedProfiles;
import com.strgmai.deck.model.ServerState;
import com.strgmai.deck.model.ServerState.Worker;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.service.ModelProfileRepository;
import com.strgmai.deck.api.model.LeaseState;
import com.strgmai.deck.api.model.WorkerState;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * The local DECK server, simulated (v0.5): three profiles over two workers. small-a and small-b use one worker each.
 * large needs both workers, so both small leases block a lease on it.
 * <p>
 * The profiles, their loading times and their prices are in the server's database. The server's own deployment
 * migrations fill it.
 * <p>
 * The profiles' hardware is simulated here. Loading, the time to first token, and the prefill and decode speeds are
 * simulated and scaled by {@code deck.time-factor}. The speeds fall as the context grows. A request streams at the
 * speeds that the profile advertises for the size of the request's prompt.
 */
@Component
public class StubServer extends AbstractDeckServer {

    record Speed(int contextTokens, double prefillTps, double decodeTps) {}

    /**
     * A profile's simulated hardware: the workers that it loads onto, its time to first token, its speeds, its weights.
     */
    record Simulation(
            List<String> workers,
            long ttftMs,
            List<Speed> speeds,
            String quantization,
            double bitsPerWeight
    ) {}

    /** A profile on offer, with its simulated hardware. */
    record ProfileDef(ModelProfile profile, Simulation simulation) {
        ModelProfileId id() {
            return profile.id();
        }

        List<String> workers() {
            return simulation.workers();
        }

        /** How long it takes to load: nothing without a load step. */
        long loadMs() {
            return profile.loadingTime() == null ? 0 : profile.loadingTime().toMillis();
        }
    }

    /** Each profile allows one lease, so a lease on one profile takes one lease from every profile that it overlaps. */
    private static final int LEASES_PER_PROFILE = 1;
    /** The completion length when a request doesn't set {@code max_tokens}. */
    private static final int DEFAULT_MAX_TOKENS = 40;
    private static final double MILLIS_PER_SECOND = 1000.0;
    /** While a profile is loading onto a worker, the worker's loaded profile is {@code loading <profile id>}. */
    private static final String LOADING_PREFIX = "loading ";

    private static final List<Speed> SMALL_SPEEDS = List.of(
            new Speed(4096, 800, 40), new Speed(16384, 600, 34), new Speed(32768, 450, 28));
    private static final List<Speed> LARGE_SPEEDS = List.of(
            new Speed(4096, 400, 25), new Speed(32768, 280, 20), new Speed(131072, 150, 14));

    /** The hardware that the stub simulates, for the profiles that its deployment migrations insert. */
    private static final Map<ModelProfileId, Simulation> SIMULATIONS = Map.of(
            new ModelProfileId("small-a"), new Simulation(List.of("w1"), 500, SMALL_SPEEDS, "q4_k_m", 4),
            new ModelProfileId("small-b"), new Simulation(List.of("w2"), 500, SMALL_SPEEDS, "q4_k_m", 4),
            new ModelProfileId("large"), new Simulation(List.of("w1", "w2"), 900, LARGE_SPEEDS, "q8_0", 8));

    private static final String[] WORDS = ("Here is a short answer from the simulated DECK stub. Prefer small, " + "focused functions, name things for what they do, test the behaviour rather than the implementation, " + "and keep side effects at the edges of the system so the core stays easy to reason about.")
            .split(" ");

    private final StubProperties stubProperties;
    private final ModelProfileRepository modelProfileRepository;
    /**
     * Waits for a simulated duration in milliseconds, with {@code Thread.sleep}. A test uses a recorder instead, so
     * its timing is deterministic.
     */
    private final LongConsumer sleeper;
    /** Each worker's loaded profile, in the workers' order: w1, then w2. */
    private final Map<String, String> loaded = new LinkedHashMap<>();

    @Autowired
    public StubServer(
            final DeckProperties properties,
            final StubProperties stubProperties,
            final ModelProfileRepository modelProfileRepository,
            final ObjectMapper mapper
    ) {
        this(properties, stubProperties, modelProfileRepository, mapper, StubServer::sleep);
    }

    StubServer(
            final DeckProperties properties,
            final StubProperties stubProperties,
            final ModelProfileRepository modelProfileRepository,
            final ObjectMapper mapper,
            final LongConsumer sleeper
    ) {
        super(properties, mapper);
        this.stubProperties = stubProperties;
        this.modelProfileRepository = modelProfileRepository;
        this.sleeper = sleeper;
        loaded.put("w1", "small-a");
        loaded.put("w2", "small-b");
    }

    private long scaled(final long millis) {
        return round(millis * stubProperties.timeFactor());
    }

    /** A speed point as the profile advertises it: faster by the time factor that the stub runs at. */
    private SpeedPoint advertisedSpeed(final Speed speed) {
        return new SpeedPoint(
                speed.contextTokens(),
                speed.prefillTps() / stubProperties.timeFactor(),
                speed.decodeTps() / stubProperties.timeFactor()
        );
    }

    /**
     * The time to the first token: the profile's fixed latency, then the prompt's prefill at the profile's speed for
     * the prompt's size. The time factor scales both.
     */
    private long timeToFirstTokenMillis(
            final ProfileDef profileDef,
            final long promptTokens,
            final Speed speed
    ) {
        return scaled(profileDef.simulation().ttftMs()) + round(
                promptTokens * MILLIS_PER_SECOND / speed.prefillTps() * stubProperties.timeFactor()
        );
    }

    /** The time between tokens at the profile's decode speed, scaled by the time factor. */
    private long millisPerToken(final Speed speed) {
        return round(MILLIS_PER_SECOND / speed.decodeTps() * stubProperties.timeFactor());
    }

    /**
     * How many tokens the stub streams: the request's {@code max_tokens}, or the default when the request names none.
     * The count stays between one and the number of words that the stub has.
     */
    private static int completionTokens(final ChatRequest chatRequest) {
        return (int) max(
                1,
                min(
                        chatRequest.maxTokens() == 0 ? DEFAULT_MAX_TOKENS : chatRequest.maxTokens(),
                        WORDS.length
                )
        );
    }

    /** The profiles on offer now, each with its simulated hardware. */
    private List<ProfileDef> profileDefs() {
        return modelProfileRepository.profilesOnOffer(now()).stream()
                .map(StubServer::profileDefOf)
                .toList();
    }

    /** {@code profile} with its simulated hardware. */
    private static ProfileDef profileDefOf(final ModelProfile profile) {
        return new ProfileDef(profile, simulationOf(profile.id()));
    }

    private static Simulation simulationOf(final ModelProfileId profileId) {
        final var simulation = SIMULATIONS.get(profileId);
        if (simulation == null) {
            throw new IllegalStateException(
                    "The stub simulates the hardware of profiles %s only, not of %s"
                            .formatted(SIMULATIONS.keySet(), profileId)
            );
        }
        return simulation;
    }

    private boolean overlaps(final ProfileDef first, final ProfileDef second) {
        return first.workers().stream()
                .anyMatch(second.workers()::contains);
    }

    /** The profile's speeds at {@code contextTokens}: linear between the two nearest points, clamped outside them. */
    private static Speed speedAt(final ProfileDef profileDef, final long contextTokens) {
        final var speedPoints = profileDef.simulation().speeds();
        if (contextTokens <= speedPoints.getFirst().contextTokens()) {
            return speedPoints.getFirst();
        }
        for (int pointIndex = 1; pointIndex < speedPoints.size(); pointIndex++) {
            final var upperPoint = speedPoints.get(pointIndex);
            if (contextTokens <= upperPoint.contextTokens()) {
                final var lowerPoint = speedPoints.get(pointIndex - 1);
                final var fractionBetweenPoints = (double) (contextTokens - lowerPoint.contextTokens()) / (upperPoint.contextTokens() - lowerPoint.contextTokens());
                return new Speed((int) contextTokens,
                        lowerPoint.prefillTps() + fractionBetweenPoints * (upperPoint.prefillTps() - lowerPoint.prefillTps()),
                        lowerPoint.decodeTps() + fractionBetweenPoints * (upperPoint.decodeTps() - lowerPoint.decodeTps()));
            }
        }
        return speedPoints.getLast();
    }

    private OfferedProfile offeredProfile(
            final ProfileDef profileDef,
            final List<ProfileDef> profileDefs
    ) {
        final boolean isLoaded;
        synchronized (lock) {
            isLoaded = profileDef.workers().stream()
                    .allMatch(worker -> profileDef.id().value().equals(loaded.get(worker)));
        }
        // a lease here takes a worker that every overlapping profile needs
        final var reductions = profileDefs.stream()
                .filter(other -> other != profileDef && overlaps(other, profileDef))
                .map(other -> new LeaseReduction(other.id(), LEASES_PER_PROFILE))
                .toList();
        final var speeds = profileDef.simulation().speeds().stream()
                .map(this::advertisedSpeed)
                .toList();
        final var profile = profileDef.profile();
        final var simulation = profileDef.simulation();
        return new OfferedProfile(profile.id(), profile.modelName(), null, profile.contextWindow(),
                new Quantization(simulation.quantization(), simulation.bitsPerWeight()), isLoaded ? LOADED : UNLOADED,
                mapNullable(profile.loadingTime(), loadingTime -> (int) scaled(loadingTime.toMillis())), reductions, Prices.of(profile.prices()),
                LEASES_PER_PROFILE, leaseStore.activeLeaseIds(profile.id()).size(), speeds);
    }

    private List<OfferedProfile> offeredProfiles(final List<ProfileDef> profileDefs) {
        return profileDefs.stream()
                .map(profileDef -> offeredProfile(profileDef, profileDefs))
                .toList();
    }

    @Override
    public OfferedProfiles modelProfiles() {
        return new OfferedProfiles(properties.serverName(), STUB, offeredProfiles(profileDefs()));
    }

    @Override
    protected ModelProfile profileOnOffer(final ModelProfileId profileId) {
        return modelProfileRepository.profileOnOffer(profileId, now())
                .orElseThrow(() -> new UnknownProfileException(profileId));
    }

    @Override
    protected LeaseRecord grantLease(final ModelProfile profile, final SessionRef sessionRef) {
        requireLock();
        final var profileDef = profileDefOf(profile);
        // each active lease keeps the profile that it was granted for, which may have left the offer since
        final var blockers = leaseStore.activeLeases().stream()
                .filter(other -> overlaps(profileDefOf(other.profile()), profileDef))
                .map(LeaseRecord::id)
                .toList();
        if (!blockers.isEmpty()) {
            throw new LeaseConflictException(
                    "Profile " + profile.id() + " is blocked by active leases",
                    blockers
            );
        }
        final var isLoaded = profileDef.workers().stream()
                .allMatch(worker -> profileDef.id().value().equals(loaded.get(worker)));
        final var leaseRecord = leaseStore.register(
                profile,
                sessionRef,
                isLoaded ? READY : LeaseState.LOADING
        );
        if (!isLoaded) {
            profileDef.workers()
                    .forEach(worker -> loaded.put(worker, LOADING_PREFIX + profileDef.id()));
            Thread.ofVirtual().start(() -> {
                sleeper.accept(scaled(profileDef.loadMs()));
                synchronized (lock) {
                    profileDef.workers()
                            .forEach(worker -> loaded.put(worker, profileDef.id().value()));
                    leaseStore.markReady(leaseRecord);
                }
            });
        }
        return leaseRecord;
    }

    @Override
    public ServerState state() {
        final var profileDefs = profileDefs();
        final List<Worker> workers;
        synchronized (lock) {
            final var activeLeaseRecords = leaseStore.activeLeases();
            workers = loaded.entrySet().stream()
                    .map(worker -> {
                        final var isLeased = activeLeaseRecords.stream()
                                .anyMatch(leaseRecord -> profileDefOf(leaseRecord.profile()).workers().contains(worker.getKey()));
                        return new Worker(
                                worker.getKey(),
                                worker.getValue(),
                                worker.getValue().startsWith(LOADING_PREFIX) ? WorkerState.LOADING : isLeased ? LEASED : IDLE
                        );
                    })
                    .toList();
        }
        return new ServerState(
                properties.serverName(),
                STUB,
                null,
                offeredProfiles(profileDefs),
                recentLeases(),
                workers,
                spendUsd()
        );
    }

    @Override
    public ChatStream openChatStream(
            final LeaseId leaseId,
            final @Nullable String providerAuthorization,
            final ChatRequest chatRequest
    ) {
        final var leaseRecord = leaseStore.activeLease(leaseId);
        final var profileDef = profileDefOf(leaseRecord.profile());
        final var completionTokens = completionTokens(chatRequest);
        final var includeUsage = chatRequest.includeUsage();
        final var promptTokens = TokenEstimates.fromChars(chatRequest.promptChars());
        final var speed = speedAt(profileDef, promptTokens);
        final ChatStream chatStream = out -> {
            final var deadline = now()
                    .plus(Duration.ofSeconds(stubProperties.loadingWaitSeconds()));
            while (leaseStore.isLoading(leaseRecord) && now().isBefore(deadline)) {
                sleeper.accept(stubProperties.loadingPollMillis());
            }
            sleeper.accept(timeToFirstTokenMillis(profileDef, promptTokens, speed));
            final var chunks = new ChatChunkWriter(
                    out,
                    mapper,
                    "chatcmpl-" + leaseRecord.id(),
                    now(),
                    profileDef.profile().modelName()
            );
            for (int tokenIndex = 0; tokenIndex < completionTokens; tokenIndex++) {
                chunks.writeContent(WORDS[tokenIndex] + " ", tokenIndex == 0);
                sleeper.accept(millisPerToken(speed));
            }
            chunks.writeFinish("stop");
            if (includeUsage) {
                // the stub has no prompt cache
                chunks.writeUsage(promptTokens, 0, completionTokens);
            }
            leaseStore.addUsage(leaseRecord, promptTokens, 0, completionTokens, false);
            chunks.writeDone();
        };
        return chatStream;
    }

    private static void sleep(final long millis) {
        try {
            Thread.sleep(max(0, millis));
        } catch (InterruptedException exception) {
            currentThread().interrupt();
        }
    }
}
