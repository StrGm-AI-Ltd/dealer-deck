package com.strgmai.deck.service;

import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPED;
import static java.util.Comparator.comparing;

import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.service.ModelInstanceRepository;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * An in-memory {@link ModelInstanceRepository}, for the services' unit tests. It keeps the database's rules:
 * <ul>
 * <li>a move happens only from the state that the caller expects, and only as the state machine allows;</li>
 * <li>RUNNING is recorded only with an address;</li>
 * <li>only a PLANNED instance is forgotten.</li>
 * </ul>
 * {@code ModelInstanceRepositoryContract} holds both repositories to these rules. Unlike the database, the fake doesn't
 * check a plan's parts or its profile. The fake is thread-safe, because a service's background work calls it too. A
 * test may extend it to make one call fail.
 */
public class FakeModelInstanceRepository implements ModelInstanceRepository {
    /** The database's order: the oldest first, then by id, as PostgreSQL orders UUIDs. */
    private static final Comparator<ModelInstance> OLDEST_FIRST =
            comparing(ModelInstance::createdAt)
                    .thenComparing(instance -> instance.id().value().toString());

    private final Map<ModelInstanceId, ModelInstance> instancesById = new HashMap<>();

    @Override
    public synchronized ModelInstance plan(
            final ModelInstanceId instanceId,
            final ModelProfileId profileId,
            final List<ModelInstancePart> parts,
            final Instant at
    ) {
        if (instancesById.containsKey(instanceId)) {
            throw new IllegalStateException("Instance " + instanceId + " is recorded already");
        }
        final var planned = new ModelInstance(
                instanceId,
                profileId,
                PLANNED,
                null,
                at,
                null,
                null,
                parts
        );
        instancesById.put(instanceId, planned);
        return planned;
    }

    @Override
    public synchronized Optional<ModelInstance> modelInstance(final ModelInstanceId instanceId) {
        return Optional.ofNullable(instancesById.get(instanceId));
    }

    @Override
    public synchronized List<ModelInstance> liveModelInstances() {
        return instancesById.values().stream()
                .filter(instance -> instance.state() != STOPPED)
                .sorted(OLDEST_FIRST)
                .toList();
    }

    @Override
    public synchronized boolean forgetPlannedModelInstance(final ModelInstanceId instanceId) {
        final var instance = instancesById.get(instanceId);
        if (instance == null || instance.state() != PLANNED) {
            return false;
        }
        instancesById.remove(instanceId);
        return true;
    }

    @Override
    public synchronized boolean changeModelInstanceState(
            final ModelInstanceId instanceId,
            final ModelInstanceState from,
            final ModelInstanceState to,
            final Instant at
    ) {
        if (!from.canMoveTo(to)) {
            throw new IllegalArgumentException(
                    "A model instance can't move from %s to %s".formatted(from, to)
            );
        }
        if (to == RUNNING) {
            throw new IllegalArgumentException(
                    "A running model instance has an address: "
                            + "record it with markModelInstanceRunning"
            );
        }
        final var instance = instancesById.get(instanceId);
        if (instance == null || instance.state() != from) {
            return false;
        }
        final var stoppedAt = to == STOPPED ? at : instance.stoppedAt();
        instancesById.put(instanceId, changed(
                instance,
                to,
                instance.address(),
                instance.lastUsedAt(),
                stoppedAt
        ));
        return true;
    }

    @Override
    public synchronized boolean markModelInstanceRunning(
            final ModelInstanceId instanceId,
            final InferenceServerAddress address
    ) {
        final var instance = instancesById.get(instanceId);
        if (instance == null || instance.state() != STARTING) {
            return false;
        }
        instancesById.put(instanceId, changed(
                instance,
                RUNNING,
                address,
                instance.lastUsedAt(),
                instance.stoppedAt()
        ));
        return true;
    }

    @Override
    public synchronized boolean markModelInstanceUsed(
            final ModelInstanceId instanceId,
            final Instant at
    ) {
        final var instance = instancesById.get(instanceId);
        if (instance == null || instance.state() == STOPPED) {
            return false;
        }
        instancesById.put(instanceId, changed(
                instance,
                instance.state(),
                instance.address(),
                at,
                instance.stoppedAt()
        ));
        return true;
    }

    private static ModelInstance changed(
            final ModelInstance instance,
            final ModelInstanceState state,
            final @Nullable InferenceServerAddress address,
            final @Nullable Instant lastUsedAt,
            final @Nullable Instant stoppedAt
    ) {
        return new ModelInstance(
                instance.id(),
                instance.profileId(),
                state,
                address,
                instance.createdAt(),
                lastUsedAt,
                stoppedAt,
                instance.parts()
        );
    }
}
