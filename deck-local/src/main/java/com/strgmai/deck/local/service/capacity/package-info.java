/**
 * The LOCAL server's view of its workers and the model instances on them, and where a new instance goes. The server's
 * lock guards it, as it guards the leases, and {@link com.strgmai.deck.local.service.capacity.LocalCapacity} takes that
 * lock in each of its methods: only it changes an instance, so nothing changes one without the lock.
 */
@NullMarked
package com.strgmai.deck.local.service.capacity;

import org.jspecify.annotations.NullMarked;
