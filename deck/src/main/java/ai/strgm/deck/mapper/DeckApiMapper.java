package ai.strgm.deck.mapper;

import static ai.strgm.util.Nulls.mapNullable;

import ai.strgm.deck.api.model.DeckState;
import ai.strgm.deck.api.model.ErrorBody;
import ai.strgm.deck.api.model.ErrorResponse;
import ai.strgm.deck.api.model.Lease;
import ai.strgm.deck.api.model.LeaseConflict;
import ai.strgm.deck.api.model.LeaseReduction;
import ai.strgm.deck.api.model.Limitations;
import ai.strgm.deck.api.model.ModelProfile;
import ai.strgm.deck.api.model.ModelProfiles;
import ai.strgm.deck.api.model.Prices;
import ai.strgm.deck.api.model.Quantization;
import ai.strgm.deck.api.model.SpeedPoint;
import ai.strgm.deck.api.model.Usage;
import ai.strgm.deck.api.model.Worker;
import java.time.Instant;
import ai.strgm.deck.model.LeaseSnapshot;
import ai.strgm.deck.model.LeaseSnapshot.TokenUsage;
import ai.strgm.deck.model.OfferedProfile;
import ai.strgm.deck.model.OfferedProfiles;
import ai.strgm.deck.model.ServerState;
import ai.strgm.types.LeaseId;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.ObjectMapper;

/** Maps DECK's domain objects to the models generated from the DECK OpenAPI document (D144). */
public final class DeckApiMapper {
    private DeckApiMapper() {
    }

    public static ModelProfiles modelProfiles(final OfferedProfiles offeredProfiles) {
        return new ModelProfiles(offeredProfiles.serverName(), offeredProfiles.implementation(), offeredProfiles.profiles().stream()
                .map(DeckApiMapper::modelProfile)
                .toList());
    }

    /** The documented error body; {@code param} names the offending field or header, if any. */
    public static ErrorResponse errorResponse(
            final String message,
            final String type,
            final @Nullable String param
    ) {
        return new ErrorResponse(new ErrorBody(message, type).param(param));
    }

    /**
     * An error as a server-sent event, for a stream already under way (#116): the documented error body, as the event's
     * data. OpenAI's SDKs raise an error on such an event.
     */
    public static String errorEvent(
            final ObjectMapper mapper,
            final String message,
            final String type
    ) {
        return "data: " + mapper.writeValueAsString(errorResponse(message, type, null)) + "\n\n";
    }

    /** A lease conflict's body: the error, and the leases that block the request. */
    public static LeaseConflict leaseConflict(
            final String message,
            final String type,
            final List<LeaseId> blockers
    ) {
        return new LeaseConflict(new ErrorBody(message, type), blockers);
    }

    public static Lease lease(final LeaseSnapshot lease) {
        return new Lease(lease.id(), lease.profileId(), lease.sessionRef(), lease.state(), lease.createdAt().toEpochMilli(),
                mapNullable(lease.readyAt(), Instant::toEpochMilli), usage(lease.usage()));
    }

    private static Usage usage(final TokenUsage usage) {
        return new Usage(usage.promptTokens(), usage.cachedTokens(), usage.completionTokens(), usage.estimated());
    }

    public static DeckState deckState(final ServerState state) {
        final var profiles = state.profiles().stream()
                .map(DeckApiMapper::modelProfile)
                .toList();
        final var leases = state.leases().stream()
                .map(DeckApiMapper::lease)
                .toList();
        final var workers = state.workers().stream()
                .map(worker -> new Worker(worker.id(), worker.loadedProfile(), worker.state()))
                .toList();
        return new DeckState(state.serverName(), state.implementation(), state.provider(), workers, profiles, leases, state.spendUsd());
    }

    private static ModelProfile modelProfile(final OfferedProfile profile) {
        final var leaseReductions = profile.leaseReductions().stream()
                .map(reduction -> new LeaseReduction(reduction.profileId(), reduction.leases()))
                .toList();
        final var speeds = profile.speeds().stream()
                .map(point -> new SpeedPoint(point.contextTokens(), point.prefillTokensPerSecond(), point.decodeTokensPerSecond()))
                .toList();
        final var quantization = mapNullable(profile.quantization(), offered -> new Quantization(offered.format(), offered.bitsPerWeight()));
        final var prices = new Prices(profile.prices().inputPerMTok(), profile.prices().cachedInputPerMTok(), profile.prices().outputPerMTok());
        return new ModelProfile(profile.id(), profile.modelName(), profile.provider(), profile.contextWindow(), quantization, profile.readiness(),
                profile.loadingTimeMs(), new Limitations(leaseReductions), prices, profile.maxLeases(), profile.activeLeases(), speeds);
    }
}
