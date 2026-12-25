package com.strgmai.deck.local.acceptance;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.strgmai.worker.api.model.LinkState.UP;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toMap;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.strgmai.worker.api.model.LinkState;
import java.net.URI;
import java.util.Map;

/**
 * A board as the LOCAL DECK server sees it, played by WireMock: its worker program, as worker.yaml says it answers,
 * which runs nothing at first, starts an instance when asked and reports it running at once, and lists the instances
 * it runs; and the llama.cpp server that instance runs, at the board's own address, which answers every chat with
 * "Hello".
 */
final class StandInBoard {
    /** The model's name in the workers' configuration, which DECK sends the worker and the inference server. */
    static final String WORKERS_MODEL_NAME = "qwen3-8b";
    private static final String INSTANCES = "/instances/[0-9a-f-]+";
    private static final String CHAT_COMPLETIONS = "/v1/chat/completions";
    /** What a board reads free until a scenario says otherwise, as worker.yaml's example has it: about 14.6 GiB. */
    static final long BOARD_FREE_MEMORY_BYTES = 15728640000L;
    private static final String ANSWER = """
            data: {"model":"qwen3-8b","choices":[{"index":0,"delta":{"content":"Hello"}}]}

            data: {"model":"qwen3-8b","choices":[],"usage":{"prompt_tokens":5,"completion_tokens":1}}

            data: [DONE]

            """;

    private final WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());
    private long freeMemoryBytes = BOARD_FREE_MEMORY_BYTES;
    private LinkState linkState = UP;

    StandInBoard() {
        server.start();
        final var running = running("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10");
        server.stubFor(get(urlEqualTo("/instances")).willReturn(okJson("{\"instances\": []}")));
        readsFreeMemory(BOARD_FREE_MEMORY_BYTES);
        holdsTheModelsFiles(true);
        server.stubFor(put(urlPathMatching(INSTANCES)).willReturn(aResponse()
                .withStatus(201)
                .withHeader("Content-Type", "application/json")
                .withBody(running.replace("\"running\"", "\"starting\"")
                        .replace("\"" + inferenceServerAddress() + "\"", "null"))));
        server.stubFor(get(urlPathMatching(INSTANCES)).willReturn(okJson(running)));
        server.stubFor(post(urlEqualTo(CHAT_COMPLETIONS)).willReturn(aResponse()
                .withHeader("Content-Type", "text/event-stream")
                .withBody(ANSWER)));
    }

    /** The board's status from now on: it reads {@code freeMemoryBytes} free, of its 15.2 GiB. */
    void readsFreeMemory(final long freeMemoryBytes) {
        this.freeMemoryBytes = freeMemoryBytes;
        stubStatus();
    }

    /** The board's status from now on: its link is {@code linkState} (D429). */
    void readsItsLink(final LinkState linkState) {
        this.linkState = linkState;
        stubStatus();
    }

    /** Has the board's worker answer its status with what the board reads now. */
    private void stubStatus() {
        server.stubFor(get(urlEqualTo("/status")).willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": %s, "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000, "state": "%s"},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": ["llama_cpp"]}"""
                .formatted(freeMemoryBytes, linkState.getValue()))));
    }

    /** The board's list of models from now on: the profiles' model, with its files there or not (D419). */
    void holdsTheModelsFiles(final boolean holdsThem) {
        server.stubFor(get(urlEqualTo("/models")).willReturn(okJson(
                "{\"models\": [{\"name\": \"%s\", \"fileState\": \"%s\"}]}"
                        .formatted(WORKERS_MODEL_NAME, holdsThem ? "present" : "missing")
        )));
    }

    /** Where DECK reaches the board's worker program. */
    URI workerAddress() {
        return URI.create(server.baseUrl());
    }

    /** Where the board's worker reports that an instance's inference server answers. */
    String inferenceServerAddress() {
        return "localhost:" + server.port();
    }

    /** How many instances of {@code workersModelName} DECK has asked the board's worker to start. */
    int instancesStarted(final String workersModelName) {
        return server.findAll(putRequestedFor(urlPathMatching(INSTANCES))
                        .withRequestBody(matchingJsonPath("$.model", equalTo(workersModelName))))
                .size();
    }

    /**
     * The starts DECK has asked the board's worker for, of {@code role} parts of {@code workersModelName}: each instance's
     * id, with the start request's body.
     */
    Map<String, String> partStartRequests(
            final String workersModelName,
            final String role
    ) {
        return server.findAll(putRequestedFor(urlPathMatching(INSTANCES))
                        .withRequestBody(matchingJsonPath("$.model", equalTo(workersModelName)))
                        .withRequestBody(matchingJsonPath("$.role", equalTo(role))))
                .stream()
                .collect(toMap(StandInBoard::instanceIdIn, LoggedRequest::getBodyAsString));
    }

    /** How many chats the board's inference server has answered with {@code inferenceKey} for {@code workersModelName}. */
    int chatsAnswered(
            final String inferenceKey,
            final String workersModelName
    ) {
        return server.findAll(postRequestedFor(urlEqualTo(CHAT_COMPLETIONS))
                        .withHeader("Authorization", equalTo("Bearer " + inferenceKey))
                        .withRequestBody(matchingJsonPath("$.model", equalTo(workersModelName))))
                .size();
    }

    /** Has the board's worker list no instances, as a board whose inference servers have all gone does. */
    void listsNoInstances() {
        server.stubFor(get(urlEqualTo("/instances")).willReturn(okJson("{\"instances\": []}")));
    }

    /**
     * Has the board's worker list the instances DECK has asked it to start, as a worker lists the inference servers it
     * runs: what DECK finds when it next reconciles with the board.
     */
    void listsTheInstancesItRuns() {
        final var instances = server.findAll(putRequestedFor(urlPathMatching(INSTANCES))).stream()
                .map(StandInBoard::instanceIdIn)
                .map(this::running)
                .collect(joining(", ", "{\"instances\": [", "]}"));
        server.stubFor(get(urlEqualTo("/instances")).willReturn(okJson(instances)));
    }

    /** The id of the instance a request to the board's worker is about, the last segment of its path. */
    private static String instanceIdIn(final LoggedRequest request) {
        return request.getUrl().substring(request.getUrl().lastIndexOf('/') + 1);
    }

    /** Instance {@code instanceId}, as the board's worker reports it once it runs. */
    private String running(final String instanceId) {
        return """
                {"id": "%s", "role": "main", "model": "%s", "share": 1.0,
                 "state": "running", "address": "%s", "failure": null, "createdAtMs": 1796774400000}"""
                .formatted(instanceId, WORKERS_MODEL_NAME, inferenceServerAddress());
    }
}
