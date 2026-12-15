package com.strgmai.deck.controller;

import com.strgmai.deck.api.model.DeckState;
import com.strgmai.deck.api.model.Lease;
import com.strgmai.deck.api.model.LeaseRequest;
import com.strgmai.deck.api.model.Leases;
import com.strgmai.deck.api.model.ModelProfiles;
import com.strgmai.deck.api.server.LeasesApi;
import com.strgmai.deck.api.server.MetricsApi;
import com.strgmai.deck.api.server.ModelProfilesApi;
import com.strgmai.deck.mapper.DeckApiMapper;
import com.strgmai.deck.service.DeckServer;
import com.strgmai.types.LeaseId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.SessionRef;
import java.net.URI;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** Implements the interfaces generated from the DECK OpenAPI document (D99, D102). */
@RestController
public class DeckApiController implements ModelProfilesApi, LeasesApi, MetricsApi {
    private final DeckServer server;

    public DeckApiController(final DeckServer server) {
        this.server = server;
    }

    @Override
    public ResponseEntity<ModelProfiles> getModelProfiles() {
        return ResponseEntity.ok(DeckApiMapper.modelProfiles(server.modelProfiles()));
    }

    @Override
    public ResponseEntity<Lease> acquireLease(final LeaseRequest leaseRequest) {
        final var acquisition = server.acquireLease(
                leaseRequest.getProfileId(),
                leaseRequest.getSessionRef()
        );
        final var lease = DeckApiMapper.lease(acquisition.lease());
        return acquisition.created() ? ResponseEntity.created(URI.create("/leases/" + lease.getId())).body(lease) : ResponseEntity.ok(lease);
    }

    @Override
    public ResponseEntity<Leases> listLeases(
            final @Nullable ModelProfileId profileId,
            final @Nullable SessionRef sessionRef
    ) {
        final var leases = server.leases(profileId, sessionRef).stream()
                .map(DeckApiMapper::lease)
                .toList();
        return ResponseEntity.ok(new Leases(leases));
    }

    @Override
    public ResponseEntity<Lease> getLease(final LeaseId leaseId) {
        return ResponseEntity.ok(DeckApiMapper.lease(server.lease(leaseId)));
    }

    @Override
    public ResponseEntity<Void> releaseLease(final LeaseId leaseId) {
        server.releaseLease(leaseId);
        return ResponseEntity.noContent().build();
    }

    @Override
    public ResponseEntity<Lease> evictLease(final LeaseId leaseId) {
        return ResponseEntity.ok(DeckApiMapper.lease(server.evictLease(leaseId)));
    }

    @Override
    public ResponseEntity<DeckState> getDeckState() {
        return ResponseEntity.ok(DeckApiMapper.deckState(server.state()));
    }
}
