package ai.strgm.dealer.service;

import static ai.strgm.dealer.DealerFixtures.AGENT_A;
import static ai.strgm.dealer.DealerFixtures.AGENT_B;
import static ai.strgm.dealer.DealerFixtures.QWEN;
import static ai.strgm.dealer.DealerFixtures.SMALL_A;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ai.strgm.dealer.client.DeckRegistry;
import ai.strgm.dealer.config.DealerProperties;
import ai.strgm.dealer.config.DealerProperties.Timeouts;
import ai.strgm.dealer.config.DealerProperties.Timers;
import ai.strgm.dealer.exception.ModelNotFoundException;
import ai.strgm.dealer.model.RequestPlacement;
import ai.strgm.dealer.model.Session;
import ai.strgm.types.ChatRequest;
import ai.strgm.types.LeaseId;
import ai.strgm.types.ModelName;
import ai.strgm.types.Priority;
import ai.strgm.types.SessionId;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** A chat completion is placed on a lease when some profile serves its model for the client, and refused when none does. */
class ChatServiceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ChatRequest CHAT_REQUEST = ChatRequest.parse("{\"stream\": true, \"messages\": []}", JSON);

    private final Scheduler scheduler = mock(Scheduler.class);
    private final DeckRegistry decks = mock(DeckRegistry.class);
    private final ChatService chatService = new ChatService(scheduler, decks, new DealerProperties("metrics-key", "",
            new Timers(10, 10, 5, 5, 500, 1000, 5), new Timeouts(5, 10, 5, 5), 10, List.of(), List.of()));

    @Test
    void aModelThatAProfileServesIsPlacedOnALease() {
        final var sessionId = new SessionId("s-1");
        when(scheduler.candidateProfiles(AGENT_A, new ModelName("small-a"))).thenReturn(List.of(SMALL_A));
        when(scheduler.placeRequest(AGENT_A, sessionId, new ModelName("small-a"), Priority.DEFAULT_REQUEST))
                .thenReturn(new RequestPlacement(new Session(AGENT_A, sessionId), SMALL_A, new LeaseId("lease-1")));
        final var chatRelay = chatService.openChatStream(AGENT_A, sessionId, new ModelName("small-a"), Priority.DEFAULT_REQUEST, CHAT_REQUEST);
        assertThat(chatRelay.profileId()).isEqualTo(SMALL_A.profile().id());
    }

    /** No profile serves the model for the client: refused before anything is queued, saying when external routing is why. */
    @Test
    void aModelThatNoProfileServesForTheClientIsNotFound() {
        when(scheduler.candidateProfiles(AGENT_B, QWEN.profile().modelName())).thenReturn(List.of());
        when(scheduler.candidateProfiles(AGENT_A, new ModelName("none"))).thenReturn(List.of());
        assertThatThrownBy(() -> chatService.openChatStream(AGENT_B, new SessionId("s-1"), QWEN.profile().modelName(), Priority.DEFAULT_REQUEST, CHAT_REQUEST))
                .isInstanceOf(ModelNotFoundException.class)
                .hasMessage("No DECK profile serves \"nebius/Qwen3\" for client agent-b (external routing is off for this client)");
        assertThatThrownBy(() -> chatService.openChatStream(AGENT_A, new SessionId("s-1"), new ModelName("none"), Priority.DEFAULT_REQUEST, CHAT_REQUEST))
                .hasMessage("No DECK profile serves \"none\" for client agent-a");
        verify(scheduler, never()).placeRequest(any(), any(), any(), any());
    }
}
