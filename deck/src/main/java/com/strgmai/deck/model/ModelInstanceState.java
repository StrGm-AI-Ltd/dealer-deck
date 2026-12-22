package com.strgmai.deck.model;

import java.util.Set;

/** Where a model instance is in its life, from the lease that plans it to its end. */
public enum ModelInstanceState {
    /** A lease has chosen the instance's workers, and the instance waits for room. */
    PLANNED,
    STARTING,
    RUNNING,
    STOPPING,
    /** It has ended: its record is kept as long as a lease names it. */
    STOPPED;

    /** Whether an instance in this state may move to {@code next}, as the domain model's state machine allows. */
    public boolean canMoveTo(final ModelInstanceState next) {
        return nextStates().contains(next);
    }

    /** Whether an instance in this state can serve a lease: it runs, or it's on its way there. */
    public boolean canServe() {
        return switch (this) {
            case PLANNED, STARTING, RUNNING -> true;
            case STOPPING, STOPPED -> false;
        };
    }

    /**
     * Whether an instance in this state is on its way to running: planned or starting. A worker's reading of its free
     * memory may not yet count all the memory that the instance will take.
     */
    public boolean isBeforeRunning() {
        return switch (this) {
            case PLANNED, STARTING -> true;
            case RUNNING, STOPPING, STOPPED -> false;
        };
    }

    /**
     * The states that the domain model's state machine lets an instance in this state move to. A new state must name
     * its next states.
     */
    private Set<ModelInstanceState> nextStates() {
        return switch (this) {
            case PLANNED -> Set.of(STARTING);
            case STARTING -> Set.of(RUNNING, STOPPING, STOPPED);
            case RUNNING -> Set.of(STOPPING, STOPPED);
            case STOPPING -> Set.of(STOPPED);
            case STOPPED -> Set.of();
        };
    }
}
