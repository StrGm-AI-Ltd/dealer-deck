package com.strgmai.deck.model;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.TokenPrices;
import com.strgmai.types.WorkerModelName;
import org.junit.jupiter.api.Test;

/** A model profile: the name that its workers give its model. */
class ModelProfileTest {
    /** A LOCAL profile's upstream model name is its workers' name for the model (D403), if that name can be one. */
    @Test
    void aProfilesWorkerModelNameIsItsUpstreamModelNameIfAWorkerCouldHaveIt() {
        assertThat(profileWithUpstreamName("qwen3-8b").workerModelName()).contains(new WorkerModelName("qwen3-8b"));
        assertThat(profileWithUpstreamName("Qwen/Qwen3-8B").workerModelName()).isEmpty();
    }

    private static ModelProfile profileWithUpstreamName(final String upstreamModelName) {
        return new ModelProfile(
                new ModelProfileId("boards/qwen3-8b"),
                new ModelName("Qwen3"),
                32768,
                null,
                null,
                new ModelName(upstreamModelName),
                new TokenPrices(0, 0, 0),
                new LocalProfileNeeds(LLAMA_CPP, gib(6))
        );
    }
}
