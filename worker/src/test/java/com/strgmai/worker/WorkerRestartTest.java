package com.strgmai.worker;

import static com.strgmai.worker.WorkerTestServer.call;
import static java.lang.Integer.parseInt;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * #159: after the program itself restarts, what the worker lists is right, since its inference servers outlive the
 * program.
 */
@Tag("concurrency")
class WorkerRestartTest {
    private static final Duration WAIT = Duration.ofSeconds(15);
    private static final String PATH = "/instances/019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d20";

    private final WorkerTestServer worker = new WorkerTestServer();

    @AfterEach
    void killTheFakeServers() {
        worker.killItsServers();
    }

    /**
     * The worker, configured on the command line. The command line overrides application.yml, as a board's own settings
     * do.
     */
    private ConfigurableApplicationContext startTheWorker() {
        final var propertyArguments = worker.properties().entrySet().stream()
                .map(property -> "--" + property.getKey() + "=" + property.getValue());
        final var arguments = Stream.concat(propertyArguments, Stream.of("--server.port=0"))
                .toArray(String[]::new);
        return new SpringApplicationBuilder(WorkerApplication.class).run(arguments);
    }

    private static int portOf(final ConfigurableApplicationContext context) {
        return parseInt(
                requireNonNull(
                        context.getEnvironment().getProperty("local.server.port"),
                        "the worker's port"
                )
        );
    }

    @Test
    void afterARestartTheWorkerListsTheServerThatKeptRunning() {
        final String address;
        try (var firstRun = startTheWorker()) {
            final var port = portOf(firstRun);
            call(
                    port,
                    "PUT",
                    PATH,
                    "{\"role\": \"main\", \"model\": \"qwen3-8b\", \"contextWindow\": 32768}"
            );
            address = await().atMost(WAIT)
                    .until(() -> call(port, "GET", PATH, null), response -> response.json().path("state").asString().equals("running"))
                    .json().path("address").asString();
        }

        try (var secondRun = startTheWorker()) {
            final var port = portOf(secondRun);
            final var instances = call(port, "GET", "/instances", null).json().path("instances");

            assertThat(instances.size()).isEqualTo(1);
            assertThat(instances.get(0).path("state").asString()).isEqualTo("running");
            assertThat(instances.get(0).path("address").asString()).isEqualTo(address);
            assertThat(call(port, "DELETE", PATH, null).status()).isEqualTo(202);
            await().atMost(WAIT).until(() -> call(port, "GET", PATH, null).status() == 404);
        }
    }
}
