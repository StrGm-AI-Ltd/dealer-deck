package com.strgmai.worker.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.types.IpAddress;
import com.strgmai.worker.config.WorkerProperties.Gpu;
import com.strgmai.worker.config.WorkerProperties.PortRange;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import com.strgmai.worker.model.ModelFile;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** What the configuration refuses at startup. */
class WorkerPropertiesTest {
    /** The worker's configuration as it starts: its application.yml, and what a test adds. */
    private final ApplicationContextRunner workerConfiguration = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(WorkerConfiguration.class);

    @EnableConfigurationProperties(WorkerProperties.class)
    static class WorkerConfiguration {}

    /**
     * A key that the worker doesn't bind stops the worker. One example is a model's helper-args from before D421.
     * The worker's own application.yml binds without an error.
     */
    @Test
    void aKeyTheWorkerDoesntBindStopsItsStart() {
        final var qwen = "worker.models.[qwen3-8b].";
        final var model = new String[] {qwen + "file=/models/qwen3-8b.gguf", qwen + "max-context-window=32768"};

        workerConfiguration.withPropertyValues(model)
                .run(context -> assertThat(context).hasNotFailed());
        workerConfiguration.withPropertyValues(model)
                .withPropertyValues(qwen + "helper-args[0]=-c")
                .run(context -> assertThat(context)
                        .getFailure()
                        .rootCause()
                        .hasMessage("The elements [worker.models[qwen3-8b].helper-args[0]] were left unbound."));
    }
    @Test
    void theGpusFreeMemoryNeedsTheFilesThatSayWhatsInUse() {
        assertThatThrownBy(() -> new Gpu(1, 1, 1.0, List.of(), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("used-memory-files");
    }

    /** A model without a maximum context binds as 0, and stops the worker's start. */
    @Test
    void everyModelNeedsAMaximumContext() {
        final var modelFile = new ModelFile(Path.of("/models/qwen3-8b.gguf"));
        assertThatThrownBy(() -> new WorkerModel(modelFile, 0, List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-context-window");
        assertThat(new WorkerModel(modelFile, 1, List.of()).maxContextWindow())
                .isEqualTo(1);
    }

    @Test
    void aPortRangeEndsAfterItStarts() {
        assertThatThrownBy(() -> new PortRange(8200, 8100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new PortRange(8100, 8100).last()).isEqualTo(8100);
    }

    /**
     * Spring binds a configured address to the type, as it does at the worker's start. A host name then stops the
     * worker's start.
     */
    @Test
    void aConfiguredAddressIsAnIpLiteral() {
        final var binder = new Binder(
                new MapConfigurationPropertySource(
                        Map.of("worker.host", "192.0.2.11", "worker.link.address", "board-2")
                )
        );

        assertThat(binder.bind("worker.host", IpAddress.class).get())
                .isEqualTo(new IpAddress("192.0.2.11"));
        assertThatThrownBy(() -> binder.bind("worker.link.address", IpAddress.class))
                .isInstanceOf(BindException.class)
                .rootCause()
                .hasMessage("An IP address must be an IPv4 or IPv6 literal, not board-2");
    }
}
