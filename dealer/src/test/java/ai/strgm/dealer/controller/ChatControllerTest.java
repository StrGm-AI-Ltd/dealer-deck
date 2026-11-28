package ai.strgm.dealer.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import ai.strgm.dealer.service.ChatService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.json.JsonMapper;

/** What only a direct call shows: the filter normally stops a request without a client key before the controller. */
class ChatControllerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void aRequestWithoutAClientIsUnauthorized() {
        final var controller = new ChatController(mock(ChatService.class), new ChatErrorEvents(JSON), JSON);
        assertThatThrownBy(() -> controller.chat("{}", "s-1", null, new MockHttpServletRequest()))
                .isInstanceOfSatisfying(ApiException.class, rejected -> {
                    assertThat(rejected.status.value()).isEqualTo(401);
                    assertThat(rejected.type).isEqualTo("authentication_error");
                });
    }
}
