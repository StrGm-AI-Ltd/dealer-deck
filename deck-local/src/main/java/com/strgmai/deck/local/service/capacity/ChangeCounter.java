package com.strgmai.deck.local.service.capacity;

/**
 * Numbers the changes to the LOCAL server's view of its instances, so reconciliation can tell which ones changed after it
 * read their records: a fencing token. Not thread-safe: only {@link LocalCapacity} and its instances use it, under the
 * server's lock, which {@code LocalCapacity} takes.
 */
final class ChangeCounter {
    private long lastChange;

    /** The number of a new change. */
    long next() {
        return ++lastChange;
    }

    /** The number of the latest change. */
    long last() {
        return lastChange;
    }
}
