package com.strgmai.deck.local.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.deck.model.LifecycleState.ACTIVE;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.api.model.InstanceState.STARTING;
import static com.strgmai.worker.api.model.LinkState.UP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.strgmai.deck.local.model.InferenceServerStartRequest;
import com.strgmai.deck.local.config.LocalProperties;
import com.strgmai.deck.local.exception.InferenceServerStartRefusedException;
import com.strgmai.deck.local.exception.LinkDownException;
import com.strgmai.deck.local.exception.ModelFilesMissingException;
import com.strgmai.deck.local.exception.WorkerKeyRefusedException;
import com.strgmai.deck.local.exception.WorkerUnavailableException;
import com.strgmai.deck.local.exception.WorkerUnreachableException;
import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.deck.local.model.WorkerReading;
import com.strgmai.deck.model.Worker;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.model.WorkerName;
import com.strgmai.types.ConfigurationRevision;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceState;
import com.strgmai.worker.api.model.ModelFileState;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;

/** The LOCAL server's adapter to its workers' programs, against a stand-in worker: its key, its answers and its failures. */
class WorkerRegistryTest {
    private static final ModelInstanceId INSTANCE_ID = new ModelInstanceId(
            UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10")
    );
    private static final String INSTANCE_PATH = "/instances/" + INSTANCE_ID;
    private static final String RUNNING = """
            {"id": "019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10", "role": "main", "model": "qwen3-8b", "share": 1.0, "state": "running",
             "address": "192.0.2.11:20000", "failure": null, "createdAtMs": 1796774400000}""";
    private static final String UNKNOWN = "{\"error\": {\"message\": \"Unknown instance\", \"type\": \"not_found\", \"code\": null, \"param\": null}}";

    @RegisterExtension
    static final WireMockExtension WORKER = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();
    /** The same worker's program, after the worker has moved to another address. */
    @RegisterExtension
    static final WireMockExtension MOVED_WORKER = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @TempDir
    private Path directory;

    private final WorkerRegistry registry = new WorkerRegistry(new LocalProperties(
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
            Map.of(LLAMA_CPP, "http://{address}/v1")
    ));
    private Worker worker;

    @BeforeEach
    void aWorkerWithAKeyFile() throws IOException {
        Files.writeString(directory.resolve("board-1.key"), "the-worker-key\n");
        worker = new Worker(
                new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1")),
                new WorkerName("board-1"),
                URI.create(WORKER.baseUrl()),
                directory.resolve("board-1.key"),
                gib(14),
                ACTIVE,
                Map.of(LLAMA_CPP, directory.resolve("inference.key"))
        );
    }

    @Test
    void theWorkersInferenceServersAreListedWithTheKeyFromItsFile() {
        WORKER.stubFor(get("/instances").willReturn(okJson("{\"instances\": [" + RUNNING + "]}")));

        assertThat(registry.inferenceServerInstances(worker)).singleElement()
                .satisfies(inferenceServer -> assertThat(inferenceServer.state()).isEqualTo(InstanceState.RUNNING));
        WORKER.verify(
                getRequestedFor(urlEqualTo("/instances"))
                        .withHeader("Authorization", equalTo("Bearer the-worker-key"))
        );
    }

    @Test
    void aReplacedKeyIsUsedFromTheNextCall() throws IOException {
        WORKER.stubFor(get("/instances").willReturn(okJson("{\"instances\": []}")));
        registry.inferenceServerInstances(worker);

        Files.writeString(directory.resolve("board-1.key"), "a-new-worker-key");
        registry.inferenceServerInstances(worker);

        WORKER.verify(
                getRequestedFor(urlEqualTo("/instances"))
                        .withHeader("Authorization", equalTo("Bearer a-new-worker-key"))
        );
    }

    @Test
    void aWorkerMovedToAnotherAddressIsCalledThereFromTheNextCall() {
        WORKER.stubFor(get("/instances").willReturn(okJson("{\"instances\": []}")));
        MOVED_WORKER.stubFor(
                get("/instances").willReturn(okJson("{\"instances\": [" + RUNNING + "]}"))
        );
        registry.inferenceServerInstances(worker);

        final var movedWorker = new Worker(
                worker.id(),
                worker.name(),
                URI.create(MOVED_WORKER.baseUrl()),
                worker.keyFile(),
                worker.memoryBytes(),
                worker.state(),
                worker.inferenceKeyFiles()
        );

        assertThat(registry.inferenceServerInstances(movedWorker)).hasSize(1);
        WORKER.verify(1, getRequestedFor(urlEqualTo("/instances")));
        MOVED_WORKER.verify(
                getRequestedFor(urlEqualTo("/instances"))
                        .withHeader("Authorization", equalTo("Bearer the-worker-key"))
        );
    }

    @Test
    void anInferenceServerIsReadStartedAndStopped() {
        WORKER.stubFor(get(INSTANCE_PATH).willReturn(okJson(RUNNING)));
        WORKER.stubFor(
                put(INSTANCE_PATH)
                        .willReturn(
                                aResponse()
                                        .withStatus(201)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                RUNNING.replace("running", "starting")
                                                        .replace("\"192.0.2.11:20000\"", "null")
                                        )
                        )
        );
        WORKER.stubFor(
                delete(INSTANCE_PATH)
                        .willReturn(
                                aResponse()
                                        .withStatus(202)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                RUNNING.replace("running", "stopping")
                                                        .replace("\"192.0.2.11:20000\"", "null")
                                        )
                        )
        );

        assertThat(registry.inferenceServerInstance(worker, INSTANCE_ID))
                .hasValueSatisfying(
                        inferenceServer -> assertThat(inferenceServer.address()).hasToString("192.0.2.11:20000")
                );
        assertThat(
                registry.startInferenceServerInstance(
                        worker,
                        INSTANCE_ID,
                        new InferenceServerStartRequest(
                                MAIN,
                                new WorkerModelName("qwen3-8b"),
                                32768,
                                Share.WHOLE,
                                List.of()
                        )
                )
                        .state()
        )
                .isEqualTo(STARTING);
        registry.stopInferenceServerInstance(worker, INSTANCE_ID);
    }

    @Test
    void anInferenceServerTheWorkerDoesntRunIsNoneAndStoppingItChangesNothing() {
        WORKER.stubFor(
                get(INSTANCE_PATH)
                        .willReturn(
                                aResponse()
                                        .withStatus(404)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(UNKNOWN)
                        )
        );
        WORKER.stubFor(
                delete(INSTANCE_PATH)
                        .willReturn(
                                aResponse()
                                        .withStatus(404)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(UNKNOWN)
                        )
        );

        assertThat(registry.inferenceServerInstance(worker, INSTANCE_ID)).isEmpty();
        registry.stopInferenceServerInstance(worker, INSTANCE_ID);
    }

    @Test
    void aWorkerThatFailsIsUnavailable() {
        WORKER.stubFor(
                get("/instances")
                        .willReturn(
                                aResponse()
                                        .withStatus(500)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"error\": {\"message\": \"Internal server error\", \"type\": \"server_error\", \"code\": null, \"param\": null}}"
                                        )
                        )
        );

        assertThatThrownBy(() -> registry.inferenceServerInstances(worker))
                .isInstanceOf(WorkerUnavailableException.class)
                .hasMessageStartingWith("Worker board-1 is unavailable: Worker program error 500");
    }

    /** A worker that can't be reached may answer later: a start is the one call asked again then (#410). */
    @Test
    void aWorkerThatCantBeReachedIsUnreachable() {
        final var unreachableWorker = new Worker(
                worker.id(),
                worker.name(),
                URI.create("http://127.0.0.1:1"),
                worker.keyFile(),
                worker.memoryBytes(),
                worker.state(),
                worker.inferenceKeyFiles()
        );

        assertThatThrownBy(() -> registry.inferenceServerInstances(unreachableWorker))
                .isInstanceOf(WorkerUnreachableException.class)
                .hasMessageStartingWith("Worker board-1 is unavailable: Worker program at http://127.0.0.1:1 unreachable");
    }

    /** A worker that refuses DECK's key won't take it if asked again (#410). */
    @Test
    void aWorkerThatRefusesTheKeyRefusedIt() {
        WORKER.stubFor(get("/instances").willReturn(aResponse().withStatus(401)
                .withHeader("Content-Type", "application/json")
                .withHeader("WWW-Authenticate", "Bearer")
                .withBody("{\"error\": {\"message\": \"Missing or invalid worker key\", \"type\": \"authentication_error\", \"code\": null, \"param\": null}}")));

        assertThatThrownBy(() -> registry.inferenceServerInstances(worker))
                .isInstanceOf(WorkerKeyRefusedException.class)
                .hasMessage("Worker board-1 is unavailable: it refused DECK's key");
    }

    /** A start the worker rejects as invalid is refused, with the worker's reason; the same start would fail again (#410). */
    @Test
    void aStartTheWorkerRejectsIsRefusedWithItsReason() {
        WORKER.stubFor(put(INSTANCE_PATH).willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"error\": {\"message\": \"Model qwen3-8b takes at most 16384 tokens of context, not 32768\", \"type\": \"invalid_request_error\", \"code\": null, \"param\": \"contextWindow\"}}")));

        assertThatThrownBy(() -> registry.startInferenceServerInstance(
                worker,
                INSTANCE_ID,
                new InferenceServerStartRequest(MAIN, new WorkerModelName("qwen3-8b"), 32768, Share.WHOLE, List.of())
        ))
                .isInstanceOf(InferenceServerStartRefusedException.class)
                .hasMessage("Worker board-1 is unavailable: it refused the start: "
                        + "Model qwen3-8b takes at most 16384 tokens of context, not 32768")
                .extracting(exception -> ((InferenceServerStartRefusedException) exception).reason())
                .isEqualTo("Model qwen3-8b takes at most 16384 tokens of context, not 32768");
    }

    /**
     * D429: a worker that rejects a split's part because its link is down hasn't refused it either. The rejection ends
     * once the link is up, so it's an exception of its own, with the worker's reason.
     */
    @Test
    void aSplitPartWhileTheLinkIsDownIsntARefusal() {
        WORKER.stubFor(put(INSTANCE_PATH).willReturn(aResponse().withStatus(409)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"error": {
                         "message": "link address 10.0.0.1 is on no interface that is up",
                         "type": "invalid_request_error", "code": "link_down", "param": null}}""")));

        assertThatThrownBy(() -> registry.startInferenceServerInstance(
                worker,
                INSTANCE_ID,
                new InferenceServerStartRequest(
                        HELPER,
                        new WorkerModelName("qwen4-35b-a3b"),
                        null,
                        new Share(0.45),
                        List.of()
                )
        ))
                .isExactlyInstanceOf(LinkDownException.class)
                .extracting(exception -> ((LinkDownException) exception).reason())
                .isEqualTo("link address 10.0.0.1 is on no interface that is up");
    }

    /**
     * A main start the worker rejects because the model's files aren't on its disk isn't a refusal (#460): a copy of the
     * files lifts it, so it's an exception of its own, with the worker's reason.
     */
    @Test
    void aMainStartWithoutTheModelsFilesIsntARefusal() {
        WORKER.stubFor(put(INSTANCE_PATH).willReturn(aResponse().withStatus(409)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"error": {"message": "Model qwen4-35b-a3b's file isn't on this worker: /models/qwen4.gguf is missing",
                         "type": "invalid_request_error", "code": "model_files_missing", "param": "model"}}""")));

        assertThatThrownBy(() -> registry.startInferenceServerInstance(
                worker,
                INSTANCE_ID,
                new InferenceServerStartRequest(
                        MAIN,
                        new WorkerModelName("qwen4-35b-a3b"),
                        32768,
                        Share.WHOLE,
                        List.of()
                )
        ))
                .isExactlyInstanceOf(ModelFilesMissingException.class)
                .extracting(exception -> ((ModelFilesMissingException) exception).reason())
                .isEqualTo(
                        "Model qwen4-35b-a3b's file isn't on this worker: /models/qwen4.gguf is missing"
                );
    }

    /**
     * A worker's reading is what its status reports, from one answer. That's the GPU memory no instance uses (D408),
     * the engines it runs (D421), and its configuration's revision (D426).
     */
    @Test
    void aWorkersReadingIsWhatItsStatusReports() {
        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": 15728640000, "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": ["llama_cpp"], "configurationRevision": "3f9c2a7b1d04"}""")));

        assertThat(registry.reading(worker)).isEqualTo(new WorkerReading(
                new FreeMemoryBytes(15728640000L),
                Set.of(LLAMA_CPP),
                new ConfigurationRevision("3f9c2a7b1d04"),
                UP
        ));
        WORKER.verify(1, getRequestedFor(urlEqualTo("/status")));
    }

    /** A worker's models are what its program reports: the configured ones, and those whose files it has (#460). */
    @Test
    void aWorkersModelsAreWhatItsProgramReports() {
        WORKER.stubFor(get("/models").willReturn(okJson("""
                {"models": [{"name": "qwen4-35b-a3b", "fileState": "present"}]}""")));

        assertThat(registry.modelFiles(worker))
                .isEqualTo(new WorkerModelFiles(Map.of(
                        new WorkerModelName("qwen4-35b-a3b"),
                        ModelFileState.PRESENT
                )));
    }

    @Test
    void aWorkerWithoutAListOfModelsIsUnavailable() {
        WORKER.stubFor(get("/models").willReturn(unknownPath("/models")));

        assertThatThrownBy(() -> registry.modelFiles(worker))
                .isInstanceOf(WorkerUnavailableException.class)
                .hasMessage("Worker board-1 is unavailable: its program answered 404 Not Found: Unknown path: /models");
    }

    @Test
    void aWorkerWithoutAStatusIsUnavailable() {
        WORKER.stubFor(get("/status").willReturn(unknownPath("/status")));

        assertThatThrownBy(() -> registry.reading(worker))
                .isInstanceOf(WorkerUnavailableException.class)
                .hasMessage("Worker board-1 is unavailable: its program answered 404 Not Found: Unknown path: /status");
    }

    @Test
    void aWorkerWithoutAListIsUnavailable() {
        WORKER.stubFor(get("/instances").willReturn(unknownPath("/instances")));

        assertThatThrownBy(() -> registry.inferenceServerInstances(worker))
                .isInstanceOf(WorkerUnavailableException.class)
                .hasMessage("Worker board-1 is unavailable: its program answered 404 Not Found: Unknown path: /instances");
    }

    /**
     * A start answered with a 404, which worker.yaml never gives a start, leaves the worker unavailable: another program
     * answers at its address. Its answer, not worker.yaml's error body, is the reason as it came.
     */
    @Test
    void aStartAnsweredWithNotFoundLeavesTheWorkerUnavailable() {
        WORKER.stubFor(put(INSTANCE_PATH).willReturn(aResponse().withStatus(404).withBody("Not Found")));

        assertThatThrownBy(() -> registry.startInferenceServerInstance(
                worker,
                INSTANCE_ID,
                new InferenceServerStartRequest(MAIN, new WorkerModelName("qwen3-8b"), 32768, Share.WHOLE, List.of())
        ))
                .isExactlyInstanceOf(WorkerUnavailableException.class)
                .hasMessage("Worker board-1 is unavailable: its program answered 404 Not Found: Not Found");
    }

    @Test
    void aWorkerWhoseKeyFileIsMissingOrEmptyIsUnavailable() throws IOException {
        Files.delete(directory.resolve("board-1.key"));
        assertThatThrownBy(() -> registry.inferenceServerInstances(worker))
                .isInstanceOf(WorkerUnavailableException.class)
                .hasMessageContaining("can't be read");

        Files.writeString(directory.resolve("board-1.key"), "  \n");
        assertThatThrownBy(() -> registry.inferenceServerInstances(worker))
                .isInstanceOf(WorkerUnavailableException.class)
                .hasMessageContaining("is empty")
                .hasNoCause();
    }

    /**
     * A key that a header can't carry, here over two lines, leaves the worker unavailable before any call. The message
     * names only the file, and the exception has no cause that could hold the key (#599).
     */
    @Test
    void aWorkerWhoseKeyAHeaderCantCarryIsUnavailable() throws IOException {
        final var keyFile = directory.resolve("board-1.key");
        Files.writeString(keyFile, "the-first-line-of-the-key\nthe-second-line-of-the-key\n");

        assertThatThrownBy(() -> registry.inferenceServerInstances(worker))
                .isExactlyInstanceOf(WorkerUnavailableException.class)
                .hasMessage(
                        "Worker board-1 is unavailable: its key file %s holds a character outside visible ASCII, %s"
                                .formatted(keyFile, "from ! to ~")
                )
                .hasNoCause();
        assertThat(WORKER.getAllServeEvents()).isEmpty();
    }

    /** A worker program's answer at a path it has no endpoint for, in worker.yaml's error body. */
    private static ResponseDefinitionBuilder unknownPath(final String path) {
        return aResponse()
                .withStatus(404)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"error": {"message": "Unknown path: %s", "type": "not_found", "code": null, "param": null}}"""
                        .formatted(path));
    }
}
