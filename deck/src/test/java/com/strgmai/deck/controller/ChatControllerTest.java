package com.strgmai.deck.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.strgmai.deck.service.DeckServer;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * What only a direct call shows: a rejected chat request keeps a cause. The cause is the exception that showed that the
 * request is at fault.
 */
class ChatControllerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void aBodyThatIsntJsonIsRejectedWithTheParsersExceptionAsItsCause() {
        final var controller = new ChatController(mock(DeckServer.class), JSON);
        assertThatThrownBy(() -> controller.chat("lease-1", null, "{not json"))
                .isInstanceOfSatisfying(ApiException.class, rejected -> assertThat(rejected.status.value()).isEqualTo(400))
                .hasMessage("The request body isn't valid JSON")
                .hasCauseInstanceOf(JacksonException.class);
    }
}
