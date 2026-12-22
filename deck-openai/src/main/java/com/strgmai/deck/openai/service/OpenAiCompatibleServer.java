package com.strgmai.deck.openai.service;

import static com.strgmai.deck.api.model.Implementation.EXTERNAL;
import static com.strgmai.deck.api.model.Implementation.LOCAL;
import static com.strgmai.deck.api.model.LeaseState.READY;
import static com.strgmai.deck.api.model.Readiness.LOADED;
import static com.strgmai.util.Nulls.mapNullable;
import static java.lang.Math.toIntExact;
import static java.time.Instant.now;

import com.strgmai.deck.openai.client.ProviderClient;
import com.strgmai.deck.openai.model.UpstreamSettings;
import com.strgmai.deck.service.AbstractDeckServer;
import com.strgmai.deck.service.ChatStream;
import com.strgmai.deck.config.DeckProperties;
import com.strgmai.deck.exception.LeaseConflictException;
import com.strgmai.deck.model.LeaseRecord;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.OfferedProfile;
import com.strgmai.deck.model.OfferedProfile.Prices;
import com.strgmai.deck.model.OfferedProfiles;
import com.strgmai.deck.exception.ProviderCredentialMissingException;
import com.strgmai.deck.service.ModelProfileRepository;
import com.strgmai.deck.model.ServerState;
import com.strgmai.deck.exception.UnknownProfileException;
import com.strgmai.deck.api.model.Implementation;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * The DECK server backed by the OpenAI-compatible provider in its settings. The provider is Nebius Token Factory (D91,
 * D92). Until the local DECK server (#160) is ready, it can also be a model server on the operator's own hardware,
 * such as oMLX (D396).
 * <p>
 * The server's profiles are in its database. The provider manages its own capacity, so profiles are always loaded and
 * leases are granted at once. Leases are granted up to each profile's maximum concurrency. A lease carries its
 * session's usage.
 * <p>
 * DECK stores no provider credentials in v0.5: it forwards the credential that DEALER sends (D104).
 */
@Component
public class OpenAiCompatibleServer extends AbstractDeckServer {

    private final ProviderClient providerClient;
    private final UpstreamSettings upstreamSettings;
    private final ModelProfileRepository modelProfileRepository;

    public OpenAiCompatibleServer(
            final DeckProperties properties,
            final UpstreamSettings upstreamSettings,
            final ModelProfileRepository modelProfileRepository,
            final ProviderClient providerClient,
            final ObjectMapper mapper
    ) {
        super(properties, mapper);
        this.upstreamSettings = upstreamSettings;
        this.modelProfileRepository = modelProfileRepository;
        this.providerClient = providerClient;
    }

    @Override
    protected ModelProfile profileOnOffer(final ModelProfileId profileId) {
        return modelProfileRepository.profileOnOffer(profileId, now())
                .orElseThrow(() -> new UnknownProfileException(profileId));
    }

    private List<OfferedProfile> profiles() {
        return modelProfileRepository.profilesOnOffer(now()).stream()
                .map(this::offeredProfile)
                .toList();
    }

    private OfferedProfile offeredProfile(final ModelProfile profile) {
        return new OfferedProfile(
                profile.id(),
                profile.modelName(),
                upstreamSettings.provider(),
                profile.contextWindow(),
                null,
                LOADED,
                mapNullable(
                        profile.loadingTime(),
                        loadingTime -> toIntExact(loadingTime.toMillis())
                ),
                List.of(),
                Prices.of(profile.prices()),
                profile.maxConcurrency(),
                leaseStore.activeLeaseIds(profile.id()).size(),
                List.of()
        );
    }

    /** What this server tells DEALER that it is: its type in its settings. */
    private Implementation implementation() {
        return switch (upstreamSettings.serverType()) {
            case LOCAL -> LOCAL;
            case EXTERNAL -> EXTERNAL;
        };
    }

    @Override
    public OfferedProfiles modelProfiles() {
        return new OfferedProfiles(properties.serverName(), implementation(), profiles());
    }

    @Override
    protected LeaseRecord grantLease(final ModelProfile profile, final SessionRef sessionRef) {
        requireLock();
        final var activeLeaseIds = leaseStore.activeLeaseIds(profile.id());
        if (concurrencyInUse(profile, activeLeaseIds.size())) {
            throw new LeaseConflictException(
                    "The instance budget of %s (%s) is in use"
                            .formatted(profile.id(), profile.maxConcurrency()),
                    activeLeaseIds
            );
        }
        return leaseStore.register(profile, sessionRef, READY);
    }

    /** Whether {@code activeLeases} reach {@code profile}'s maximum concurrency, if the profile has one. */
    private static boolean concurrencyInUse(
            final ModelProfile profile,
            final int activeLeases
    ) {
        return profile.maxConcurrency() != null && activeLeases >= profile.maxConcurrency();
    }

    @Override
    public ServerState state() {
        return new ServerState(
                properties.serverName(),
                implementation(),
                upstreamSettings.provider(),
                profiles(),
                recentLeases(),
                List.of(),
                spendUsd()
        );
    }

    @Override
    public ChatStream openChatStream(
            final LeaseId leaseId,
            final @Nullable String providerAuthorization,
            final ChatRequest chatRequest
    ) {
        if (providerAuthorization == null || providerAuthorization.isBlank()) {
            throw new ProviderCredentialMissingException();
        }
        final var leaseRecord = leaseStore.activeLease(leaseId);
        return relayCompletion(
                leaseRecord,
                chatRequest,
                ProviderClient.providerLabel(upstreamSettings),
                providerClient.openChatStream(
                        providerAuthorization,
                        leaseRecord.profile(),
                        chatRequest
                )
        );
    }
}
