package com.strgmai.worker;

import static com.strgmai.worker.WorkerTestServer.WORKER_KEY;
import static com.strgmai.worker.WorkerTestServer.call;
import static com.strgmai.worker.WorkerTestServer.send;
import static com.strgmai.worker.api.model.LinkState.UP;
import static java.lang.Integer.parseInt;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.strgmai.api.contract.ApiContract;
import com.strgmai.util.AuthorizationHeaders;
import com.strgmai.worker.service.HostInterfaces;
import java.time.Duration;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;

/**
 * The whole worker, over HTTP, on fake llama.cpp servers. DECK starts, lists and stops inference servers with the
 * worker's key only. A model split across workers answers at one address. Every response is checked against
 * worker.yaml.
 */
@SpringBootTest(classes = WorkerApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(WorkerApiIntegrationTest.LinkThatIsUp.class)
@Tag("concurrency")
class WorkerApiIntegrationTest {
    private static final WorkerTestServer WORKER = new WorkerTestServer();
    private static final Duration WAIT = Duration.ofSeconds(15);
    private static final String SMALL_MODEL = "{\"role\": \"main\", \"model\": \"qwen3-8b\", \"contextWindow\": 32768}";

    @LocalServerPort
    private int port;

    /**
     * The fake servers listen on loopback, which the real check reads as down (D429). So the host's interfaces say that
     * the link is up, as a board's do once its link is up.
     */
    @TestConfiguration
    static class LinkThatIsUp {
        @Bean
        @Primary
        HostInterfaces hostInterfacesWithTheLinkUp() {
            return linkAddress -> UP;
        }
    }

    @DynamicPropertySource
    static void workerOnFakeServers(final DynamicPropertyRegistry registry) {
        WORKER.properties().forEach((name, value) -> registry.add(name, () -> value));
    }

    @AfterAll
    static void killTheFakeServers() {
        WORKER.killItsServers();
    }

    /** A helper's model name must match worker.yaml's pattern, since no configuration bounds it any more (D421). */
    @Test
    void aHelperWithAModelNameOutsideThePatternIsRefusedAndNothingIsRecorded() {
        final var path = instancePath(6);
        final var headers = Map.of(
                "Authorization",
                AuthorizationHeaders.forBoardKey(WORKER_KEY),
                "Content-Type",
                "application/json"
        );
        // outside worker.yaml on purpose, so sent without the contract check
        final var forgedLine = send(
                port,
                "PUT",
                path,
                headers,
                "{\"role\": \"helper\", \"model\": \"qwen3-8b\\nforged\", \"share\": 0.45}"
        );

        assertThat(forgedLine.status()).isEqualTo(400);
        assertThat(forgedLine.json().path("error").path("param").asString()).isEqualTo("model");
        assertThat(call(port, "GET", path, null).status()).isEqualTo(404);
    }

    private static String instancePath(final int number) {
        return String.format(
                Locale.ROOT,
                "/instances/019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d%02d",
                number
        );
    }

    private WorkerTestServer.Response awaitState(final String path, final String state) {
        return await()
                .atMost(WAIT)
                .until(
                        () -> call(port, "GET", path, null),
                        response -> response.json().path("state").asString().equals(state)
                );
    }

    private void awaitGone(final String path) {
        await().atMost(WAIT).until(() -> call(port, "GET", path, null).status() == 404);
    }

    private static int healthOf(final String address) {
        return send(
                parseInt(address.substring(address.indexOf(':') + 1)),
                "GET",
                "/health",
                Map.of(),
                null
        )
                .status();
    }

    @Test
    void theStatusIsTheWorkersAndTheDocumentNeedsNoKey() {
        final var status = call(port, "GET", "/status", null);
        assertThat(status.status()).isEqualTo(200);
        assertThat(status.json().path("link").path("address").asString()).isEqualTo("127.0.0.1");
        // the stand-in for the host's interfaces says that the link is up (D429)
        assertThat(status.json().path("link").path("state").asString()).isEqualTo("up");
        assertThat(status.json().path("engines").valueStream().map(JsonNode::asString))
                .containsExactly("llama_cpp");
        assertThat(status.json().path("configurationRevision").asString()).matches("[0-9a-f]{12}");

        assertThat(send(port, "GET", "/openapi/worker.yaml", Map.of(), null).status())
                .isEqualTo(200);
    }

    @Test
    void everyCallNeedsTheWorkersOwnKey() {
        final var withoutKey = send(port, "GET", "/instances", Map.of(), null);
        assertThat(withoutKey.status()).isEqualTo(401);
        assertThat(withoutKey.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
        assertThat(withoutKey.contentType()).startsWith("application/json");
        ApiContract.WORKER.assertResponse(
                "GET",
                "/instances",
                withoutKey.status(),
                withoutKey.contentType(),
                withoutKey.body()
        );

        final var otherKey = send(
                port,
                "GET",
                "/instances",
                Map.of("Authorization", AuthorizationHeaders.forBoardKey(WORKER_KEY + "-other")),
                null
        );
        assertThat(otherKey.status()).isEqualTo(401);
        assertThat(otherKey.json().path("error").path("type").asString())
                .isEqualTo("authentication_error");
    }

    /** Every operation in worker.yaml needs the worker's key, so one added later can't be left open by mistake. */
    @Test
    void everyDocumentedOperationNeedsTheWorkersKey() {
        assertThat(ApiContract.WORKER.operations()).isNotEmpty().allSatisfy(operation -> {
            final var path = operation.pathTemplate()
                    .replace("/instances/{instanceId}", instancePath(1));
            final var withoutKey = send(
                    port,
                    operation.method().name(),
                    path,
                    Map.of("Content-Type", "application/json"),
                    "{}"
            );
            assertThat(withoutKey.status()).as(operation.toString()).isEqualTo(401);
        });
    }

    /**
     * Only worker.yaml and the schemas that it refers to need no key. The key check itself refuses a path that is
     * disguised as a path under the documents' folder, as it refuses any other document. Neither {@code ..}, a path
     * parameter ({@code ;}) nor an encoded character carries a request past the key check.
     */
    @Test
    void onlyTheWorkersOwnDocumentsNeedNoKey() {
        final var sharedSchemas = send(port, "GET", "/openapi/common.yaml", Map.of(), null);
        assertThat(sharedSchemas.status()).isEqualTo(200);
        assertThat(List.of(
                "/openapi/..;/models",
                "/openapi/../models",
                "/openapi/%2e%2e/models",
                "/openapi/;/../models",
                "/openapi/worker.yaml;/../../models",
                "/openapi/dealer.yaml"
        )).allSatisfy(path -> {
            final var response = send(port, "GET", path, Map.of(), null);
            assertThat(response.status()).as(path).isEqualTo(401);
            assertThat(response.json().path("error").path("type").asString())
                    .as(path)
                    .isEqualTo("authentication_error");
        });
    }

    @Test
    void aModelStartsRunsAnswersAtItsAddressAndStops() {
        final var path = instancePath(1);
        final var started = call(port, "PUT", path, SMALL_MODEL);
        assertThat(started.status()).isEqualTo(201);
        assertThat(started.headers().firstValue("Location")).hasValue(path);

        final var running = awaitState(path, "running");
        final var address = running.json().path("address").asString();
        assertThat(address).startsWith("127.0.0.1:");
        assertThat(healthOf(address)).isEqualTo(200);
        assertThat(call(port, "PUT", path, SMALL_MODEL).status()).isEqualTo(200);
        final var conflict = call(port, "PUT", path, SMALL_MODEL.replace("32768", "16384"));
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.json().path("error").path("type").asString())
                .isEqualTo("instance_conflict");
        assertThat(call(port, "GET", "/instances", null).json().path("instances").valueStream()
                .map(instance -> instance.path("id").asString()))
                .contains(path.substring("/instances/".length()));

        final var stopping = call(port, "DELETE", path, null);
        assertThat(stopping.status()).isEqualTo(202);
        assertThat(stopping.json().path("state").asString()).isEqualTo("stopping");
        awaitGone(path);
    }

    /** #159: a model split across workers answers at one address: its main part's, which uses the helpers' memory. */
    @Test
    void aSplitModelsMainPartUsesItsHelperAndAnswersAtOneAddress() {
        final var helperPath = instancePath(2);
        final var mainPath = instancePath(3);
        call(
                port,
                "PUT",
                helperPath,
                "{\"role\": \"helper\", \"model\": \"qwen4-35b-a3b\", \"share\": 0.45}"
        );
        final var helperAddress = awaitState(helperPath, "running")
                .json()
                .path("address")
                .asString();
        assertThat(helperAddress).isEqualTo("127.0.0.1:" + WORKER.firstHelperPort());

        call(
                port,
                "PUT",
                mainPath,
                "{\"role\": \"main\", \"model\": \"qwen4-35b-a3b\", \"contextWindow\": 65536, \"share\": 0.55, " + "\"helpers\": [{\"address\": \"" + helperAddress + "\", \"share\": 0.45}]}"
        );
        final var mainAddress = awaitState(mainPath, "running").json().path("address").asString();

        assertThat(healthOf(mainAddress)).isEqualTo(200);
        final var mainPort = parseInt(mainAddress.substring(mainAddress.indexOf(':') + 1));
        assertThat(FakeLlamaCpp.arguments(WORKER.directory(), "llama-server", mainPort))
                .contains("--rpc " + helperAddress)
                .doesNotContain("--tensor-split")
                .doesNotContain("0.55");
        call(port, "DELETE", mainPath, null);
        call(port, "DELETE", helperPath, null);
        awaitGone(mainPath);
        awaitGone(helperPath);
    }

    @Test
    void aRequestTheWorkerCantAcceptIsA400ThatNamesItsField() {
        final var headers = Map.of(
                "Authorization",
                AuthorizationHeaders.forBoardKey(WORKER_KEY),
                "Content-Type",
                "application/json"
        );
        final var path = instancePath(4);
        assertThat(
                send(port, "GET", "/instances/not-a-uuid", headers, null)
                        .json()
                        .path("error")
                        .path("param")
                        .asString()
        )
                .isEqualTo("instanceId");
        assertThat(
                send(port, "PUT", path, headers, "{not json")
                        .json()
                        .path("error")
                        .path("message")
                        .asString()
        )
                .isEqualTo("The request body isn't valid JSON");
        final var noRole = send(port, "PUT", path, headers, "{\"model\": \"qwen3-8b\"}")
                .json()
                .path("error");
        assertThat(noRole.path("param").asString()).isEqualTo("role");
        assertThat(noRole.path("message").asString()).startsWith("Invalid request body: role ");
        assertThat(
                send(
                        port,
                        "PUT",
                        path,
                        headers,
                        "{\"role\": \"main\", \"model\": \"qwen3-8b\", \"contextWindow\": 1, \"share\": 0}"
                )
                        .json()
                        .path("error")
                        .path("param")
                        .asString()
        )
                .isEqualTo("share");
        // an address is a host and a port (worker.yaml's InferenceServerAddress), never a URL
        final var urlAddress = send(
                port,
                "PUT",
                path,
                headers,
                "{\"role\": \"main\", \"model\": \"qwen3-8b\", \"contextWindow\": 1, "
                        + "\"helpers\": [{\"address\": \"http://10.0.0.2:50052\", \"share\": 0.45}]}"
        )
                .json()
                .path("error");
        assertThat(urlAddress.path("param").asString()).isEqualTo("helpers");
        assertThat(urlAddress.path("message").asString())
                .isEqualTo("The request body's helpers doesn't match the expected schema");
        assertThat(
                send(port, "PUT", path, headers, "[]")
                        .json()
                        .path("error")
                        .path("message")
                        .asString()
        )
                .isEqualTo("The request body is missing, or doesn't match the expected schema");

        final var unknownModel = call(
                port,
                "PUT",
                path,
                "{\"role\": \"main\", \"model\": \"qwen5\", \"contextWindow\": 32768}"
        );
        assertThat(unknownModel.status()).isEqualTo(400);
        assertThat(unknownModel.json().path("error").path("param").asString()).isEqualTo("model");
        final var noContext = call(
                port,
                "PUT",
                path,
                "{\"role\": \"main\", \"model\": \"qwen3-8b\"}"
        );
        assertThat(noContext.json().path("error").path("param").asString())
                .isEqualTo("contextWindow");
        final var tooMuchContext = call(
                port,
                "PUT",
                path,
                "{\"role\": \"main\", \"model\": \"qwen3-8b\", \"contextWindow\": 65536}"
        );
        assertThat(tooMuchContext.status()).isEqualTo(400);
        assertThat(tooMuchContext.json().path("error").path("message").asString())
                .isEqualTo("Model qwen3-8b takes at most 32768 tokens of context, not 65536");
        assertThat(tooMuchContext.json().path("error").path("param").asString())
                .isEqualTo("contextWindow");
        final var noFile = call(
                port,
                "PUT",
                path,
                "{\"role\": \"main\", \"model\": \"qwen3.8-27b\", \"contextWindow\": 32768}"
        );
        assertThat(noFile.status()).isEqualTo(409);
        assertThat(noFile.json().path("error").path("message").asString())
                .startsWith("Model qwen3.8-27b's file isn't on this worker: ")
                .endsWith("qwen3.8-27b.gguf is missing");
        assertThat(noFile.json().path("error").path("param").asString()).isEqualTo("model");
        assertThat(noFile.json().path("error").path("code").asString())
                .isEqualTo("model_files_missing");
    }

    /**
     * The models say whether their files are on the worker's disk. Qwen3.8-27B is in the configuration, but its file
     * isn't on the disk.
     */
    @Test
    void theModelsSayWhetherTheirFilesAreOnTheDisk() {
        final var models = call(port, "GET", "/models", null);

        assertThat(models.status()).isEqualTo(200);
        assertThat(models.json().path("models").valueStream()
                .map(model -> "%s %s".formatted(
                        model.path("name").asString(),
                        model.path("fileState").asString()
                ))
                .toList())
                .containsExactly(
                        "qwen3-8b present",
                        "qwen3.8-27b missing",
                        "qwen4-35b-a3b present"
                );
    }

    @Test
    void anUnknownInstancePathOrMethodGetsTheDocumentedErrorBody() {
        final var headers = Map.of("Authorization", AuthorizationHeaders.forBoardKey(WORKER_KEY));
        assertThat(call(port, "GET", instancePath(5), null).status()).isEqualTo(404);
        assertThat(
                call(port, "DELETE", instancePath(5), null)
                        .json()
                        .path("error")
                        .path("type")
                        .asString()
        )
                .isEqualTo("not_found");
        final var unknownPath = send(port, "GET", "/nothing", headers, null).json().path("error");
        assertThat(unknownPath.path("message").asString()).isEqualTo("Unknown path: /nothing");
        assertThat(unknownPath.path("type").asString()).isEqualTo("not_found");
        final var wrongMethod = send(port, "POST", "/instances", headers, null);
        assertThat(wrongMethod.status()).isEqualTo(405);
        assertThat(wrongMethod.json().path("error").path("type").asString())
                .isEqualTo("invalid_request_error");
    }
}
