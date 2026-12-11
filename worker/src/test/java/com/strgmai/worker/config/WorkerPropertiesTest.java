package com.strgmai.worker.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.worker.config.WorkerProperties.Gpu;
import com.strgmai.worker.config.WorkerProperties.PortRange;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What the configuration refuses at startup. */
class WorkerPropertiesTest {
    @Test
    void theGpusFreeMemoryNeedsTheFilesThatSayWhatsInUse() {
        assertThatThrownBy(() -> new Gpu(1, 1, 1.0, List.of(), null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("used-memory-files");
    }

    @Test
    void aPortRangeEndsAfterItStarts() {
        assertThatThrownBy(() -> new PortRange(8200, 8100)).isInstanceOf(IllegalArgumentException.class);
        assertThat(new PortRange(8100, 8100).last()).isEqualTo(8100);
    }
}
