package ai.strgm.dealer.service;

import ai.strgm.dealer.client.DeckRegistry;
import ai.strgm.dealer.config.DealerProperties;
import ai.strgm.dealer.config.DealerProperties.ClientConfig;
import ai.strgm.dealer.exception.ModelNotFoundException;
import ai.strgm.types.ChatRequest;
import ai.strgm.types.ModelName;
import ai.strgm.types.Priority;
import ai.strgm.types.SessionId;
import java.time.Duration;
import org.springframework.stereotype.Service;

/** Routes a chat completion: to a profile that serves its model, on its session's lease, through that profile's DECK server. */
@Service
public class ChatService {
    private final Scheduler scheduler;
    private final DeckRegistry decks;
    private final Duration keepAliveInterval;

    public ChatService(
            final Scheduler scheduler,
            final DeckRegistry decks,
            final DealerProperties properties
    ) {
        this.scheduler = scheduler;
        this.decks = decks;
        this.keepAliveInterval = Duration.ofSeconds(properties.timers().keepAliveSeconds());
    }

    /**
     * Places the request on a lease for its session, and returns the relay that streams the completion from the
     * lease's DECK server: it waits for the lease to be ready, then opens the completion. Throws
     * {@link ModelNotFoundException} when no profile serves the model for the client, and the scheduler's exceptions
     * while the request is queued.
     */
    public ChatRelay openChatStream(
            final ClientConfig clientConfig,
            final SessionId sessionId,
            final ModelName modelName,
            final Priority priority,
            final ChatRequest chatRequest
    ) {
        // TODO(#62): say which DECK servers and model profiles the client may use, instead of its external-routing flag
        if (scheduler.candidateProfiles(clientConfig, modelName).isEmpty()) {
            throw new ModelNotFoundException("No DECK profile serves \"" + modelName + "\" for client " + clientConfig.name()
                    + (clientConfig.externalRouting() ? "" : " (external routing is off for this client)"));
        }
        final var requestPlacement = scheduler.placeRequest(clientConfig, sessionId, modelName, priority);
        return new ChatRelay(requestPlacement, chatRequest, modelName, priority, scheduler, decks, keepAliveInterval);
    }
}
