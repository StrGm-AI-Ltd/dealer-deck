package com.strgmai.deck.local.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static com.strgmai.worker.api.model.InstanceState.FAILED;
import static com.strgmai.worker.api.model.InstanceState.STOPPING;
import static com.strgmai.worker.api.model.LinkState.DOWN;
import static com.strgmai.worker.api.model.LinkState.UP;
import static java.lang.System.nanoTime;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.strgmai.api.contract.ApiContract;
import com.strgmai.deck.local.client.config.WorkerEndpoint;
import com.strgmai.deck.local.client.config.WorkerTimeouts;
import com.strgmai.deck.local.client.exception.WorkerConnectionException;
import com.strgmai.deck.local.client.exception.WorkerContractException;
import com.strgmai.deck.local.client.exception.WorkerKeyRejectedException;
import com.strgmai.deck.local.client.exception.WorkerRequestRejectedException;
import com.strgmai.deck.local.client.exception.InferenceServerConflictException;
import com.strgmai.deck.local.client.exception.WorkerResourceNotFoundException;
import com.strgmai.deck.local.client.exception.WorkerResponseException;
import com.strgmai.deck.local.model.InferenceServer;
import com.strgmai.deck.local.model.HelperServer;
import com.strgmai.deck.local.model.InferenceServerStartRequest;
import com.strgmai.deck.local.client.model.WorkerResources;
import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.types.ConfigurationRevision;
import com.strgmai.types.FreeMemoryBytes;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.IpAddress;
import com.strgmai.types.Share;
import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.InstanceState;
import com.strgmai.worker.api.model.ModelFileState;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/** DECK's client of a worker's program, against a stand-in that answers as worker.yaml says, checked against the document. */
@Tag("concurrency")
class WorkerClientTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final WorkerTimeouts TIMEOUTS = new WorkerTimeouts(TIMEOUT, TIMEOUT);
    private static final Duration SHORT = Duration.ofMillis(300);
    private static final int SLOW_ANSWER_MILLIS = 8000;
    /** An address in a range no network routes (RFC 5737's TEST-NET-1), so a connection to it is never accepted. */
    private static final String UNROUTABLE_URL = "http://192.0.2.1:80";
    /** A port nothing listens on, so a connection to it is refused at once. */
    private static final String CLOSED_PORT_URL = "http://127.0.0.1:1";
    private static final String WORKER_KEY = "the-worker-key";
    private static final ModelInstanceId INSTANCE_ID = new ModelInstanceId(
            UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10")
    );
    private static final String INSTANCE_PATH = "/instances/" + INSTANCE_ID;
    private static final WorkerModelName QWEN = new WorkerModelName("qwen4-35b-a3b");
    private static final Instant CREATED_AT = Instant.ofEpochMilli(1796774400000L);
    private static final String STARTING = """
            {"id": "019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10", "role": "main", "model": "qwen4-35b-a3b", "share": 0.55, "state": "starting",
             "address": null, "failure": null, "createdAtMs": 1796774400000}""";
    private static final String RUNNING = """
            {"id": "019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10", "role": "main", "model": "qwen4-35b-a3b", "share": 0.55, "state": "running",
             "address": "192.0.2.11:8100", "failure": null, "createdAtMs": 1796774400000}""";

    @RegisterExtension
    static final WireMockExtension WORKER = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    private final WorkerClient workerClient = new WorkerClient(
            new WorkerEndpoint(WORKER.baseUrl(), WORKER_KEY),
            TIMEOUTS
    );
    /** A test that stubs a response the document doesn't allow, on purpose, to see how the client copes, turns this off. */
    private boolean responsesFollowTheContract = true;

    @AfterEach
    void everyRequestAndResponseFollowsTheContract() {
        WORKER.getAllServeEvents().forEach(served -> {
            final var request = served.getRequest();
            final var headers = new LinkedHashMap<String, String>();
            request.getHeaders()
                    .all()
                    .forEach(header -> headers.put(header.key(), header.firstValue()));
            final var body = request.getBodyAsString();
            ApiContract.WORKER.assertRequest(
                    request.getMethod().getName(),
                    request.getUrl(),
                    headers,
                    body.isEmpty() ? null : body
            );
            if (!responsesFollowTheContract) {
                return;
            }
            final var response = served.getResponse();
            final var contentType = response.getHeaders().getContentTypeHeader();
            final var responseBody = response.getBodyAsString();
            ApiContract.WORKER.assertResponse(
                    request.getMethod().getName(),
                    request.getUrl(),
                    response.getStatus(),
                    contentType.isPresent() ? contentType.mimeTypePart() : null,
                    responseBody.isEmpty() ? null : responseBody
            );
        });
    }

    @Test
    void theResourcesAreReadWithTheWorkersKey() {
        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": 15728640000, "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000, "state": "up"},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": ["llama_cpp"], "configurationRevision": "3f9c2a7b1d04"}""")));

        assertThat(workerClient.workerResources())
                .isEqualTo(
                        new WorkerResources(
                                16294871040L,
                                new FreeMemoryBytes(15728640000L),
                                448000000000L,
                                14.0,
                                new IpAddress("10.0.0.1"),
                                662500000L,
                                UP,
                                1500000000L,
                                Set.of(LLAMA_CPP),
                                new ConfigurationRevision("3f9c2a7b1d04")
                        )
                );
        WORKER.verify(
                getRequestedFor(urlEqualTo("/status"))
                        .withHeader("Authorization", equalTo("Bearer " + WORKER_KEY))
        );
    }

    /** An engine this DECK doesn't know, such as a later worker's, is left out, not a broken answer (D421). */
    @Test
    void anEngineThisDeckDoesntKnowIsLeftOut() {
        responsesFollowTheContract = false;
        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": 15728640000, "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": ["quarkstar", "llama_cpp"]}""")));

        assertThat(workerClient.workerResources().engines()).containsExactly(LLAMA_CPP);
    }

    /**
     * A worker from before worker.yaml 0.4.0 doesn't report its engines, and reads as running none: DECK uses none of its
     * engines until it's upgraded, though its status, free memory and all, stays readable (D421).
     */
    @Test
    void aWorkerThatDoesntReportItsEnginesRunsNone() {
        responsesFollowTheContract = false;
        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": 15728640000, "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000},
                 "storage": {"readBytesPerSecond": 1500000000}}""")));

        final var resources = workerClient.workerResources();
        assertThat(resources.engines()).isEmpty();
        assertThat(resources.freeMemory()).isEqualTo(new FreeMemoryBytes(15728640000L));
    }

    /** D429: a worker whose link is down says so, and its link reads as down. */
    @Test
    void aLinkThatIsDownReadsAsDown() {
        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": 15728640000,
                         "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000, "state": "down"},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": ["llama_cpp"], "configurationRevision": "3f9c2a7b1d04"}""")));

        assertThat(workerClient.workerResources().linkState()).isEqualTo(DOWN);
    }

    /** A worker before worker.yaml 0.6.0 doesn't report its link's state. Its link reads as up, as before (D429). */
    @Test
    void aWorkerBefore060ReadsAsALinkThatIsUp() {
        responsesFollowTheContract = false;
        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": 15728640000,
                         "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": ["llama_cpp"], "configurationRevision": "3f9c2a7b1d04"}""")));

        assertThat(workerClient.workerResources().linkState()).isEqualTo(UP);
    }

    /** A link state that this DECK doesn't know, which a newer worker may add, reads as down (D429). */
    @Test
    void aLinkStateThisDeckDoesntKnowReadsAsDown() {
        responsesFollowTheContract = false;
        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": 15728640000,
                         "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000,
                          "state": "flapping"},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": ["llama_cpp"], "configurationRevision": "3f9c2a7b1d04"}""")));

        assertThat(workerClient.workerResources().linkState()).isEqualTo(DOWN);
    }

    /**
     * A worker before worker.yaml 0.5.0 reports no configuration revision, though 0.5.0 requires one. It reads as
     * having none (D426). A revision with other characters is an answer outside worker.yaml.
     */
    @Test
    void aWorkerBefore050HasNoRevisionAndAnyOtherFormBreaksTheContract() {
        responsesFollowTheContract = false;
        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": 15728640000,
                         "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": ["llama_cpp"]}""")));
        assertThat(workerClient.workerResources().configurationRevision()).isNull();

        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": 15728640000,
                         "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": ["llama_cpp"], "configurationRevision": "not a revision"}""")));
        assertThatThrownBy(() -> workerClient.workerResources())
                .isExactlyInstanceOf(WorkerContractException.class);
    }

    /**
     * A value outside worker.yaml that isn't a string is skipped whole: neither an object's fields nor an array's items are
     * read as engines or file states.
     */
    @Test
    void aValueThatIsntAStringIsSkippedWhole() {
        responsesFollowTheContract = false;
        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": 15728640000, "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": [{"engine": "llama_cpp"}, ["llama_cpp"]]}""")));
        WORKER.stubFor(get("/models").willReturn(okJson("""
                {"models": [{"name": "qwen4-35b-a3b", "fileState": {"state": "present"}}]}""")));

        assertThat(workerClient.workerResources().engines()).isEmpty();
        assertThat(workerClient.workerModelFiles())
                .isEqualTo(new WorkerModelFiles(Map.of(new WorkerModelName("qwen4-35b-a3b"), ModelFileState.MISSING)));
    }

    /** The models the worker's configuration has, and those whose files are present on its disk, read with its key. */
    @Test
    void theModelsAndTheirFilesAreReadWithTheWorkersKey() {
        WORKER.stubFor(get("/models").willReturn(okJson("""
                {"models": [{"name": "qwen3.6-35b-a3b", "fileState": "present"}, {"name": "qwen4-35b-a3b", "fileState": "missing"}]}""")));

        assertThat(workerClient.workerModelFiles()).isEqualTo(new WorkerModelFiles(Map.of(
                new WorkerModelName("qwen3.6-35b-a3b"), ModelFileState.PRESENT,
                new WorkerModelName("qwen4-35b-a3b"), ModelFileState.MISSING
        )));
        WORKER.verify(
                getRequestedFor(urlEqualTo("/models"))
                        .withHeader("Authorization", equalTo("Bearer " + WORKER_KEY))
        );
    }

    /** A file state this DECK doesn't know, such as a later worker's copy under way, reads as missing, not as a broken answer. */
    @Test
    void aFileStateThisDeckDoesntKnowReadsAsMissing() {
        responsesFollowTheContract = false;
        WORKER.stubFor(get("/models").willReturn(okJson("""
                {"models": [{"name": "qwen4-35b-a3b", "fileState": "copying"}]}""")));

        assertThat(workerClient.workerModelFiles())
                .isEqualTo(new WorkerModelFiles(Map.of(
                        new WorkerModelName("qwen4-35b-a3b"),
                        ModelFileState.MISSING
                )));
    }

    /** A model's required field left out is an answer outside worker.yaml, not a raw error. */
    @Test
    void aModelWithoutItsFileStateBreaksTheContract() {
        responsesFollowTheContract = false;
        WORKER.stubFor(get("/models").willReturn(okJson("""
                {"models": [{"name": "qwen4-35b-a3b"}]}""")));

        assertThatThrownBy(() -> workerClient.workerModelFiles())
                .isExactlyInstanceOf(WorkerContractException.class)
                .rootCause()
                .hasMessage(
                        "The worker's answer has no fileState for a model, which worker.yaml requires"
                );
    }

    /** A status or an instance with a required field left out is an answer outside worker.yaml, not a raw error. */
    @Test
    void aStatusOrAnInstanceWithoutARequiredFieldBreaksTheContract() {
        responsesFollowTheContract = false;
        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"link": {"address": "10.0.0.1", "bytesPerSecond": 662500000},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": ["llama_cpp"]}""")));
        WORKER.stubFor(get("/instances").willReturn(okJson("""
                {"instances": [{"id": "019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10", "role": "main", "model": "qwen4-35b-a3b",
                 "share": 0.55, "state": "running", "address": null, "failure": null}]}""")));

        assertThatThrownBy(() -> workerClient.workerResources())
                .isExactlyInstanceOf(WorkerContractException.class)
                .rootCause()
                .hasMessage("The worker's answer has no gpu, which worker.yaml requires");
        assertThatThrownBy(() -> workerClient.inferenceServerInstances())
                .isExactlyInstanceOf(WorkerContractException.class)
                .rootCause()
                .hasMessage(
                        "The worker's answer has no createdAtMs for an instance, which worker.yaml requires"
                );
    }

    @Test
    void theInferenceServersAreListed() {
        WORKER.stubFor(get("/instances").willReturn(okJson("{\"instances\": [" + RUNNING + "]}")));

        assertThat(workerClient.inferenceServerInstances())
                .containsExactly(
                        new InferenceServer(
                                INSTANCE_ID,
                                MAIN,
                                QWEN,
                                new Share(0.55),
                                InstanceState.RUNNING,
                                new InferenceServerAddress("192.0.2.11:8100"),
                                null,
                                CREATED_AT
                        )
                );
    }

    @Test
    void aFailedInferenceServerSaysWhy() {
        WORKER.stubFor(get(INSTANCE_PATH).willReturn(okJson("""
                {"id": "019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10", "role": "main", "model": "qwen4-35b-a3b", "share": 0.55, "state": "failed",
                 "address": null, "failure": "The inference server stopped with exit code 137", "createdAtMs": 1796774400000}""")));

        assertThat(workerClient.inferenceServerInstance(INSTANCE_ID))
                .extracting(InferenceServer::state, InferenceServer::address, InferenceServer::failure)
                .containsExactly(FAILED, null, "The inference server stopped with exit code 137");
    }

    @Test
    void anInferenceServerTheWorkerDoesntRunIsUnknown() {
        WORKER.stubFor(get(INSTANCE_PATH).willReturn(error(404,
                "{\"error\": {\"message\": \"Unknown instance: " + INSTANCE_ID + "\", \"type\": \"not_found\", \"code\": null, \"param\": null}}")));

        assertThatThrownBy(() -> workerClient.inferenceServerInstance(INSTANCE_ID))
                .isInstanceOf(WorkerResourceNotFoundException.class)
                .extracting(
                        exception -> ((WorkerResponseException) exception).status(),
                        exception -> ((WorkerResourceNotFoundException) exception).reason()
                )
                .containsExactly(404, "Unknown instance: " + INSTANCE_ID);
    }

    @Test
    void aSplitModelsMainPartStartsWithItsHelpers() {
        WORKER.stubFor(
                put(INSTANCE_PATH)
                        .willReturn(
                                aResponse()
                                        .withStatus(201)
                                        .withHeader("Content-Type", "application/json")
                                        .withHeader("Location", INSTANCE_PATH)
                                        .withBody(STARTING)
                        )
        );

        final var inferenceServer = workerClient.startInferenceServerInstance(
                INSTANCE_ID,
                new InferenceServerStartRequest(
                        MAIN,
                        QWEN,
                        65536,
                        new Share(0.55),
                        List.of(
                                new HelperServer(
                                        new InferenceServerAddress("10.0.0.2:50052"),
                                        new Share(0.45)
                                )
                        )
                )
        );

        assertThat(inferenceServer.state()).isEqualTo(InstanceState.STARTING);
        WORKER.verify(putRequestedFor(urlEqualTo(INSTANCE_PATH)).withRequestBody(equalToJson("""
                {"role": "main", "model": "qwen4-35b-a3b", "contextWindow": 65536, "share": 0.55,
                 "helpers": [{"address": "10.0.0.2:50052", "share": 0.45}]}""")));
    }

    @Test
    void aHelperStartsWithoutAContextWindowOrHelpers() {
        WORKER.stubFor(
                put(INSTANCE_PATH)
                        .willReturn(
                                aResponse()
                                        .withStatus(201)
                                        .withHeader("Content-Type", "application/json")
                                        .withHeader("Location", INSTANCE_PATH)
                                        .withBody(
                                                STARTING.replace("\"main\"", "\"helper\"")
                                                        .replace("0.55", "0.45")
                                        )
                        )
        );

        final var inferenceServer = workerClient.startInferenceServerInstance(
                INSTANCE_ID,
                new InferenceServerStartRequest(HELPER, QWEN, null, new Share(0.45), List.of())
        );

        assertThat(inferenceServer.role()).isEqualTo(HELPER);
        WORKER.verify(putRequestedFor(urlEqualTo(INSTANCE_PATH)).withRequestBody(equalToJson("""
                {"role": "helper", "model": "qwen4-35b-a3b", "share": 0.45}""")));
    }

    @Test
    void anInferenceServerStartedTheSameWayIsReturnedUnchanged() {
        WORKER.stubFor(put(INSTANCE_PATH).willReturn(okJson(RUNNING)));

        assertThat(
                workerClient.startInferenceServerInstance(
                        INSTANCE_ID,
                        new InferenceServerStartRequest(
                                MAIN,
                                QWEN,
                                65536,
                                new Share(0.55),
                                List.of()
                        )
                )
                        .state()
        )
                .isEqualTo(InstanceState.RUNNING);
    }

    @Test
    void anInferenceServerStartedDifferentlyIsAConflict() {
        WORKER.stubFor(
                put(INSTANCE_PATH)
                        .willReturn(
                                error(
                                        409,
                                        "{\"error\": {\"message\": \"Instance " + INSTANCE_ID + " was started differently\", \"type\": \"instance_conflict\", \"code\": null, \"param\": null}}"
                                )
                        )
        );

        assertThatThrownBy(
                () -> workerClient.startInferenceServerInstance(INSTANCE_ID, new InferenceServerStartRequest(MAIN, QWEN, 65536, Share.WHOLE, List.of()))
        )
                .isInstanceOf(InferenceServerConflictException.class)
                .extracting(exception -> ((WorkerResponseException) exception).body())
                .asString()
                .contains("instance_conflict");
    }

    @Test
    void anInferenceServerIsStopped() {
        WORKER.stubFor(
                delete(INSTANCE_PATH)
                        .willReturn(
                                aResponse()
                                        .withStatus(202)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(STARTING.replace("starting", "stopping"))
                        )
        );

        assertThat(workerClient.stopInferenceServerInstance(INSTANCE_ID).state())
                .isEqualTo(STOPPING);
    }

    @Test
    void stoppingAnInferenceServerTheWorkerDoesntRunIsUnknown() {
        WORKER.stubFor(delete(INSTANCE_PATH).willReturn(error(404,
                "{\"error\": {\"message\": \"Unknown instance: " + INSTANCE_ID + "\", \"type\": \"not_found\", \"code\": null, \"param\": null}}")));

        assertThatThrownBy(() -> workerClient.stopInferenceServerInstance(INSTANCE_ID))
                .isInstanceOf(WorkerResourceNotFoundException.class);
    }

    @Test
    void aRefusedKeyIsAResponseErrorWithItsStatus() {
        WORKER.stubFor(get("/instances").willReturn(error(401,
                "{\"error\": {\"message\": \"Missing or invalid worker key\", \"type\": \"authentication_error\", \"code\": null, \"param\": null}}")
                .withHeader("WWW-Authenticate", "Bearer")));

        assertThatThrownBy(workerClient::inferenceServerInstances)
                .isExactlyInstanceOf(WorkerKeyRejectedException.class)
                .hasMessage("Worker program error 401");
    }

    /** A rejection whose error body names no message gives its body as the reason: what the worker said is never lost. */
    @Test
    void aRejectionWithoutAMessageGivesItsBodyAsTheReason() {
        responsesFollowTheContract = false;
        final var blankMessage = "{\"error\": {\"message\": \" \", \"type\": \"invalid_request_error\", \"code\": null, \"param\": null}}";
        WORKER.stubFor(put(INSTANCE_PATH).willReturn(error(400, blankMessage)));

        assertThatThrownBy(
                () -> workerClient.startInferenceServerInstance(INSTANCE_ID, new InferenceServerStartRequest(MAIN, QWEN, 65536, Share.WHOLE, List.of()))
        )
                .isExactlyInstanceOf(WorkerRequestRejectedException.class)
                .extracting(exception -> ((WorkerRequestRejectedException) exception).reason())
                .isEqualTo(blankMessage);
    }

    /** A rejection whose body isn't JSON, as a proxy in the way might send, gives that body as the reason. */
    @Test
    void aRejectionWhoseBodyIsntJsonGivesItsBodyAsTheReason() {
        responsesFollowTheContract = false;
        WORKER.stubFor(put(INSTANCE_PATH).willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "text/plain")
                .withBody("Bad Request")));

        assertThatThrownBy(
                () -> workerClient.startInferenceServerInstance(INSTANCE_ID, new InferenceServerStartRequest(MAIN, QWEN, 65536, Share.WHOLE, List.of()))
        )
                .isExactlyInstanceOf(WorkerRequestRejectedException.class)
                .extracting(exception -> ((WorkerRequestRejectedException) exception).reason())
                .isEqualTo("Bad Request");
    }

    /** A start the worker rejects as invalid says why, in the words of its error body (#410). */
    @Test
    void aStartTheWorkerRejectsSaysWhy() {
        WORKER.stubFor(put(INSTANCE_PATH).willReturn(error(400,
                "{\"error\": {\"message\": \"Unknown model: qwen3-8b\", \"type\": \"invalid_request_error\", \"code\": null, \"param\": \"model\"}}")));

        assertThatThrownBy(
                () -> workerClient.startInferenceServerInstance(INSTANCE_ID, new InferenceServerStartRequest(MAIN, QWEN, 65536, Share.WHOLE, List.of()))
        )
                .isExactlyInstanceOf(WorkerRequestRejectedException.class)
                .extracting(exception -> ((WorkerRequestRejectedException) exception).reason())
                .isEqualTo("Unknown model: qwen3-8b");
    }

    /** A full board has no free memory, which is still an answer; less than none is outside worker.yaml (#435's review). */
    @Test
    void aFullBoardHasNoFreeMemoryAndLessThanNoneIsOutsideTheContract() {
        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": 0, "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": ["llama_cpp"]}""")));
        assertThat(workerClient.workerResources().freeMemory()).isEqualTo(new FreeMemoryBytes(0L));

        responsesFollowTheContract = false;
        WORKER.stubFor(get("/status").willReturn(okJson("""
                {"gpu": {"memoryBytes": 16294871040, "freeMemoryBytes": -1, "memoryBandwidthBytesPerSecond": 448000000000, "fp16Teraflops": 14.0},
                 "link": {"address": "10.0.0.1", "bytesPerSecond": 662500000},
                 "storage": {"readBytesPerSecond": 1500000000},
                 "engines": ["llama_cpp"]}""")));
        assertThatThrownBy(workerClient::workerResources)
                .isInstanceOf(WorkerContractException.class);
    }

    @Test
    void aWorkerThatCantBeReachedIsAConnectionFailure() {
        final var nowhere = new WorkerClient(
                new WorkerEndpoint(CLOSED_PORT_URL, WORKER_KEY),
                TIMEOUTS
        );

        assertThatThrownBy(nowhere::workerResources)
                .isInstanceOf(WorkerConnectionException.class)
                .hasMessage("Worker program at " + CLOSED_PORT_URL + " unreachable, or it didn't answer in time");
    }

    /** A worker that doesn't answer in time is as good as unreachable: DECK isn't held up. */
    @Test
    void aWorkerThatDoesntAnswerInTimeFails() {
        WORKER.stubFor(
                get("/instances")
                        .willReturn(
                                okJson("{\"instances\": []}").withFixedDelay(SLOW_ANSWER_MILLIS)
                        )
        );
        final var impatient = new WorkerClient(
                new WorkerEndpoint(WORKER.baseUrl(), WORKER_KEY),
                new WorkerTimeouts(TIMEOUT, SHORT)
        );

        assertThatThrownBy(impatient::inferenceServerInstances)
                .isInstanceOf(WorkerConnectionException.class);
    }

    /** Connecting to an address nothing answers on gives up after the connect timeout. */
    @Test
    void aWorkerThatDoesntAcceptTheConnectionInTimeFails() {
        // a first call loads the HTTP stack and warms up WireMock, so the time measured is only the connection attempt's
        WORKER.stubFor(get("/instances").willReturn(okJson("{\"instances\": []}")));
        workerClient.inferenceServerInstances();
        final var nowhere = new WorkerClient(
                new WorkerEndpoint(UNROUTABLE_URL, WORKER_KEY),
                new WorkerTimeouts(SHORT, TIMEOUT)
        );
        final var started = nanoTime();

        assertThatThrownBy(nowhere::inferenceServerInstances)
                .isInstanceOf(WorkerConnectionException.class);
        assertThat(Duration.ofNanos(nanoTime() - started)).isLessThan(TIMEOUT);
    }

    @Test
    void anAnswerWithoutABodyIsOutsideTheContract() {
        responsesFollowTheContract = false;
        WORKER.stubFor(
                get(INSTANCE_PATH)
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                        )
        );

        assertThatThrownBy(() -> workerClient.inferenceServerInstance(INSTANCE_ID))
                .isInstanceOf(WorkerContractException.class)
                .hasMessage("Worker program at " + WORKER.baseUrl() + " answered outside its contract: no body");
    }

    @Test
    void anAnswerThatDoesntParseIsOutsideTheContract() {
        responsesFollowTheContract = false;
        WORKER.stubFor(get("/instances").willReturn(okJson("{\"instances\": [")));

        assertThatThrownBy(workerClient::inferenceServerInstances)
                .isInstanceOf(WorkerContractException.class);
    }

    /** A state a newer worker adds, which this client doesn't know, is outside the contract it was built for. */
    @Test
    void anUnknownStateIsOutsideTheContract() {
        responsesFollowTheContract = false;
        WORKER.stubFor(
                get(INSTANCE_PATH).willReturn(okJson(RUNNING.replace("\"running\"", "\"paused\"")))
        );

        assertThatThrownBy(() -> workerClient.inferenceServerInstance(INSTANCE_ID))
                .isInstanceOf(WorkerContractException.class);
    }

    @Test
    void aShareOutsideItsBoundsIsOutsideTheContract() {
        responsesFollowTheContract = false;
        WORKER.stubFor(get(INSTANCE_PATH).willReturn(okJson(RUNNING.replace("0.55", "1.5"))));

        assertThatThrownBy(() -> workerClient.inferenceServerInstance(INSTANCE_ID))
                .isInstanceOf(WorkerContractException.class)
                .rootCause()
                .hasMessage("A share must be above 0 and at most 1, not 1.5");
    }

    @Test
    void anEndpointNeverShowsItsKey() {
        assertThat(new WorkerEndpoint(WORKER.baseUrl(), WORKER_KEY)).hasToString(WORKER.baseUrl());
    }

    private static ResponseDefinitionBuilder error(final int status, final String body) {
        return aResponse()
                .withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody(body);
    }
}
