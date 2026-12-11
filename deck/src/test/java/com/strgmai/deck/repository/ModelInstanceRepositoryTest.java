package com.strgmai.deck.repository;

import static com.strgmai.deck.jooq.Tables.MODEL_DEFINITION;
import static com.strgmai.deck.jooq.Tables.MODEL_INSTANCE;
import static com.strgmai.deck.jooq.Tables.MODEL_INSTANCE_WORKER;
import static com.strgmai.deck.jooq.Tables.MODEL_PROFILE;
import static com.strgmai.deck.jooq.Tables.WORKER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.model.InstancePart;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.InstanceId;
import com.strgmai.types.ProfileId;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The model instances DECK records before it starts them, on a real PostgreSQL. */
class ModelInstanceRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-12-11T12:00:00Z");
    private static final Instant LATER = Instant.parse("2026-12-11T12:05:00Z");
    private static final UUID QWEN_ID = UUID.fromString("019b0c2e-4f1a-7b3c-8d2e-1a2b3c4d5e6f");
    private static final ProfileId BOARDS_QWEN = new ProfileId("boards/qwen4-35b-a3b");
    private static final WorkerId BOARD_1 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1"));
    private static final WorkerId BOARD_2 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f2"));
    private static final InstanceId FIRST = new InstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d10"));
    private static final InstanceId SECOND = new InstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d11"));
    private static final long GIB = 1L << 30;
    private static final List<InstancePart> ON_BOARD_1 = List.of(new InstancePart(BOARD_1, 12 * GIB, 1));
    private static final String ADDRESS = "192.0.2.11:20000";

    private final ModelInstanceRepository repository = new ModelInstanceRepository(TestDatabase.dslContext());

    @BeforeEach
    void startWithAProfileAndTwoWorkers() {
        TestDatabase.reset();
        final var dslContext = TestDatabase.dslContext();
        dslContext.insertInto(MODEL_DEFINITION)
                .set(MODEL_DEFINITION.ID, QWEN_ID)
                .set(MODEL_DEFINITION.NAME, "Qwen4-35B-A3B")
                .execute();
        dslContext.insertInto(MODEL_PROFILE)
                .set(MODEL_PROFILE.NAME, BOARDS_QWEN.value())
                .set(MODEL_PROFILE.MODEL_DEFINITION_ID, QWEN_ID)
                .set(MODEL_PROFILE.CONTEXT_WINDOW, 65536)
                .set(MODEL_PROFILE.CAPABILITIES, new String[] {"CODING"})
                .set(MODEL_PROFILE.UPSTREAM_MODEL_NAME, "qwen4-35b-a3b")
                .set(MODEL_PROFILE.ENGINE, "LLAMA_CPP")
                .set(MODEL_PROFILE.MEMORY_BYTES, 22 * GIB)
                .execute();
        List.of(BOARD_1, BOARD_2).forEach(workerId -> dslContext.insertInto(WORKER)
                .set(WORKER.ID, workerId.value())
                .set(WORKER.NAME, "board-" + workerId.value())
                .set(WORKER.ADDRESS, "http://192.0.2.11:8083")
                .set(WORKER.KEY_REF, "/etc/deck/worker.key")
                .set(WORKER.MEMORY_BYTES, 14 * GIB)
                .execute());
    }

    @Test
    void aPlannedInstanceReadsBackWithItsParts() {
        final var planned = repository.plan(FIRST, BOARDS_QWEN, ON_BOARD_1, NOW);

        final var expected = new ModelInstance(FIRST, BOARDS_QWEN, ModelInstanceState.PLANNED, null, NOW, null, null, ON_BOARD_1);
        assertThat(planned).isEqualTo(expected);
        assertThat(repository.instance(FIRST)).contains(expected);
    }

    @Test
    void aSplitInstanceListsItsLargerShareFirst() {
        final var split = List.of(new InstancePart(BOARD_1, 10 * GIB, 0.45), new InstancePart(BOARD_2, 12 * GIB, 0.55));

        repository.plan(FIRST, BOARDS_QWEN, split, NOW);

        assertThat(repository.instance(FIRST).orElseThrow().parts()).containsExactly(split.get(1), split.get(0));
    }

    @Test
    void anInstanceWhoseSharesDontAddUpTo1IsntRecorded() {
        final var tooLittle = List.of(new InstancePart(BOARD_1, 10 * GIB, 0.45), new InstancePart(BOARD_2, 12 * GIB, 0.5));

        assertThatThrownBy(() -> repository.plan(FIRST, BOARDS_QWEN, tooLittle, NOW))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("shares add up to 0.95, not 1");
        assertThat(repository.instance(FIRST)).isEmpty();
        assertThat(TestDatabase.dslContext().fetchCount(MODEL_INSTANCE_WORKER)).isZero();
    }

    @Test
    void anInstanceOnNoWorkerIsntRecorded() {
        assertThatThrownBy(() -> repository.plan(FIRST, BOARDS_QWEN, List.of(), NOW))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("shares add up to 0, not 1");
        assertThat(repository.instance(FIRST)).isEmpty();
    }

    @Test
    void anInstanceOfAnUnknownProfileIsntRecorded() {
        assertThatThrownBy(() -> repository.plan(FIRST, new ProfileId("boards/unknown"), ON_BOARD_1, NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No model profile boards/unknown");
        assertThat(repository.instance(FIRST)).isEmpty();
    }

    @Test
    void anUnknownInstanceIsntFound() {
        assertThat(repository.instance(FIRST)).isEmpty();
    }

    @Test
    void anInstanceMovesThroughItsStatesAndRecordsWhenItStopped() {
        repository.plan(FIRST, BOARDS_QWEN, ON_BOARD_1, NOW);

        assertThat(repository.moveTo(FIRST, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, NOW)).isTrue();
        assertThat(repository.recordAddress(FIRST, ADDRESS)).isTrue();
        assertThat(repository.moveTo(FIRST, ModelInstanceState.STARTING, ModelInstanceState.RUNNING, NOW)).isTrue();
        assertThat(repository.instance(FIRST).orElseThrow())
                .extracting(ModelInstance::state, ModelInstance::address, ModelInstance::stoppedAt)
                .containsExactly(ModelInstanceState.RUNNING, ADDRESS, null);

        assertThat(repository.moveTo(FIRST, ModelInstanceState.RUNNING, ModelInstanceState.STOPPED, LATER)).isTrue();
        assertThat(repository.instance(FIRST).orElseThrow())
                .extracting(ModelInstance::state, ModelInstance::stoppedAt)
                .containsExactly(ModelInstanceState.STOPPED, LATER);
    }

    @Test
    void anInstanceThatIsntInTheExpectedStateIsntMoved() {
        repository.plan(FIRST, BOARDS_QWEN, ON_BOARD_1, NOW);
        repository.moveTo(FIRST, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, NOW);

        assertThat(repository.moveTo(FIRST, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, LATER)).isFalse();
        assertThat(repository.moveTo(SECOND, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, LATER)).isFalse();
        assertThat(repository.instance(FIRST).orElseThrow().state()).isEqualTo(ModelInstanceState.STARTING);
    }

    @Test
    void aMoveTheStateMachineDoesntAllowIsRefused() {
        repository.plan(FIRST, BOARDS_QWEN, ON_BOARD_1, NOW);

        assertThatThrownBy(() -> repository.moveTo(FIRST, ModelInstanceState.PLANNED, ModelInstanceState.RUNNING, NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A model instance can't move from PLANNED to RUNNING");
        assertThat(repository.instance(FIRST).orElseThrow().state()).isEqualTo(ModelInstanceState.PLANNED);
    }

    @Test
    void onlyInstancesThatHaventStoppedAreLiveTheOldestFirst() {
        repository.plan(SECOND, BOARDS_QWEN, ON_BOARD_1, LATER);
        repository.plan(FIRST, BOARDS_QWEN, ON_BOARD_1, NOW);
        final var stopped = new InstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d12"));
        repository.plan(stopped, BOARDS_QWEN, ON_BOARD_1, NOW);
        repository.moveTo(stopped, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, NOW);
        repository.moveTo(stopped, ModelInstanceState.STARTING, ModelInstanceState.STOPPED, NOW);

        assertThat(repository.liveInstances())
                .extracting(ModelInstance::id)
                .containsExactly(FIRST, SECOND);
    }

    @Test
    void aLeaseUsingAnInstanceIsRecorded() {
        repository.plan(FIRST, BOARDS_QWEN, ON_BOARD_1, NOW);

        assertThat(repository.markUsed(FIRST, LATER)).isTrue();
        assertThat(repository.markUsed(SECOND, LATER)).isFalse();
        assertThat(repository.instance(FIRST).orElseThrow().lastUsedAt()).isEqualTo(LATER);
    }

    @Test
    void anUnknownInstanceHasNoAddressToRecord() {
        assertThat(repository.recordAddress(FIRST, ADDRESS)).isFalse();
    }

    @Test
    void aPlannedInstanceHasNoAddressYet() {
        repository.plan(FIRST, BOARDS_QWEN, ON_BOARD_1, NOW);

        assertThatThrownBy(() -> repository.recordAddress(FIRST, ADDRESS)).isInstanceOf(DataAccessException.class);
    }

    @Test
    void anInstancesProfileAndPartsNeverChange() {
        repository.plan(FIRST, BOARDS_QWEN, ON_BOARD_1, NOW);
        final var dslContext = TestDatabase.dslContext();
        final var otherProfileId = dslContext.insertInto(MODEL_PROFILE)
                .set(MODEL_PROFILE.NAME, "boards/other")
                .set(MODEL_PROFILE.MODEL_DEFINITION_ID, QWEN_ID)
                .set(MODEL_PROFILE.CONTEXT_WINDOW, 8192)
                .set(MODEL_PROFILE.CAPABILITIES, new String[] {"CODING"})
                .set(MODEL_PROFILE.UPSTREAM_MODEL_NAME, "qwen4-35b-a3b")
                .returning(MODEL_PROFILE.ID)
                .fetchSingle()
                .getId();

        assertThatThrownBy(() -> dslContext.update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.MODEL_PROFILE_ID, otherProfileId)
                .execute()).hasMessageContaining("A model instance's profile never changes");
        assertThatThrownBy(() -> dslContext.update(MODEL_INSTANCE_WORKER)
                .set(MODEL_INSTANCE_WORKER.MEMORY_BYTES, 13 * GIB)
                .execute()).hasMessageContaining("A model instance's workers and their memory never change");
    }

    @Test
    void aProfileNeedsAnEngineDeckCanDrive() {
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .update(MODEL_PROFILE)
                .set(MODEL_PROFILE.ENGINE, "VLLM")
                .execute()).isInstanceOf(DataAccessException.class);
    }
}
