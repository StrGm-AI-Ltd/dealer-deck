package com.strgmai.worker;

import static java.lang.Thread.currentThread;
import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.strgmai.api.contract.ApiContract;
import com.strgmai.util.AuthorizationHeaders;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A worker that runs in the test, on its fake llama.cpp servers. It has its files in one directory, and a client that
 * checks every request and response against worker.yaml.
 */
public final class WorkerTestServer {
    public static final String WORKER_KEY = "worker-key";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().version(HTTP_1_1).build();
    /** Main instances' ports, then helpers': ten each. */
    private static final int PORTS_PER_ROLE = 10;

    private final Path directory;
    private final int firstMainPort;

    public WorkerTestServer() {
        try {
            this.directory = Files.createTempDirectory("worker");
            Files.writeString(directory.resolve("worker.key"), WORKER_KEY + "\n");
            Files.writeString(directory.resolve("inference.key"), "inference-key");
            Files.writeString(directory.resolve("mem_info_gtt_used"), "1073741824");
            Files.writeString(
                    directory.resolve("meminfo"),
                    "MemTotal:       16000000 kB\nMemAvailable:   12000000 kB\n"
            );
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        FakeLlamaCpp.writeInto(directory);
        WorkerFixtures.putModelFiles(directory);
        this.firstMainPort = FakeLlamaCpp.freePorts(2 * PORTS_PER_ROLE);
    }

    public Path directory() {
        return directory;
    }

    public int firstHelperPort() {
        return firstMainPort + PORTS_PER_ROLE;
    }

    /** The worker's configuration, as Spring properties. */
    public Map<String, Object> properties() {
        final Map<String, Object> properties = new HashMap<>();
        properties.put("worker.key-file", directory.resolve("worker.key").toString());
        properties.put("worker.inference-key-file", directory.resolve("inference.key").toString());
        properties.put("worker.host", "127.0.0.1");
        properties.put("worker.link.address", "127.0.0.1");
        properties.put(
                "worker.llama-cpp.llama-server",
                directory.resolve("llama-server").toString()
        );
        properties.put("worker.llama-cpp.rpc-server", directory.resolve("rpc-server").toString());
        properties.put("worker.llama-cpp.library-path", directory.toString());
        properties.put("worker.main-ports.first", firstMainPort);
        properties.put("worker.main-ports.last", firstMainPort + PORTS_PER_ROLE - 1);
        properties.put("worker.helper-ports.first", firstHelperPort());
        properties.put("worker.helper-ports.last", firstHelperPort() + PORTS_PER_ROLE - 1);
        properties.put(
                "worker.gpu.used-memory-files",
                directory.resolve("mem_info_gtt_used").toString()
        );
        properties.put("worker.gpu.mem-info-file", directory.resolve("meminfo").toString());
        properties.put("worker.state-file", directory.resolve("instances.json").toString());
        properties.put("worker.log-directory", directory.resolve("logs").toString());
        properties.put("worker.readiness-interval", "100ms");
        properties.put("worker.stop-grace", "2s");
        properties.put(
                "worker.models.qwen3-8b.file",
                directory.resolve("models/qwen3-8b.gguf").toString()
        );
        properties.put("worker.models.qwen3-8b.max-context-window", "32768");
        properties.put(
                "worker.models.qwen4-35b-a3b.file",
                directory.resolve("models/qwen4-35b-a3b-00001-of-00002.gguf").toString()
        );
        properties.put("worker.models.qwen4-35b-a3b.max-context-window", "65536");
        // in the configuration, but its file isn't on the disk: only a helper of it can start
        properties.put(
                "worker.models.[qwen3.8-27b].file",
                directory.resolve("models/qwen3.8-27b.gguf").toString()
        );
        properties.put("worker.models.[qwen3.8-27b].max-context-window", "65536");
        return properties;
    }

    /** Kills every fake server that this worker started and that's still running. */
    public void killItsServers() {
        ProcessHandle.allProcesses()
                .filter(process -> process.info().commandLine().map(command -> command.contains(directory.toString())).orElse(false))
                .forEach(ProcessHandle::destroyForcibly);
    }

    public record Response(
            int status,
            @Nullable String contentType,
            String body,
            HttpHeaders headers
    ) {
        public JsonNode json() {
            return JSON.readTree(body);
        }
    }

    /** A call with the worker's key, whose request and response must match worker.yaml. */
    public static Response call(
            final int port,
            final String method,
            final String path,
            final @Nullable String body
    ) {
        final var headers = Map.of(
                "Authorization",
                AuthorizationHeaders.forBoardKey(WORKER_KEY),
                "Content-Type",
                "application/json"
        );
        ApiContract.WORKER.assertRequest(method, path, headers, body);
        final var response = send(port, method, path, headers, body);
        ApiContract.WORKER.assertResponse(
                method,
                path,
                response.status(),
                response.contentType(),
                response.body()
        );
        return response;
    }

    /** A call as it is, without checking the request: for requests the document doesn't allow. */
    public static Response send(
            final int port,
            final String method,
            final String path,
            final Map<String, String> headers,
            final @Nullable String body
    ) {
        final var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body, UTF_8));
        headers.forEach(request::header);
        try {
            final var response = HTTP_CLIENT.send(request.build(), BodyHandlers.ofString());
            return new Response(
                    response.statusCode(),
                    response.headers().firstValue("Content-Type").orElse(null),
                    response.body(),
                    response.headers()
            );
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        } catch (InterruptedException exception) {
            currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }
}
