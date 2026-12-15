package com.strgmai.deck.model;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static org.assertj.core.api.Assertions.assertThat;

import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.Share;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** A model instance keeps its parts in one order, whatever order they're given in. */
class ModelInstanceTest {
    private static final WorkerId BOARD_1 = new WorkerId(
            UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1")
    );
    private static final WorkerId BOARD_2 = new WorkerId(
            UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f2")
    );
    private static final WorkerId BOARD_3 = new WorkerId(
            UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f3")
    );

    @Test
    void theMainPartComesFirstThenTheHelpersByShareThenByWorker() {
        final var main = new ModelInstancePart(BOARD_3, MAIN, gib(8), new Share(0.2));
        final var largerHelper = new ModelInstancePart(BOARD_1, HELPER, gib(12), new Share(0.4));
        final var firstOfEqualHelpers = new ModelInstancePart(
                BOARD_1,
                HELPER,
                gib(6),
                new Share(0.2)
        );
        final var secondOfEqualHelpers = new ModelInstancePart(
                BOARD_2,
                HELPER,
                gib(6),
                new Share(0.2)
        );

        final var instance = instanceWith(
                List.of(secondOfEqualHelpers, largerHelper, firstOfEqualHelpers, main)
        );

        assertThat(instance.parts())
                .containsExactly(main, largerHelper, firstOfEqualHelpers, secondOfEqualHelpers);
    }

    private static ModelInstance instanceWith(final List<ModelInstancePart> parts) {
        return new ModelInstance(
                new ModelInstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10")),
                new ModelProfileId("boards/qwen4-35b-a3b"),
                PLANNED,
                null,
                Instant.parse("2026-12-11T12:00:00Z"),
                null,
                null,
                parts
        );
    }
}
