package com.strgmai.deck.repository;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.jooq.Tables.MODEL_DEFINITION;
import static com.strgmai.deck.jooq.Tables.MODEL_INSTANCE;
import static com.strgmai.deck.jooq.Tables.MODEL_INSTANCE_WORKER;
import static com.strgmai.deck.jooq.Tables.MODEL_PROFILE;
import static com.strgmai.deck.jooq.Tables.WORKER;
import static com.strgmai.worker.api.model.InstanceRole.HELPER;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.Share;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The model instances DECK records before it starts them, and the rules the database keeps for them, on a real PostgreSQL. */
class JooqModelInstanceRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-12-11T12:00:00Z");
    private static final Instant LATER = Instant.parse("2026-12-11T12:05:00Z");
    private static final UUID QWEN_ID = UUID.fromString("019b0c2e-4f1a-7b3c-8d2e-1a2b3c4d5e6f");
    private static final ModelProfileId BOARDS_QWEN = new ModelProfileId("boards/qwen4-35b-a3b");
    private static final WorkerId BOARD_1 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1"));
    private static final WorkerId BOARD_2 = new WorkerId(UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f2"));
    private static final ModelInstanceId UNKNOWN = new ModelInstanceId(UUID.fromString("019b01f4-6c2a-7d3e-9a41-5f0c2b7e8d11"));
    private static final long GIB = 1L << 30;
    private static final List<ModelInstancePart> ON_BOARD_1 = List.of(
            new ModelInstancePart(BOARD_1, MAIN, gib(12), Share.WHOLE)
    );
    private static final List<ModelInstancePart> SPLIT = List.of(
            new ModelInstancePart(BOARD_2, HELPER, gib(12), new Share(0.55)),
            new ModelInstancePart(BOARD_1, MAIN, gib(10), new Share(0.45))
    );
    private static final InferenceServerAddress ADDRESS = new InferenceServerAddress("192.0.2.11:20000");

    private final ModelInstanceRepository repository = new JooqModelInstanceRepository(
            TestDatabase.dslContext()
    );

    private static ModelInstanceId newInstanceId() {
        return new ModelInstanceId(randomUUID());
    }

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
    void aPlannedInstanceKeepsTheIdItsCallerChoseAndReadsBackWithItsParts() {
        final var instanceId = newInstanceId();

        final var planned = repository.plan(instanceId, BOARDS_QWEN, ON_BOARD_1, NOW);

        final var expected = new ModelInstance(
                instanceId,
                BOARDS_QWEN,
                ModelInstanceState.PLANNED,
                null,
                NOW,
                null,
                null,
                ON_BOARD_1
        );
        assertThat(planned).isEqualTo(expected);
        assertThat(repository.modelInstance(instanceId)).contains(expected);
    }

    @Test
    void aSecondPlanWithTheSameIdIsRefused() {
        final var instanceId = newInstanceId();
        repository.plan(instanceId, BOARDS_QWEN, ON_BOARD_1, NOW);

        assertThatThrownBy(() -> repository.plan(instanceId, BOARDS_QWEN, ON_BOARD_1, LATER))
                .isInstanceOf(DataAccessException.class);
        assertThat(repository.liveModelInstances()).hasSize(1);
    }

    @Test
    void aSplitInstanceListsItsMainPartFirst() {
        final var planned = repository.plan(newInstanceId(), BOARDS_QWEN, SPLIT, NOW);

        assertThat(planned.parts()).containsExactly(SPLIT.get(1), SPLIT.get(0));
    }

    @Test
    void anInstanceWhoseSharesDontAddUpTo1IsntRecorded() {
        final var tooLittle = List.of(
                new ModelInstancePart(BOARD_1, MAIN, gib(10), new Share(0.45)),
                new ModelInstancePart(BOARD_2, HELPER, gib(12), new Share(0.5))
        );

        assertThatThrownBy(() -> repository.plan(newInstanceId(), BOARDS_QWEN, tooLittle, NOW))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("shares add up to 0.95, not 1");
        assertThat(repository.liveModelInstances()).isEmpty();
        assertThat(TestDatabase.dslContext().fetchCount(MODEL_INSTANCE_WORKER)).isZero();
    }

    @Test
    void anInstanceOnNoWorkerIsntRecorded() {
        assertThatThrownBy(() -> repository.plan(newInstanceId(), BOARDS_QWEN, List.of(), NOW))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("shares add up to 0, not 1");
        assertThat(repository.liveModelInstances()).isEmpty();
    }

    @Test
    void anInstanceHasExactlyOneMainPart() {
        final var noMain = List.of(
                new ModelInstancePart(BOARD_1, HELPER, gib(10), new Share(0.45)),
                new ModelInstancePart(BOARD_2, HELPER, gib(12), new Share(0.55))
        );
        final var twoMains = List.of(
                new ModelInstancePart(BOARD_1, MAIN, gib(10), new Share(0.45)),
                new ModelInstancePart(BOARD_2, MAIN, gib(12), new Share(0.55))
        );

        assertThatThrownBy(() -> repository.plan(newInstanceId(), BOARDS_QWEN, noMain, NOW))
                .rootCause()
                .hasMessageContaining("has 0 main parts, not 1");
        assertThatThrownBy(() -> repository.plan(newInstanceId(), BOARDS_QWEN, twoMains, NOW))
                .rootCause()
                .hasMessageContaining("has 2 main parts, not 1");
        assertThat(repository.liveModelInstances()).isEmpty();
    }

    /** Inside a caller's transaction, the parts are checked when the caller commits, and a bad plan fails all of it. */
    @Test
    void aBadPlanFailsTheCallersWholeTransactionWhenItCommits() {
        final var tooMuch = List.of(
                new ModelInstancePart(BOARD_1, MAIN, gib(10), Share.WHOLE),
                new ModelInstancePart(BOARD_2, HELPER, gib(12), new Share(0.5))
        );

        assertThatThrownBy(() -> TestDatabase.dslContext().transaction(callersConfiguration -> {
            final var callersRepository = new JooqModelInstanceRepository(
                    callersConfiguration.dsl()
            );
            callersRepository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW);
            // not checked yet: the caller's commit checks both
            assertThat(callersRepository.plan(newInstanceId(), BOARDS_QWEN, tooMuch, NOW).state())
                    .isEqualTo(ModelInstanceState.PLANNED);
        }))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("shares add up to 1.5, not 1");
        // atomic: the good instance planned before it is gone too
        assertThat(repository.liveModelInstances()).isEmpty();
    }

    /** Several plans in one caller's transaction are each checked at its commit, once all their parts are in. */
    @Test
    void twoPlansInOneCallersTransactionAreBothRecorded() {
        TestDatabase.dslContext().transaction(callersConfiguration -> {
            final var callersRepository = new JooqModelInstanceRepository(
                    callersConfiguration.dsl()
            );
            callersRepository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW);
            callersRepository.plan(newInstanceId(), BOARDS_QWEN, SPLIT, LATER);
        });

        assertThat(repository.liveModelInstances())
                .extracting(ModelInstance::parts)
                .containsExactly(ON_BOARD_1, List.of(SPLIT.get(1), SPLIT.get(0)));
    }

    @Test
    void anInstanceOfAnUnknownProfileIsntRecorded() {
        final var instanceId = newInstanceId();
        final var unknownProfileId = new ModelProfileId("boards/unknown");

        assertThatThrownBy(() -> repository.plan(instanceId, unknownProfileId, ON_BOARD_1, NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No model profile boards/unknown");
        assertThat(repository.liveModelInstances()).isEmpty();
    }

    @Test
    void anUnknownInstanceIsntFound() {
        assertThat(repository.modelInstance(UNKNOWN)).isEmpty();
    }

    @Test
    void anInstanceMovesThroughItsStatesAndRecordsWhenItStopped() {
        final var instanceId = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();

        assertThat(repository.changeModelInstanceState(instanceId, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, NOW)).isTrue();
        assertThat(repository.markModelInstanceRunning(instanceId, ADDRESS)).isTrue();
        assertThat(repository.modelInstance(instanceId).orElseThrow())
                .extracting(ModelInstance::state, ModelInstance::address, ModelInstance::stoppedAt)
                .containsExactly(ModelInstanceState.RUNNING, ADDRESS, null);

        assertThat(repository.changeModelInstanceState(instanceId, ModelInstanceState.RUNNING, ModelInstanceState.STOPPED, LATER)).isTrue();
        assertThat(repository.modelInstance(instanceId).orElseThrow())
                .extracting(ModelInstance::state, ModelInstance::stoppedAt)
                .containsExactly(ModelInstanceState.STOPPED, LATER);
    }

    @Test
    void anInstanceThatIsntInTheExpectedStateIsntMoved() {
        final var instanceId = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();
        repository.changeModelInstanceState(instanceId, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, NOW);

        assertThat(repository.changeModelInstanceState(instanceId, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, LATER)).isFalse();
        assertThat(repository.changeModelInstanceState(UNKNOWN, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, LATER)).isFalse();
        assertThat(repository.modelInstance(instanceId).orElseThrow().state()).isEqualTo(ModelInstanceState.STARTING);
    }

    @Test
    void aMoveTheStateMachineDoesntAllowIsRefused() {
        final var instanceId = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();

        assertThatThrownBy(() -> repository.changeModelInstanceState(instanceId, ModelInstanceState.PLANNED, ModelInstanceState.STOPPED, NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A model instance can't move from PLANNED to STOPPED");
        assertThat(repository.modelInstance(instanceId).orElseThrow().state()).isEqualTo(ModelInstanceState.PLANNED);
    }

    @Test
    void runningIsRecordedOnlyWithItsAddress() {
        final var instanceId = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();
        repository.changeModelInstanceState(instanceId, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, NOW);

        assertThatThrownBy(() -> repository.changeModelInstanceState(instanceId, ModelInstanceState.STARTING, ModelInstanceState.RUNNING, NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A running model instance has an address: record it with markModelInstanceRunning");
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.STATE, "RUNNING")
                .execute()).isInstanceOf(DataAccessException.class);
    }

    @Test
    void anInstanceThatIsntStartingIsntMarkedRunning() {
        final var instanceId = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();

        assertThat(repository.markModelInstanceRunning(instanceId, ADDRESS)).isFalse();
        repository.changeModelInstanceState(instanceId, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, NOW);
        repository.changeModelInstanceState(instanceId, ModelInstanceState.STARTING, ModelInstanceState.STOPPING, NOW);
        assertThat(repository.markModelInstanceRunning(instanceId, ADDRESS)).isFalse();
        assertThat(repository.modelInstance(instanceId).orElseThrow().address()).isNull();
    }

    @Test
    void anInstanceHasNoAddressBeforeItRuns() {
        final var instanceId = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();

        assertThatThrownBy(() -> TestDatabase.dslContext()
                .update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.ADDRESS, ADDRESS.value())
                .where(MODEL_INSTANCE.ID.eq(instanceId.value()))
                .execute()).isInstanceOf(DataAccessException.class);
    }

    /** The database holds the address in worker.yaml's form, as the microtype does: a host and a port, never a URL. */
    @Test
    void anAddressIsAHostAndAPort() {
        final var instanceId = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();
        repository.changeModelInstanceState(instanceId, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, NOW);

        assertThatThrownBy(() -> TestDatabase.dslContext()
                .update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.STATE, "RUNNING")
                .set(MODEL_INSTANCE.ADDRESS, "http://192.0.2.11:20000")
                .execute()).isInstanceOf(DataAccessException.class);
    }

    @Test
    void onlyInstancesThatHaventStoppedAreLiveTheOldestFirst() {
        final var second = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, LATER).id();
        final var first = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();
        final var stopped = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();
        repository.changeModelInstanceState(stopped, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, NOW);
        repository.changeModelInstanceState(stopped, ModelInstanceState.STARTING, ModelInstanceState.STOPPED, NOW);

        assertThat(repository.liveModelInstances())
                .extracting(ModelInstance::id)
                .containsExactly(first, second);
    }

    @Test
    void aPlannedInstanceIsForgottenWithItsPartsWhenItsLeaseEnds() {
        final var instanceId = repository.plan(newInstanceId(), BOARDS_QWEN, SPLIT, NOW).id();

        assertThat(repository.forgetPlannedModelInstance(instanceId)).isTrue();
        assertThat(repository.modelInstance(instanceId)).isEmpty();
        assertThat(TestDatabase.dslContext().fetchCount(MODEL_INSTANCE_WORKER)).isZero();
        assertThat(repository.forgetPlannedModelInstance(instanceId)).isFalse();
    }

    @Test
    void anInstanceThatHasStartedIsntForgotten() {
        final var instanceId = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();
        repository.changeModelInstanceState(instanceId, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, NOW);

        assertThat(repository.forgetPlannedModelInstance(instanceId)).isFalse();
        assertThat(repository.modelInstance(instanceId)).isPresent();
    }

    @Test
    void aLeaseUsingALiveInstanceIsRecorded() {
        final var instanceId = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();

        assertThat(repository.markModelInstanceUsed(instanceId, LATER)).isTrue();
        assertThat(repository.markModelInstanceUsed(UNKNOWN, LATER)).isFalse();
        assertThat(repository.modelInstance(instanceId).orElseThrow().lastUsedAt()).isEqualTo(LATER);
    }

    @Test
    void aStoppedInstanceIsntUsedAnyMore() {
        final var instanceId = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();
        repository.changeModelInstanceState(instanceId, ModelInstanceState.PLANNED, ModelInstanceState.STARTING, NOW);
        repository.changeModelInstanceState(instanceId, ModelInstanceState.STARTING, ModelInstanceState.STOPPED, NOW);

        assertThat(repository.markModelInstanceUsed(instanceId, LATER)).isFalse();
        assertThat(repository.modelInstance(instanceId).orElseThrow().lastUsedAt()).isNull();
    }

    @Test
    void anInstancesProfileNeverChanges() {
        repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW);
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
    }

    /** An instance's parts are never changed, taken away or added to once it exists. */
    @Test
    void anInstancesPartsNeverChange() {
        final var instanceId = repository.plan(newInstanceId(), BOARDS_QWEN, ON_BOARD_1, NOW).id();
        final var dslContext = TestDatabase.dslContext();

        assertThatThrownBy(() -> dslContext.update(MODEL_INSTANCE_WORKER)
                .set(MODEL_INSTANCE_WORKER.MEMORY_BYTES, 13 * GIB)
                .execute()).hasMessageContaining("A model instance's workers and their memory never change");
        assertThatThrownBy(() -> dslContext.deleteFrom(MODEL_INSTANCE_WORKER)
                .execute()).hasMessageContaining("A model instance's workers and their memory never change");
        assertThatThrownBy(() -> dslContext.insertInto(MODEL_INSTANCE_WORKER)
                .set(MODEL_INSTANCE_WORKER.MODEL_INSTANCE_ID, instanceId.value())
                .set(MODEL_INSTANCE_WORKER.WORKER_ID, BOARD_2.value())
                .set(MODEL_INSTANCE_WORKER.ROLE, "HELPER")
                .set(MODEL_INSTANCE_WORKER.MEMORY_BYTES, GIB)
                .set(MODEL_INSTANCE_WORKER.SHARE, new BigDecimal("0.1"))
                .execute()).rootCause().hasMessageContaining("shares add up to 1.1, not 1");
        assertThat(repository.modelInstance(instanceId).orElseThrow().parts()).isEqualTo(ON_BOARD_1);
    }

    @Test
    void aProfileNeedsAnEngineDeckCanDrive() {
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .update(MODEL_PROFILE)
                .set(MODEL_PROFILE.ENGINE, "VLLM")
                .execute()).isInstanceOf(DataAccessException.class);
    }
}
