package com.strgmai.worker.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.types.IpAddress;
import com.strgmai.worker.config.WorkerProperties.Gpu;
import com.strgmai.worker.config.WorkerProperties.PortRange;
import com.strgmai.worker.config.WorkerProperties.WorkerModel;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** What the configuration refuses at startup. */
class WorkerPropertiesTest {
    @Test
    void theGpusFreeMemoryNeedsTheFilesThatSayWhatsInUse() {
        assertThatThrownBy(() -> new Gpu(1, 1, 1.0, List.of(), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("used-memory-files");
    }

    /** A model without a maximum context binds as 0, and stops the worker's start. */
    @Test
    void everyModelNeedsAMaximumContext() {
        final var modelFile = Path.of("/models/qwen3-8b.gguf");
        assertThatThrownBy(() -> new WorkerModel(modelFile, 0, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-context-window");
        assertThat(new WorkerModel(modelFile, 1, List.of(), List.of()).maxContextWindow())
                .isEqualTo(1);
    }

    /** A model split into shards is named by its first shard, which llama.cpp loads it from: any other stops the start. */
    @Test
    void aShardedModelIsNamedByItsFirstShard() {
        final var secondShard = Path.of("/models/m-00002-of-00002.gguf");
        final var firstShard = Path.of("/models/m-00001-of-00002.gguf");
        assertThatThrownBy(() -> new WorkerModel(secondShard, 32768, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A model split into shards is named by its first shard, "
                        + "which llama.cpp loads it from, not by /models/m-00002-of-00002.gguf");
        final var configuredByItsFirstShard = new WorkerModel(firstShard, 32768, List.of(), List.of());
        assertThat(configuredByItsFirstShard.file()).isEqualTo(firstShard);
    }

    @Test
    void aPortRangeEndsAfterItStarts() {
        assertThatThrownBy(() -> new PortRange(8200, 8100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new PortRange(8100, 8100).last()).isEqualTo(8100);
    }

    /** Spring binds a configured address to the type, as it does at the worker's start, which a host name then stops. */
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
