package com.strgmai.deck.model;

/** Where a model instance is in its life, from the lease that plans it to its end. */
public enum ModelInstanceState {
    /** A lease has chosen its workers, and it waits for room. */
    PLANNED,
    STARTING,
    RUNNING,
    STOPPING,
    /** It has ended: its record is kept as long as a lease names it. */
    STOPPED;

    /** Whether an instance in this state may move to {@code next}, as the domain model's state machine allows. */
    public boolean canMoveTo(final ModelInstanceState next) {
        return switch (this) {
            case PLANNED -> next == STARTING;
            case STARTING -> next == RUNNING || next == STOPPING || next == STOPPED;
            case RUNNING -> next == STOPPING || next == STOPPED;
            case STOPPING -> next == STOPPED;
            case STOPPED -> false;
        };
    }
}
