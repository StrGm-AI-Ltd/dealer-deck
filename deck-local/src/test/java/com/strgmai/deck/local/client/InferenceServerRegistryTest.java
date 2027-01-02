package com.strgmai.deck.local.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.strgmai.deck.exception.UpstreamRefusedException.Reason.UNAVAILABLE;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.CHUNK;
import static com.strgmai.deck.model.UpstreamChatEvent.Kind.DONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.strgmai.deck.service.UpstreamChatStream;
import com.strgmai.deck.exception.UpstreamRefusedException;
import com.strgmai.deck.exception.UpstreamUnreachableException;
import com.strgmai.deck.exception.UpstreamConfigurationException;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.model.UpstreamChatEvent;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.types.ChatRequest;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.MemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.TokenPrices;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.util.unit.DataSize;
import tools.jackson.databind.json.JsonMapper;

/**
 * The LOCAL server's chats with its boards' inference servers, against a stand-in llama.cpp server: through the adapter
 * for OpenAI's chat API, which llama.cpp's server speaks.
 */
@ExtendWith(OutputCaptureExtension.class)
class InferenceServerRegistryTest {
    private static final ModelInstanceId INSTANCE_ID = new ModelInstanceId(
            UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10")
    );
    private static final WorkerName WORKER_NAME = new WorkerName("board-1");
    private static final String CHAT_PATH = "/v1/chat/completions";
    private static final String INFERENCE_KEY = "the-inference-key";
    private static final String ANSWER = """
            data: {"model":"qwen3-8b","choices":[{"delta":{"content":"Hello"}}]}

            data: {"model":"qwen3-8b","choices":[],"usage":{"prompt_tokens":5,"completion_tokens":1}}

            data: [DONE]

            """;
    private static final ModelProfile PROFILE = new ModelProfile(
            new ModelProfileId("qwen3-8b-local"),
            new ModelName("Qwen3-8B"),
            32768,
            null,
            null,
            new ModelName("qwen3-8b"),
            TokenPrices.NONE,
            new LocalProfileNeeds(LLAMA_CPP, new MemoryBytes(8L << 30))
    );

    @RegisterExtension
    static final WireMockExtension INFERENCE_SERVER = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    private Path directory;

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final InferenceServerRegistry registry = registryWithEndpoint("http://{address}/v1");
    private Path keyFile;
    private InferenceServerAddress address;

    /** A registry whose llama.cpp servers answer chats at {@code endpointTemplate}. */
    private InferenceServerRegistry registryWithEndpoint(final String endpointTemplate) {
        final var localProperties = new LocalProperties(
                Duration.ofSeconds(2),
                Duration.ofSeconds(2),
                Duration.ofMillis(10),
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(5),
                Duration.ofMinutes(1),
                Duration.ofMinutes(10),
                Duration.ofSeconds(90),
                DataSize.ofGigabytes(1),
                Map.of(LLAMA_CPP, endpointTemplate)
        );
        return new InferenceServerRegistry(
                localProperties,
                new OpenAiCompatibleInferenceServers(localProperties, mapper)
        );
    }

    @BeforeEach
    void anInferenceServerWithAKeyFile() throws IOException {
        keyFile = Files.writeString(
                directory.resolve("board-1-inference.key"),
                INFERENCE_KEY + "\n"
        );
        address = new InferenceServerAddress("localhost:" + INFERENCE_SERVER.getPort());
    }

    @Test
    void aChatReachesTheInferenceServerWithTheEnginesKeyAndItsNameForTheModel() throws IOException {
        answerWith(streamedAnswer());

        final var events = chat();

        assertThat(events).extracting(UpstreamChatEvent::kind)
                .containsExactly(CHUNK, CHUNK, DONE);
        assertThat(events.get(1).usage()).isEqualTo(new UpstreamChatEvent.Usage(5, 0, 1));
        assertThat(events.getFirst().text()).contains("\"model\":\"Qwen3-8B\"");
        INFERENCE_SERVER.verify(postRequestedFor(urlEqualTo(CHAT_PATH))
                .withHeader("Authorization", equalTo("Bearer " + INFERENCE_KEY))
                .withRequestBody(matchingJsonPath("$.model", equalTo("qwen3-8b")))
                .withRequestBody(matchingJsonPath("$.stream", equalTo("true"))));
    }

    /** The endpoint's scheme and path are the deployment's, not the code's: here, a proxy's path in front of the server. */
    @Test
    void aChatGoesToTheEndpointTheDeploymentConfigures() throws IOException {
        INFERENCE_SERVER.stubFor(post(urlEqualTo("/llama/v1/chat/completions")).willReturn(streamedAnswer()));

        final var events = chat(registryWithEndpoint("http://{address}/llama/v1"));

        assertThat(events).extracting(UpstreamChatEvent::kind)
                .containsExactly(CHUNK, CHUNK, DONE);
    }

    @Test
    void aReplacedKeyTakesEffectAtTheNextChat() throws IOException {
        answerWith(streamedAnswer());
        chat();
        Files.writeString(keyFile, "the-replaced-key");

        chat();

        INFERENCE_SERVER.verify(postRequestedFor(urlEqualTo(CHAT_PATH))
                .withHeader("Authorization", equalTo("Bearer the-replaced-key")));
    }

    @Test
    void aRejectedKeyIsTheDeploymentsMistakeAndIsLoggedWithoutTheKey(final CapturedOutput output) {
        answerWith(
                aResponse()
                        .withStatus(401)
                        .withBody("{\"error\": {\"message\": \"Invalid API Key\"}}")
        );

        assertThatThrownBy(this::chat)
                .isInstanceOf(UpstreamConfigurationException.class)
                .hasMessage("Inference server on worker board-1 rejected DECK's key for instance " + INSTANCE_ID);
        final var keyRefusalLine =
                "Inference server %s of instance %s on worker board-1 rejected the key in %s"
                        .formatted(address, INSTANCE_ID, keyFile);
        assertThat(output)
                .contains(keyRefusalLine)
                .doesNotContain(INFERENCE_KEY);
    }

    @Test
    void anotherRefusalIsTheInferenceServersOwn() {
        answerWith(
                aResponse()
                        .withStatus(503)
                        .withHeader("Retry-After", "5")
                        .withBody("{\"error\": {\"message\": \"Loading model\"}}")
        );

        assertThatThrownBy(this::chat)
                .isInstanceOfSatisfying(
                        UpstreamRefusedException.class,
                        exception -> assertThat(exception.reason()).isEqualTo(UNAVAILABLE)
                );
    }

    /** DEALER passes DECK's errors on to its clients, so they name the worker, never the board's address. */
    @Test
    void anInferenceServerThatCantBeReachedIsNamedByItsWorkerNotItsAddress() throws IOException {
        address = new InferenceServerAddress("localhost:" + unusedPort());

        assertThatThrownBy(this::chat)
                .isInstanceOf(UpstreamUnreachableException.class)
                .hasMessageStartingWith("Inference server on worker board-1 unreachable")
                .message()
                .doesNotContain(address.toString());
    }

    @Test
    void aKeyFileThatCantBeReadIsTheDeploymentsMistake(
            final CapturedOutput output
    ) throws IOException {
        Files.delete(keyFile);

        assertThatThrownBy(this::chat)
                .isInstanceOf(UpstreamConfigurationException.class)
                .hasMessage("The inference key for instance " + INSTANCE_ID + " can't be read");
        assertThat(output).contains(
                "The inference key file %s for instance %s on worker board-1 can't be read"
                        .formatted(keyFile, INSTANCE_ID)
        );
        assertThat(INFERENCE_SERVER.getAllServeEvents()).isEmpty();
    }

    @Test
    void anEmptyKeyFileIsTheDeploymentsMistake(final CapturedOutput output) throws IOException {
        Files.writeString(keyFile, " \n");

        assertThatThrownBy(this::chat)
                .isInstanceOf(UpstreamConfigurationException.class)
                .hasMessage("The inference key for instance " + INSTANCE_ID + " is empty");
        assertThat(output).contains(
                "The inference key file %s for instance %s on worker board-1 is empty"
                        .formatted(keyFile, INSTANCE_ID)
        );
        assertThat(INFERENCE_SERVER.getAllServeEvents()).isEmpty();
    }

    /**
     * A key that a header can't carry, here over two lines, is the deployment's mistake, found before any call. Neither
     * the exception nor the log holds the key (#599).
     */
    @Test
    void aKeyThatAHeaderCantCarryIsTheDeploymentsMistake(
            final CapturedOutput output
    ) throws IOException {
        Files.writeString(keyFile, "the-first-line-of-the-key\nthe-second-line-of-the-key\n");

        assertThatThrownBy(this::chat)
                .isInstanceOf(UpstreamConfigurationException.class)
                .hasMessage(
                        "The inference key for instance %s holds a character outside visible ASCII, from ! to ~"
                                .formatted(INSTANCE_ID)
                );
        assertThat(output.toString())
                .contains(
                        "The inference key file %s for instance %s on worker board-1 holds a character outside %s"
                                .formatted(keyFile, INSTANCE_ID, "visible ASCII, from ! to ~")
                )
                .doesNotContain("the-second-line-of-the-key");
        assertThat(INFERENCE_SERVER.getAllServeEvents()).isEmpty();
    }

    /** A port nothing listens on: one the system gave out, and that's closed again. */
    private static int unusedPort() throws IOException {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** The inference server's answer to a chat: a streamed completion. */
    private static ResponseDefinitionBuilder streamedAnswer() {
        return aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "text/event-stream")
                .withBody(ANSWER);
    }

    private void answerWith(final ResponseDefinitionBuilder response) {
        INFERENCE_SERVER.stubFor(post(urlEqualTo(CHAT_PATH)).willReturn(response));
    }

    /** A chat's events, read to the end. */
    private List<UpstreamChatEvent> chat() throws IOException {
        return chat(registry);
    }

    /** A chat's events through {@code chatRegistry}, read to the end. */
    private List<UpstreamChatEvent> chat(final InferenceServerRegistry chatRegistry) throws IOException {
        final var events = new ArrayList<UpstreamChatEvent>();
        try (UpstreamChatStream chatStream = chatRegistry.openChatStream(
                INSTANCE_ID,
                WORKER_NAME,
                address,
                keyFile,
                PROFILE,
                ChatRequest.parse(
                        "{\"model\": \"Qwen3-8B\", \"messages\": [{\"role\": \"user\", \"content\": \"Hi\"}]}",
                        mapper
                )
        )) {
            UpstreamChatEvent event;
            while ((event = chatStream.nextEvent()) != null) {
                events.add(event);
            }
        }
        return events;
    }
}
