package com.strgmai.deck.repository;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPED;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static com.strgmai.worker.api.model.InstanceRole.MAIN;
import static java.util.UUID.randomUUID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.service.ModelInstanceRepository;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.Share;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * What every {@link ModelInstanceRepository} does, the database's and the services' fake alike. So a service tested on
 * the fake behaves the same on the database. The contract holds the rules that the LOCAL server relies on.
 */
abstract class ModelInstanceRepositoryContract {
    static final Instant NOW = Instant.parse("2026-12-11T12:00:00Z");
    static final Instant LATER = Instant.parse("2026-12-11T12:05:00Z");
    static final ModelProfileId PROFILE_ID = new ModelProfileId("boards/qwen4-35b-a3b");
    static final WorkerId BOARD_1 = new WorkerId(
            UUID.fromString("019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1")
    );
    private static final List<ModelInstancePart> ON_BOARD_1 = List.of(
            new ModelInstancePart(BOARD_1, MAIN, gib(12), Share.WHOLE)
    );
    private static final InferenceServerAddress ADDRESS = new InferenceServerAddress(
            "192.0.2.11:20000"
    );

    /**
     * The repository under test, with no instances, knowing profile {@link #PROFILE_ID} and worker {@link #BOARD_1}.
     */
    abstract ModelInstanceRepository repository();

    private static ModelInstanceId newInstanceId() {
        return new ModelInstanceId(randomUUID());
    }

    private ModelInstanceId plan(final Instant at) {
        return repository().plan(newInstanceId(), PROFILE_ID, ON_BOARD_1, at).id();
    }

    private boolean move(
            final ModelInstanceId instanceId,
            final ModelInstanceState from,
            final ModelInstanceState to
    ) {
        return repository().changeModelInstanceState(instanceId, from, to, NOW);
    }

    private ModelInstance recorded(final ModelInstanceId instanceId) {
        return repository().modelInstance(instanceId).orElseThrow();
    }

    @Test
    void aPlannedInstanceReadsBackWithTheIdItWasGiven() {
        final var instanceId = newInstanceId();

        final var planned = repository().plan(instanceId, PROFILE_ID, ON_BOARD_1, NOW);

        final var expected = new ModelInstance(
                instanceId,
                PROFILE_ID,
                PLANNED,
                null,
                NOW,
                null,
                null,
                ON_BOARD_1
        );
        assertThat(planned).isEqualTo(expected);
        assertThat(repository().modelInstance(instanceId)).contains(expected);
    }

    @Test
    void aSecondPlanWithTheSameIdIsRefused() {
        final var instanceId = newInstanceId();
        repository().plan(instanceId, PROFILE_ID, ON_BOARD_1, NOW);

        assertThatThrownBy(() -> repository().plan(instanceId, PROFILE_ID, ON_BOARD_1, LATER))
                .isInstanceOf(RuntimeException.class);
        assertThat(repository().liveModelInstances()).hasSize(1);
    }

    @Test
    void anInstanceMovesOnlyFromTheStateTheCallerExpects() {
        final var instanceId = plan(NOW);

        assertThat(move(instanceId, STARTING, STOPPING)).isFalse();
        assertThat(move(instanceId, PLANNED, STARTING)).isTrue();
        assertThat(move(instanceId, PLANNED, STARTING)).isFalse();
        assertThat(move(newInstanceId(), PLANNED, STARTING)).isFalse();
        assertThat(recorded(instanceId).state()).isEqualTo(STARTING);
    }

    @Test
    void aMoveTheStateMachineDoesntAllowOrToRunningIsRefused() {
        final var instanceId = plan(NOW);

        assertThatThrownBy(() -> move(instanceId, PLANNED, STOPPING))
                .isInstanceOf(IllegalArgumentException.class);
        move(instanceId, PLANNED, STARTING);
        assertThatThrownBy(() -> move(instanceId, STARTING, RUNNING))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anInstanceIsMarkedRunningWithItsAddressOnlyWhileStarting() {
        final var instanceId = plan(NOW);

        assertThat(repository().markModelInstanceRunning(instanceId, ADDRESS)).isFalse();
        move(instanceId, PLANNED, STARTING);
        assertThat(repository().markModelInstanceRunning(instanceId, ADDRESS)).isTrue();

        final var running = recorded(instanceId);
        assertThat(running.state()).isEqualTo(RUNNING);
        assertThat(running.address()).isEqualTo(ADDRESS);
    }

    @Test
    void aStoppedInstanceRecordsWhenItStoppedAndIsntLive() {
        final var instanceId = plan(NOW);
        move(instanceId, PLANNED, STARTING);

        repository().changeModelInstanceState(instanceId, STARTING, STOPPED, LATER);

        assertThat(recorded(instanceId).stoppedAt()).isEqualTo(LATER);
        assertThat(repository().liveModelInstances()).isEmpty();
    }

    @Test
    void liveInstancesComeTheOldestFirst() {
        final var later = plan(LATER);
        final var earlier = plan(NOW);

        assertThat(repository().liveModelInstances())
                .extracting(ModelInstance::id)
                .containsExactly(earlier, later);
    }

    @Test
    void onlyAPlannedInstanceIsForgotten() {
        final var planned = plan(NOW);
        final var starting = plan(NOW);
        move(starting, PLANNED, STARTING);

        assertThat(repository().forgetPlannedModelInstance(planned)).isTrue();
        assertThat(repository().forgetPlannedModelInstance(starting)).isFalse();
        assertThat(repository().forgetPlannedModelInstance(newInstanceId())).isFalse();
        assertThat(repository().liveModelInstances())
                .extracting(ModelInstance::id)
                .containsExactly(starting);
    }

    @Test
    void onlyAnInstanceThatHasntStoppedIsMarkedUsed() {
        final var live = plan(NOW);
        final var stopped = plan(NOW);
        move(stopped, PLANNED, STARTING);
        move(stopped, STARTING, STOPPED);

        assertThat(repository().markModelInstanceUsed(live, LATER)).isTrue();
        assertThat(repository().markModelInstanceUsed(stopped, LATER)).isFalse();
        assertThat(repository().markModelInstanceUsed(newInstanceId(), LATER)).isFalse();
        assertThat(recorded(live).lastUsedAt()).isEqualTo(LATER);
    }
}
