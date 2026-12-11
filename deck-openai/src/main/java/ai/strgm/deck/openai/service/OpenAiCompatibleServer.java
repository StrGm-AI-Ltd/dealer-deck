package ai.strgm.deck.openai.service;

import static ai.strgm.util.Nulls.mapNullable;
import static java.lang.Math.toIntExact;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.Instant.now;

import ai.strgm.deck.openai.client.ProviderClient;
import ai.strgm.deck.openai.model.UpstreamSettings;
import ai.strgm.deck.service.AbstractDeckServer;
import ai.strgm.deck.service.ChatStream;
import ai.strgm.deck.config.DeckProperties;
import ai.strgm.deck.util.TokenEstimates;
import ai.strgm.deck.exception.LeaseConflictException;
import ai.strgm.deck.model.LeaseRecord;
import ai.strgm.deck.model.ModelProfile;
import ai.strgm.deck.model.OfferedProfile;
import ai.strgm.deck.model.OfferedProfile.Prices;
import ai.strgm.deck.model.OfferedProfiles;
import ai.strgm.deck.exception.ProviderCredentialMissingException;
import ai.strgm.deck.exception.ProviderStreamFailedException;
import ai.strgm.deck.mapper.DeckApiMapper;
import ai.strgm.deck.repository.ModelProfileRepository;
import ai.strgm.deck.model.ServerState;
import ai.strgm.deck.exception.UnknownProfileException;
import ai.strgm.deck.api.model.Implementation;
import ai.strgm.deck.api.model.LeaseState;
import ai.strgm.deck.api.model.Readiness;
import ai.strgm.deck.openai.model.ProviderChatEvent;
import ai.strgm.deck.openai.model.ProviderChatEvent.Kind;
import ai.strgm.types.ChatRequest;
import ai.strgm.types.LeaseId;
import ai.strgm.types.ProfileId;
import ai.strgm.types.SessionRef;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * The DECK server backed by the OpenAI-compatible provider in its settings: Nebius Token Factory (D91, D92), or, until
 * the local DECK server (#160), a model server on the operator's own hardware, such as oMLX (D396). Its profiles are in its
 * database. The provider manages its own capacity, so profiles are always loaded and leases are granted at once, up to
 * each profile's maximum concurrency; a lease carries its session's usage. DECK stores no provider credentials in v0.5: it forwards the one
 * DEALER sends (D104).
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

    /** Profile {@code profileId}, which must be on offer now. */
    private ModelProfile profileOnOffer(final ProfileId profileId) {
        return modelProfileRepository.profileOnOffer(profileId, now())
                .orElseThrow(() -> new UnknownProfileException(profileId));
    }

    private List<OfferedProfile> profiles() {
        return modelProfileRepository.profilesOnOffer(now()).stream()
                .map(this::offeredProfile)
                .toList();
    }

    private OfferedProfile offeredProfile(final ModelProfile profile) {
        return new OfferedProfile(profile.id(), profile.modelName(), upstreamSettings.provider(), profile.contextWindow(), null,
                Readiness.LOADED, mapNullable(profile.loadingTime(), loadingTime -> toIntExact(loadingTime.toMillis())), List.of(),
                Prices.of(profile.prices()), profile.maxConcurrency(), activeLeaseIds(profile.id()).size(), List.of());
    }

    /** What DEALER is told this server is: its type in its settings. */
    private Implementation implementation() {
        return switch (upstreamSettings.serverType()) {
            case LOCAL -> Implementation.LOCAL;
            case EXTERNAL -> Implementation.EXTERNAL;
        };
    }

    @Override
    public OfferedProfiles modelProfiles() {
        return new OfferedProfiles(properties.serverName(), implementation(), profiles());
    }

    @Override
    protected LeaseRecord grantLease(final ProfileId profileId, final SessionRef sessionRef) {
        final var profile = profileOnOffer(profileId);
        final var activeLeaseIds = activeLeaseIds(profileId);
        if (concurrencyInUse(profile, activeLeaseIds.size())) {
            throw new LeaseConflictException("The instance budget of " + profileId + " (" + profile.maxConcurrency() + ") is in use",
                    activeLeaseIds);
        }
        return registerLease(profileId, profile.prices(), sessionRef, LeaseState.READY);
    }

    /** Whether {@code profile}'s maximum concurrency, if it has one, is used up by {@code activeLeases}. */
    private static boolean concurrencyInUse(
            final ModelProfile profile,
            final int activeLeases
    ) {
        return profile.maxConcurrency() != null && activeLeases >= profile.maxConcurrency();
    }

    @Override
    public ServerState state() {
        return new ServerState(properties.serverName(), implementation(), upstreamSettings.provider(), profiles(),
                recentLeases(), List.of(), spendUsd());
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
        final var leaseRecord = activeLeaseRecord(leaseId);
        final var profile = profileOnOffer(leaseRecord.profileId());
        final var providerEvents = providerClient.openChatStream(providerAuthorization, profile.upstreamModelName(), chatRequest);
        final var promptTokens = TokenEstimates.fromChars(chatRequest.promptChars());
        // A provider stream that breaks off, or ends before the completion does, is a 502 before DECK has sent an
        // event; after that, the status is sent, so it becomes an error event, and the stream ends without [DONE] (#116)
        final ChatStream chatStream = out -> {
            boolean sawUsage = false;
            long completionChars = 0;
            boolean sentEvent = false;
            boolean completionEnded = false;
            try (providerEvents) {
                ProviderChatEvent event;
                while ((event = providerEvents.nextEvent()) != null) {
                    if (event.usage() != null) {
                        sawUsage = true;
                        addUsage(leaseRecord, event.usage().promptTokens(), event.usage().cachedTokens(), event.usage().completionTokens(), false);
                    }
                    completionChars += event.contentChars();
                    out.write(event.text().getBytes(UTF_8));
                    out.flush();
                    sentEvent = true;
                    if (event.kind() != Kind.CHUNK) {
                        completionEnded = true;
                    }
                }
                if (!completionEnded) {
                    throw new ProviderStreamFailedException("Provider " + upstreamSettings.provider() + "'s stream ended before the completion did");
                }
            } catch (ProviderStreamFailedException exception) {
                if (!sentEvent) {
                    throw exception;
                }
                out.write(DeckApiMapper.errorEvent(mapper, exception.getMessage(), "upstream_error").getBytes(UTF_8));
                out.flush();
            } finally {
                // no flush here: each event is flushed as it's written, and a flush with nothing sent would commit an
                // empty 200 before a failure's 502 could replace it
                if (!sawUsage) {
                    addUsage(leaseRecord, promptTokens, 0, TokenEstimates.fromChars(completionChars), true);
                }
            }
        };
        return chatStream;
    }
}
