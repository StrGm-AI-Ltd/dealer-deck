package com.strgmai.deck.local.service.capacity;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.local.service.capacity.InstanceOperation.STOP_TO_MAKE_ROOM;
import static com.strgmai.deck.local.service.capacity.InstanceOperation.WAIT_FOR_START;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.Share;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The operation under way on a live instance: one at a time, and what it keeps the instance from. */
class LiveModelInstanceTest {
    private static final Instant CREATED_AT = Instant.parse("2026-12-17T12:00:00Z");
    private static final WorkerId BOARD_1 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1"));
    private static final ModelProfileId SMALL = new ModelProfileId("boards/qwen3-8b");

    @Test
    void aSecondOperationCantBeginWhileOneIsUnderWay() {
        final var instance = fromRecord(RUNNING);
        instance.begin(STOP_TO_MAKE_ROOM);

        assertThatThrownBy(() -> instance.begin(WAIT_FOR_START))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageEndingWith("can't begin WAIT_FOR_START: STOP_TO_MAKE_ROOM is under way");
    }

    @Test
    void anInstanceIsntIdleWhileAnOperationIsUnderWay() {
        final var instance = fromRecord(RUNNING);
        instance.begin(WAIT_FOR_START);

        assertThat(instance.hasOperationUnderWay()).isTrue();
        assertThat(instance.isIdle()).isFalse();

        instance.finishOperation(Set.of(WAIT_FOR_START));

        assertThat(instance.hasOperationUnderWay()).isFalse();
        assertThat(instance.isIdle()).isTrue();
    }

    /** Finishing an operation other than the one under way, or none, is a bug: reconciliation would settle it too early. */
    @Test
    void onlyTheOperationUnderWayCanFinish() {
        final var instance = fromRecord(RUNNING);
        assertThatThrownBy(() -> instance.finishOperation(Set.of(STOP_TO_MAKE_ROOM)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageEndingWith("can't finish [STOP_TO_MAKE_ROOM]: null is under way");

        instance.begin(WAIT_FOR_START);

        assertThatThrownBy(() -> instance.finishOperation(Set.of(STOP_TO_MAKE_ROOM)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageEndingWith("can't finish [STOP_TO_MAKE_ROOM]: WAIT_FOR_START is under way");
        assertThat(instance.hasOperationUnderWay()).isTrue();
    }

    /** Only a start makes a plan free: one an earlier run left, waited on, never runs (#412). */
    @Test
    void aPlanIsntFreeWhileAnythingButItsStartIsUnderWay() {
        final var plannedByAnEarlierRun = fromRecord(PLANNED);
        assertThat(plannedByAnEarlierRun.isFree()).isFalse();

        plannedByAnEarlierRun.begin(WAIT_FOR_START);

        assertThat(plannedByAnEarlierRun.isFree()).isFalse();
    }

    private static LiveModelInstance fromRecord(final ModelInstanceState state) {
        return LiveModelInstance.fromRecord(
                new ChangeCounter(),
                new ModelInstance(
                        new ModelInstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d01")),
                        SMALL,
                        state,
                        null,
                        CREATED_AT,
                        null,
                        null,
                        List.of(new ModelInstancePart(BOARD_1, MAIN, gib(6), Share.WHOLE))
                )
        );
    }
}
