package com.strgmai.deck.mapper;

import static com.strgmai.util.Nulls.mapNullable;

import com.strgmai.deck.api.model.DeckState;
import com.strgmai.deck.api.model.ErrorBody;
import com.strgmai.deck.api.model.ErrorResponse;
import com.strgmai.deck.api.model.Lease;
import com.strgmai.deck.api.model.LeaseConflict;
import com.strgmai.deck.api.model.LeaseReduction;
import com.strgmai.deck.api.model.Limitations;
import com.strgmai.deck.api.model.ModelProfile;
import com.strgmai.deck.api.model.ModelProfiles;
import com.strgmai.deck.api.model.Prices;
import com.strgmai.deck.api.model.Quantization;
import com.strgmai.deck.api.model.SpeedPoint;
import com.strgmai.deck.api.model.Usage;
import com.strgmai.deck.api.model.Worker;
import java.time.Instant;
import com.strgmai.deck.model.LeaseSnapshot;
import com.strgmai.deck.model.LeaseSnapshot.TokenUsage;
import com.strgmai.deck.model.OfferedProfile;
import com.strgmai.deck.model.OfferedProfiles;
import com.strgmai.deck.model.ServerState;
import com.strgmai.types.LeaseId;
import java.util.List;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.ObjectMapper;

/** Maps DECK's domain objects to the models generated from the DECK OpenAPI document (D144). */
public final class DeckApiMapper {
    private DeckApiMapper() {
    }

    public static ModelProfiles modelProfiles(final OfferedProfiles offeredProfiles) {
        return new ModelProfiles(
                offeredProfiles.serverName(),
                offeredProfiles.implementation(),
                offeredProfiles.profiles().stream().map(DeckApiMapper::modelProfile).toList()
        );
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
     * An error as a server-sent event, for a stream already in progress (#116). The event's data is the documented
     * error body. OpenAI's SDKs raise an error on such an event.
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
        return new Lease(
                lease.id(),
                lease.profileId(),
                lease.sessionRef(),
                lease.state(),
                lease.createdAt().toEpochMilli(),
                mapNullable(lease.readyAt(), Instant::toEpochMilli),
                usage(lease.usage())
        );
    }

    private static Usage usage(final TokenUsage usage) {
        return new Usage(
                usage.promptTokens(),
                usage.cachedTokens(),
                usage.completionTokens(),
                usage.estimated()
        );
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
        return new DeckState(
                state.serverName(),
                state.implementation(),
                state.provider(),
                workers,
                profiles,
                leases,
                state.spendUsd()
        );
    }

    private static ModelProfile modelProfile(final OfferedProfile profile) {
        final var leaseReductions = profile.leaseReductions().stream()
                .map(reduction -> new LeaseReduction(reduction.profileId(), reduction.leases()))
                .toList();
        final var speeds = profile.speeds().stream()
                .map(point -> new SpeedPoint(point.contextTokens(), point.prefillTokensPerSecond(), point.decodeTokensPerSecond()))
                .toList();
        final var quantization = mapNullable(
                profile.quantization(),
                offered -> new Quantization(offered.format(), offered.bitsPerWeight())
        );
        final var prices = new Prices(
                profile.prices().inputPerMTok(),
                profile.prices().cachedInputPerMTok(),
                profile.prices().outputPerMTok()
        );
        return new ModelProfile(
                profile.id(),
                profile.modelName(),
                profile.provider(),
                profile.contextWindow(),
                quantization,
                profile.readiness(),
                profile.loadingTimeMs(),
                new Limitations(leaseReductions),
                prices,
                profile.maxLeases(),
                profile.activeLeases(),
                speeds
        );
    }
}
