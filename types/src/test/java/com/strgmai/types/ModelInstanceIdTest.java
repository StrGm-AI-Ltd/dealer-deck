package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class ModelInstanceIdTest {
    private static final String TEXT = "019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10";

    @Test
    void itReadsFromItsText() {
        assertThat(ModelInstanceId.valueOf(TEXT))
                .isEqualTo(new ModelInstanceId(UUID.fromString(TEXT)));
    }

    @Test
    void textThatIsntAUuidIsRefused() {
        assertThatThrownBy(() -> ModelInstanceId.valueOf("instance-1"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
