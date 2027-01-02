package com.strgmai.dealer.service;

import static com.strgmai.types.Priority.DEFAULT_REQUEST;
import static com.strgmai.dealer.DealerFixtures.AGENT_A;
import static com.strgmai.dealer.DealerFixtures.AGENT_B;
import static com.strgmai.dealer.DealerFixtures.QWEN;
import static com.strgmai.dealer.DealerFixtures.SMALL_A;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.strgmai.dealer.client.DeckRegistry;
import com.strgmai.dealer.config.DealerProperties;
import com.strgmai.dealer.config.DealerProperties.Timeouts;
import com.strgmai.dealer.config.DealerProperties.Timers;
import com.strgmai.dealer.exception.ModelNotFoundException;
import com.strgmai.dealer.model.RequestArrival;
import com.strgmai.dealer.model.RequestPlacement;
import com.strgmai.dealer.model.Session;
import com.strgmai.deck.client.DeckChatStreams;
import com.strgmai.types.ApiKey;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelName;
import com.strgmai.types.Priority;
import com.strgmai.types.SessionId;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * A chat completion is placed on a lease when some profile serves its model for the client. When no profile does, the
 * chat completion is refused.
 */
class ChatServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ChatRequest CHAT_REQUEST = ChatRequest.parse(
            "{\"stream\": true, \"messages\": []}",
            JSON
    );

    private final Scheduler scheduler = mock(Scheduler.class);
    private final DeckRegistry decks = mock(DeckRegistry.class);
    private final ChatService chatService = new ChatService(
            scheduler,
            decks,
            new DealerProperties(
                    new ApiKey("metrics-key-of-at-least-32-characters"),
                    new Timers(10, 10, 5, 5, 500, 1000, 5, 1000, 30000, 86400),
                    new Timeouts(5, 10, 5, 300, 5),
                    10,
                    List.of(),
                    List.of()
            )
    );

    /**
     * Opening the stream places nothing: the relay places the request once the stream runs, so the request waits inside
     * the stream (D431). It's placed for the client's session, model and priority.
     */
    @Test
    void aModelThatAProfileServesIsPlacedInsideItsStream() throws IOException {
        final var sessionId = new SessionId("s-1");
        when(scheduler.candidateProfiles(AGENT_A, false, new ModelName("small-a")))
                .thenReturn(List.of(SMALL_A));
        when(
                scheduler.placeRequest(
                        AGENT_A,
                        sessionId,
                        new ModelName("small-a"),
                        Priority.DEFAULT_REQUEST
                )
        )
                .thenReturn(
                        new RequestPlacement(
                                new Session(AGENT_A, sessionId),
                                SMALL_A,
                                new LeaseId("lease-1"),
                                new RequestArrival(0, Instant.EPOCH)
                        )
                );
        when(decks.openChatStream(any(), any(), any(), any()))
                .thenReturn(DeckChatStreams.of("data: [DONE]\n\n"));
        final var chatRelay = chatService.openChatStream(
                AGENT_A,
                sessionId,
                new ModelName("small-a"),
                Priority.DEFAULT_REQUEST,
                CHAT_REQUEST
        );
        verify(scheduler, never()).placeRequest(any(), any(), any(), any());
        final var out = new ByteArrayOutputStream();
        chatRelay.relayTo(out, failure -> new byte[0], profileRef -> new byte[0], profileRef -> {});
        assertThat(out.toString(UTF_8)).isEqualTo("data: [DONE]\n\n");
        verify(scheduler).placeRequest(
                AGENT_A,
                sessionId,
                new ModelName("small-a"),
                Priority.DEFAULT_REQUEST
        );
    }

    /**
     * A request without a session id gets a session of DEALER's own, whose id the relay returns: DEALER's prefix and a
     * UUID v7. Its candidates are those of a session that stays inside (D435).
     */
    @Test
    void aRequestWithoutASessionIdGetsASessionOfDealersOwn() throws IOException {
        final var modelName = new ModelName("small-a");
        when(scheduler.candidateProfiles(AGENT_A, true, modelName)).thenReturn(List.of(SMALL_A));
        when(decks.openChatStream(any(), any(), any(), any()))
                .thenReturn(DeckChatStreams.of("data: [DONE]\n\n"));
        final var chatRelay = chatService.openChatStream(
                AGENT_A,
                null,
                modelName,
                Priority.DEFAULT_REQUEST,
                CHAT_REQUEST
        );
        final var sessionId = chatRelay.sessionId();
        assertThat(sessionId.value()).startsWith("dealer-");
        final var uuid = UUID.fromString(sessionId.value().substring("dealer-".length()));
        assertThat(uuid.version()).isEqualTo(7);
        when(scheduler.placeRequest(AGENT_A, sessionId, modelName, DEFAULT_REQUEST))
                .thenReturn(
                        new RequestPlacement(
                                new Session(AGENT_A, sessionId),
                                SMALL_A,
                                new LeaseId("lease-1"),
                                new RequestArrival(0, Instant.EPOCH)
                        )
                );
        chatRelay.relayTo(
                new ByteArrayOutputStream(),
                failure -> new byte[0],
                profileRef -> new byte[0],
                profileRef -> {}
        );
        verify(scheduler).placeRequest(AGENT_A, sessionId, modelName, DEFAULT_REQUEST);
    }

    /**
     * A request without a session id, or with an id that DEALER made, can't reach an external profile. So a model that
     * only an external profile serves gets the 404 at once, with the reason (D384, #612's review).
     */
    @Test
    void aSessionThatStaysInsideGetsA404ForAModelOnlyAnExternalProfileServes() {
        final var modelName = QWEN.profile().modelName();
        when(scheduler.candidateProfiles(AGENT_A, true, modelName)).thenReturn(List.of());
        final var refusal = "No model profile serves \"nebius/Qwen3\" for client agent-a"
                + " (a session with an id that DEALER made stays inside)";
        assertThatThrownBy(
                () -> chatService.openChatStream(
                        AGENT_A,
                        null,
                        modelName,
                        DEFAULT_REQUEST,
                        CHAT_REQUEST
                )
        )
                .isInstanceOf(ModelNotFoundException.class)
                .hasMessage(refusal);
        final var dealersSessionId = Session.newDealerSessionId(Instant.EPOCH);
        assertThatThrownBy(
                () -> chatService.openChatStream(
                        AGENT_A,
                        dealersSessionId,
                        modelName,
                        DEFAULT_REQUEST,
                        CHAT_REQUEST
                )
        )
                .isInstanceOf(ModelNotFoundException.class)
                .hasMessage(refusal);
        verify(scheduler, never()).placeRequest(any(), any(), any(), any());
    }

    /**
     * No profile serves the model for the client. The chat completion is refused before anything is queued. If external
     * routing is the reason, the refusal says so.
     */
    @Test
    void aModelThatNoProfileServesForTheClientIsNotFound() {
        when(scheduler.candidateProfiles(AGENT_B, false, QWEN.profile().modelName()))
                .thenReturn(List.of());
        when(scheduler.candidateProfiles(AGENT_A, false, new ModelName("none")))
                .thenReturn(List.of());
        assertThatThrownBy(
                () -> chatService.openChatStream(AGENT_B, new SessionId("s-1"), QWEN.profile().modelName(), Priority.DEFAULT_REQUEST, CHAT_REQUEST)
        )
                .isInstanceOf(ModelNotFoundException.class)
                .hasMessage(
                        "No model profile serves \"nebius/Qwen3\" for client agent-b (external routing is off for this client)"
                );
        assertThatThrownBy(
                () -> chatService.openChatStream(AGENT_A, new SessionId("s-1"), new ModelName("none"), Priority.DEFAULT_REQUEST, CHAT_REQUEST)
        )
                .hasMessage("No model profile serves \"none\" for client agent-a");
        verify(scheduler, never()).placeRequest(any(), any(), any(), any());
    }
}
