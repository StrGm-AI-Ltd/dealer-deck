package com.strgmai.functional;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.strgmai.functional.Chats.AGENT_A_KEY;
import static com.strgmai.functional.DealerDeckStack.BOARDS;
import static com.strgmai.functional.DealerDeckStack.INFERENCE_KEY;
import static com.strgmai.functional.DealerDeckStack.INFERENCE_SERVER_ADDRESS;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * #160: a chat through DEALER on a board's profile goes to the LOCAL DECK server. The server starts the model on the
 * board through the board's worker program, and waits for the model to run. Then the server relays the chat to the
 * instance's inference server. The board is a stand-in (WireMock), which plays both its worker program and the
 * llama.cpp server.
 */
class LocalDeckTest extends FunctionalTest {
    private static final String BOARD_PROFILE = BOARDS + "/qwen3-8b";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ANSWER = """
            data: {"model":"qwen3-8b","choices":[{"index":0,"delta":{"content":"Hello"}}]}

            data: {"model":"qwen3-8b","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

            data: {"model":"qwen3-8b","choices":[],"usage":{"prompt_tokens":5,"completion_tokens":1}}

            data: [DONE]

            """;

    @BeforeEach
    void theBoardsRequestsStartFromNone() {
        STACK.board().resetRequests();
    }

    @Test
    void aChatOnABoardsProfileRunsTheModelOnTheBoardAndAnswersFromIt() throws Exception {
        inferenceServerAnswers(
                aResponse()
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(ANSWER)
        );

        try (var chat = Chats.open(AGENT_A_KEY, newSessionId(), BOARD_PROFILE, false, 50)) {
            assertThat(chat.status()).isEqualTo(200);
            assertThat(chat.header("X-Dealer-Server")).isEqualTo(BOARDS);
            assertThat(chat.header("X-Dealer-Profile")).isEqualTo(BOARD_PROFILE);
            final var dataEvents = chat.remainingDataEvents();
            assertThat(dataEvents.getLast().done()).isTrue();
            assertThat(dataEvents.getFirst().data())
                    .contains("\"content\":\"Hello\"")
                    .contains("\"model\":\"Qwen3-8B\"");
        }
        STACK.board().verifyThat(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withHeader("Authorization", equalTo("Bearer " + INFERENCE_KEY))
                .withRequestBody(matchingJsonPath("$.model", equalTo("qwen3-8b"))));
    }

    /**
     * Suppose that a board's inference server drops the connection. The client gets DECK's 502, which names the worker,
     * never the board's address.
     */
    @Test
    void aBoardThatDropsTheChatIsA502ThatNamesItsWorkerNotItsAddress() throws Exception {
        inferenceServerAnswers(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));

        try (var chat = Chats.open(AGENT_A_KEY, newSessionId(), BOARD_PROFILE, false, 50)) {
            assertThat(chat.status()).isEqualTo(502);
            final var error = JSON.readTree(chat.remainingBody()).path("error");
            assertThat(error.path("type").asString()).isEqualTo("upstream_error");
            assertThat(error.path("message").asString())
                    .startsWith("Inference server on worker board-1 unreachable")
                    .doesNotContain(INFERENCE_SERVER_ADDRESS);
        }
    }

    private static void inferenceServerAnswers(final ResponseDefinitionBuilder response) {
        STACK.board().register(post(urlEqualTo("/v1/chat/completions")).willReturn(response));
    }
}
