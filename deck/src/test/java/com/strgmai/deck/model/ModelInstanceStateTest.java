package com.strgmai.deck.model;

import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPED;
import static com.strgmai.deck.model.ModelInstanceState.STOPPING;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** An instance moves only as the domain model's state machine allows. */
class ModelInstanceStateTest {
    private static final Map<ModelInstanceState, Set<ModelInstanceState>> ALLOWED = Map.of(
            PLANNED, Set.of(STARTING),
            STARTING, Set.of(RUNNING, STOPPING, STOPPED),
            RUNNING, Set.of(STOPPING, STOPPED),
            STOPPING, Set.of(STOPPED),
            STOPPED, Set.of());

    @Test
    void everyStateMovesOnlyWhereTheStateMachineAllows() {
        Arrays.stream(ModelInstanceState.values())
                .forEach(
                        from -> Arrays.stream(ModelInstanceState.values()).forEach(to -> assertThat(from.canMoveTo(to)).as("%s to %s", from, to).isEqualTo(ALLOWED.getOrDefault(from, Set.of()).contains(to)))
                );
    }

    @Test
    void anInstanceCanServeALeaseWhileItRunsOrIsOnItsWayThere() {
        assertThat(Arrays.stream(ModelInstanceState.values())
                .filter(ModelInstanceState::canServe)
                .toList())
                .containsExactlyInAnyOrder(PLANNED, STARTING, RUNNING);
    }

    @Test
    void anInstanceIsBeforeRunningWhilePlannedOrStarting() {
        assertThat(Arrays.stream(ModelInstanceState.values())
                .filter(ModelInstanceState::isBeforeRunning)
                .toList())
                .containsExactlyInAnyOrder(PLANNED, STARTING);
    }
}
