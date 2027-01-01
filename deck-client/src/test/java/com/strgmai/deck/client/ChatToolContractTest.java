package com.strgmai.deck.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.api.contract.ApiContract;
import com.strgmai.deck.api.model.ChatCompletionRequest;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

/** The same tool conversation crosses both the router and the leased server. */
class ChatToolContractTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String REQUEST = """
            {
              "model":"demo","stream":true,
              "messages":[
                {"role":"user","name":"reader","content":[
                  {"type":"text","text":"Describe this book"},
                  {"type":"image_url","image_url":{"url":"https://example.org/book.png"}}]},
                {"role":"assistant","content":null,"tool_calls":[
                  {"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{}"}}]},
                {"role":"tool","tool_call_id":"call_1","content":"A book"}
              ],
              "tools":[{"type":"function","function":{"name":"lookup","parameters":{"type":"object"}}}],
              "tool_choice":{"type":"function","function":{"name":"lookup"}}
            }
            """;

    private static void checkRequest(final String body) {
        checkRequest(ApiContract.DEALER, body);
        checkRequest(ApiContract.DECK, body);
    }

    private static void checkRequest(final ApiContract contract, final String body) {
        contract.assertRequest("POST", CHAT, Map.of(
                "Authorization", "Bearer example", "Content-Type", "application/json",
                contract == ApiContract.DEALER ? "X-Session-Id" : "X-Lease-Id", "example-1"
        ), body);
    }

    @Test
    void bothDocumentsAcceptMultipartInputAndToolResults() {
        checkRequest(REQUEST);
        checkRequest(REQUEST.replace("\"content\":null,", "")
                .replace("{\"type\":\"function\",\"function\":{\"name\":\"lookup\"}}", "\"auto\""));
    }

    @Test
    void generatedModelKeepsEachRoleAndTheToolCallWhenForwarded() {
        final var mapper = JsonMapper.builder().build();
        final var body = REQUEST.replace("\"messages\":[", """
                "messages":[{"role":"system","content":"Use the catalogue"},
                            {"role":"developer","content":"Cite the book"},
                """);
        final var request = mapper.readValue(body, ChatCompletionRequest.class);
        final var forwarded = mapper.readTree(mapper.writeValueAsString(request));
        final var original = mapper.readTree(body);
        for (int index = 0; index < original.path("messages").size(); index++) {
            assertThat(forwarded.path("messages").path(index).path("role"))
                    .isEqualTo(original.path("messages").path(index).path("role"));
        }
        assertThat(forwarded.at("/messages/2/content")).isEqualTo(original.at("/messages/2/content"));
        assertThat(forwarded.at("/messages/3/tool_calls")).isEqualTo(original.at("/messages/3/tool_calls"));
        assertThat(forwarded.path("tool_choice")).isEqualTo(original.path("tool_choice"));
    }

    @Test
    void forwardingAPlainAssistantReplyDoesNotInventToolCalls() {
        final var mapper = JsonMapper.builder().build();
        final var request = mapper.readValue("""
                {"model":"demo","stream":true,"messages":[{"role":"assistant","content":"A book"}]}
                """, ChatCompletionRequest.class);
        final var forwarded = mapper.readTree(mapper.writeValueAsString(request));
        assertThat(forwarded.at("/messages/0/tool_calls").isMissingNode()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"role\":\"tool\",\"content\":\"missing call id\"}",
            "{\"role\":\"unknown\",\"content\":\"message\"}",
            "{\"role\":\"user\",\"content\":42}",
            "{\"role\":\"user\",\"content\":[{\"type\":\"text\"}]}",
            "{\"role\":\"user\",\"content\":[{\"type\":\"image_url\",\"text\":\"no image\"}]}",
            "{\"role\":\"assistant\",\"content\":null}",
            "{\"role\":\"assistant\",\"tool_calls\":[{}]}"
    })
    void rejectsMalformedMessages(final String message) {
        final var body = "{\"model\":\"demo\",\"stream\":true,\"messages\":[" + message + "]}";
        for (final var contract : new ApiContract[]{ApiContract.DEALER, ApiContract.DECK}) {
            assertThatThrownBy(() -> checkRequest(contract, body)).isInstanceOf(AssertionError.class);
        }
    }

    @Test
    void argumentFragmentsNeedOnlyTheCallIndexAfterTheFirstChunk() {
        final var stream = """
                data: {"choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{"}}]},"finish_reason":null}]}

                data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"}"}}]}}]}

                data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}

                data: [DONE]

                """;
        for (final var contract : new ApiContract[]{ApiContract.DEALER, ApiContract.DECK}) {
            contract.assertResponse("POST", CHAT, 200, "text/event-stream", stream);
            final var invalid = stream.replace("\"finish_reason\":\"tool_calls\"", "\"finish_reason\":\"unknown\"");
            assertThatThrownBy(() -> contract.assertResponse("POST", CHAT, 200, "text/event-stream", invalid))
                    .isInstanceOf(AssertionError.class);
        }
    }
}
