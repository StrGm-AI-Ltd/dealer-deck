package com.strgmai.deck.local.service.capacity;

/**
 * The work under way on a model instance, one at a time: reconciliation leaves the instance to it, and it isn't stopped to
 * make room meanwhile.
 */
enum InstanceOperation {
    /** Its start: its record, its worker's start and the wait for it to run, or, if it fails, its stop. */
    START,
    /** A wait for a start that reconciliation found under way, for a lease that uses the instance. */
    WAIT_FOR_START,
    /** Its stop, to make room for another instance on its worker. */
    STOP_TO_MAKE_ROOM
}
