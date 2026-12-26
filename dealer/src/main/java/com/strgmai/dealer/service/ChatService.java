package com.strgmai.dealer.service;

import com.strgmai.dealer.client.DeckRegistry;
import com.strgmai.dealer.config.DealerProperties;
import com.strgmai.dealer.config.DealerProperties.ClientConfig;
import com.strgmai.dealer.exception.ModelNotFoundException;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.ModelName;
import com.strgmai.types.Priority;
import com.strgmai.types.SessionId;
import java.time.Duration;
import org.springframework.stereotype.Service;

/**
 * Routes a chat completion: to a profile that serves its model, on its session's lease, through that profile's DECK
 * server.
 */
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
     * Returns the relay that places the request on a lease for its session, and streams the completion from the lease's
     * DECK server. The request waits for its lease inside the stream, so a client that has gone is noticed at the next
     * write (D431). Throws {@link ModelNotFoundException} when no profile serves the model for the client, before
     * anything is queued.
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
            final var routingNote = clientConfig.externalRouting()
                    ? ""
                    : " (external routing is off for this client)";
            throw new ModelNotFoundException(
                    "No model profile serves \"%s\" for client %s"
                            .formatted(modelName, clientConfig.name())
                            + routingNote
            );
        }
        return new ChatRelay(
                () -> scheduler.placeRequest(clientConfig, sessionId, modelName, priority),
                chatRequest,
                modelName,
                priority,
                scheduler,
                decks,
                keepAliveInterval
        );
    }
}
