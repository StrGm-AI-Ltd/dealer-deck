package com.strgmai.dealer.ui.model;

import java.util.List;

/**
 * DEALER's state at one moment: its sessions, the lease requests in its queue, its recent evictions (oldest first), and
 * its clients. The DEALER API marks none of their fields required. So a field that the API may leave out is nullable
 * here. Counts are the exception: they are zero when the API leaves them out.
 */
public record DealerSnapshot(
        List<SessionSnapshot> sessions,
        List<LeaseRequestSnapshot> queue,
        List<Eviction> evictions,
        List<ConfiguredClient> clients
) {}
