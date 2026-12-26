package com.strgmai.dealer.controller;

import static com.strgmai.dealer.DealerFixtures.AGENT_A;
import static com.strgmai.dealer.DealerFixtures.QWEN;
import static com.strgmai.dealer.DealerFixtures.SMALL_B;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.strgmai.dealer.security.AuthFilter;
import com.strgmai.dealer.service.ChatService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * What only a direct call shows. Normally, the filter stops a request without a client key before the request reaches
 * the controller. A rejection keeps an exception as its cause: the exception that showed that the request is at fault.
 * And a placement comment's text: only a request placed again on another profile, after its stream started, gets one.
 */
class ChatControllerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void aRequestWithoutAClientIsUnauthorized() {
        final var controller = new ChatController(
                mock(ChatService.class),
                new ChatErrorEvents(JSON),
                JSON
        );
        assertThatThrownBy(() -> controller.chat("{}", "s-1", null, new MockHttpServletRequest(), new MockHttpServletResponse()))
                .isInstanceOfSatisfying(ApiException.class, rejected -> {
                    assertThat(rejected.status.value()).isEqualTo(401);
                    assertThat(rejected.type).isEqualTo("authentication_error");
                });
    }

    @Test
    void aRejectedRequestKeepsWhyAsItsCause() {
        final var controller = new ChatController(
                mock(ChatService.class),
                new ChatErrorEvents(JSON),
                JSON
        );
        final var request = new MockHttpServletRequest();
        request.setAttribute(AuthFilter.CLIENT_CONFIG_ATTRIBUTE, AGENT_A);
        final var chatRequest = "{\"model\": \"small-a\", \"stream\": true, \"messages\": []}";
        assertThatThrownBy(
                () -> controller.chat("{not json", "s-1", null, request, new MockHttpServletResponse())
        )
                .hasMessage("The request body isn't valid JSON")
                .hasCauseInstanceOf(JacksonException.class);
        assertThatThrownBy(
                () -> controller.chat(chatRequest, " ", null, request, new MockHttpServletResponse())
        )
                .hasMessage("Missing or invalid required header X-Session-Id")
                .hasCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                () -> controller.chat(chatRequest, null, null, request, new MockHttpServletResponse())
        )
                .hasMessage("Missing or invalid required header X-Session-Id")
                .hasNoCause();
        assertThatThrownBy(
                () -> controller.chat(chatRequest, "s-1", 0, request, new MockHttpServletResponse())
        )
                .hasMessage("X-Request-Priority must be between 1 and 100")
                .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    /**
     * A placement comment carries what the headers carry: the DECK server, the profile, and whether the server is
     * inside or outside (#553).
     */
    @Test
    void aPlacementCommentNamesTheServerTheProfileAndItsEgress() {
        assertThat(new String(ChatController.placementComment(SMALL_B), UTF_8))
                .isEqualTo(": dealer-placement server=stub profile=small-b egress=local\n\n");
        assertThat(new String(ChatController.placementComment(QWEN), UTF_8))
                .startsWith(": dealer-placement server=nebius ")
                .endsWith(" egress=external\n\n");
    }
}
