package com.strgmai.deck.repository;

import static com.strgmai.deck.jooq.Tables.MODEL_INSTANCE;
import static com.strgmai.deck.jooq.Tables.MODEL_INSTANCE_WORKER;
import static com.strgmai.deck.jooq.Tables.MODEL_PROFILE;
import static com.strgmai.util.Nulls.mapNullable;
import static java.time.ZoneOffset.UTC;
import static org.jooq.impl.DSL.multiset;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.val;

import com.strgmai.deck.model.InstancePart;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.InstanceId;
import com.strgmai.types.ProfileId;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;

/**
 * The model instances DECK starts on its workers. DECK records each one before it starts it, so it finds them again
 * after a restart, and moves it through its states only as the domain model's state machine allows.
 */
@Repository
public class ModelInstanceRepository {
    private static final Logger log = LoggerFactory.getLogger(ModelInstanceRepository.class);

    private final DSLContext dslContext;

    public ModelInstanceRepository(final DSLContext dslContext) {
        this.dslContext = dslContext;
    }

    /**
     * Records instance {@code instanceId} of profile {@code profileId} as PLANNED, with its part on each of its workers,
     * in one transaction. Its parts' shares must add up to 1.
     */
    public ModelInstance plan(
            final InstanceId instanceId,
            final ProfileId profileId,
            final List<InstancePart> parts,
            final Instant at
    ) {
        dslContext.transaction(configuration -> {
            final var transaction = configuration.dsl();
            final var modelProfileId = transaction.select(MODEL_PROFILE.ID)
                    .from(MODEL_PROFILE)
                    .where(MODEL_PROFILE.NAME.eq(profileId.value()))
                    .fetchOptional(MODEL_PROFILE.ID)
                    .orElseThrow(() -> new IllegalArgumentException("No model profile " + profileId));
            transaction.insertInto(MODEL_INSTANCE)
                    .set(MODEL_INSTANCE.ID, instanceId.value())
                    .set(MODEL_INSTANCE.MODEL_PROFILE_ID, modelProfileId)
                    .set(MODEL_INSTANCE.STATE, ModelInstanceState.PLANNED.name())
                    .set(MODEL_INSTANCE.CREATED_AT, at.atOffset(UTC))
                    .execute();
            parts.forEach(part -> transaction.insertInto(MODEL_INSTANCE_WORKER)
                    .set(MODEL_INSTANCE_WORKER.MODEL_INSTANCE_ID, instanceId.value())
                    .set(MODEL_INSTANCE_WORKER.WORKER_ID, part.workerId().value())
                    .set(MODEL_INSTANCE_WORKER.MEMORY_BYTES, part.memoryBytes())
                    .set(MODEL_INSTANCE_WORKER.SHARE, BigDecimal.valueOf(part.share()))
                    .execute());
        });
        log.debug("Planned instance {} of {} on {} workers", instanceId, profileId, parts.size());
        return instance(instanceId).orElseThrow();
    }

    /** Instance {@code instanceId}, if DECK has a record of it. */
    public Optional<ModelInstance> instance(final InstanceId instanceId) {
        return instances(MODEL_INSTANCE.ID.eq(instanceId.value())).stream()
                .findFirst();
    }

    /** Every instance that hasn't stopped, the oldest first. */
    public List<ModelInstance> liveInstances() {
        return instances(MODEL_INSTANCE.STATE.ne(ModelInstanceState.STOPPED.name()));
    }

    private List<ModelInstance> instances(final Condition condition) {
        final var parts = multiset(select(MODEL_INSTANCE_WORKER.WORKER_ID, MODEL_INSTANCE_WORKER.MEMORY_BYTES, MODEL_INSTANCE_WORKER.SHARE)
                .from(MODEL_INSTANCE_WORKER)
                .where(MODEL_INSTANCE_WORKER.MODEL_INSTANCE_ID.eq(MODEL_INSTANCE.ID))
                .orderBy(MODEL_INSTANCE_WORKER.SHARE.desc(), MODEL_INSTANCE_WORKER.WORKER_ID))
                .convertFrom(partRows -> partRows.map(partRow -> new InstancePart(new WorkerId(partRow.value1()), partRow.value2(),
                        partRow.value3().doubleValue())));
        return dslContext.select(MODEL_INSTANCE.ID, MODEL_PROFILE.NAME, MODEL_INSTANCE.STATE, MODEL_INSTANCE.ADDRESS, MODEL_INSTANCE.CREATED_AT,
                        MODEL_INSTANCE.LAST_USED_AT, MODEL_INSTANCE.STOPPED_AT, parts)
                .from(MODEL_INSTANCE)
                .join(MODEL_PROFILE).on(MODEL_PROFILE.ID.eq(MODEL_INSTANCE.MODEL_PROFILE_ID))
                .where(condition)
                .orderBy(MODEL_INSTANCE.CREATED_AT, MODEL_INSTANCE.ID)
                .fetch(instanceRow -> new ModelInstance(
                        new InstanceId(instanceRow.get(MODEL_INSTANCE.ID)),
                        new ProfileId(instanceRow.get(MODEL_PROFILE.NAME)),
                        ModelInstanceState.valueOf(instanceRow.get(MODEL_INSTANCE.STATE)),
                        instanceRow.get(MODEL_INSTANCE.ADDRESS),
                        instanceRow.get(MODEL_INSTANCE.CREATED_AT).toInstant(),
                        mapNullable(instanceRow.get(MODEL_INSTANCE.LAST_USED_AT), OffsetDateTime::toInstant),
                        mapNullable(instanceRow.get(MODEL_INSTANCE.STOPPED_AT), OffsetDateTime::toInstant),
                        instanceRow.get(parts)
                ));
    }

    /**
     * Moves instance {@code instanceId} from {@code from} to {@code to}, if it's still in {@code from}; a STOPPED one
     * records {@code at} as when it stopped. False if it wasn't in {@code from}, e.g. because something else moved it
     * first. Throws if the state machine doesn't allow the move.
     */
    public boolean moveTo(
            final InstanceId instanceId,
            final ModelInstanceState from,
            final ModelInstanceState to,
            final Instant at
    ) {
        if (!from.canMoveTo(to)) {
            throw new IllegalArgumentException("A model instance can't move from " + from + " to " + to);
        }
        final var moved = dslContext.update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.STATE, to.name())
                .set(MODEL_INSTANCE.STOPPED_AT, stoppedAt(to, at))
                .where(MODEL_INSTANCE.ID.eq(instanceId.value()), MODEL_INSTANCE.STATE.eq(from.name()))
                .execute() == 1;
        log.debug("Instance {} {} from {} to {}", instanceId, moved ? "moved" : "wasn't moved, not being", from, to);
        return moved;
    }

    private static Field<OffsetDateTime> stoppedAt(
            final ModelInstanceState to,
            final Instant at
    ) {
        return to == ModelInstanceState.STOPPED ? val(at.atOffset(UTC)) : MODEL_INSTANCE.STOPPED_AT;
    }

    /** Records where instance {@code instanceId}'s inference server answers, once a worker has started it. False if there's no such instance. */
    public boolean recordAddress(
            final InstanceId instanceId,
            final String address
    ) {
        final var recorded = dslContext.update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.ADDRESS, address)
                .where(MODEL_INSTANCE.ID.eq(instanceId.value()))
                .execute() == 1;
        log.debug("Instance {}'s address {}", instanceId, recorded ? "recorded" : "not recorded: no such instance");
        return recorded;
    }

    /** Records that a lease used instance {@code instanceId} at {@code at}. False if there's no such instance. */
    public boolean markUsed(
            final InstanceId instanceId,
            final Instant at
    ) {
        return dslContext.update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.LAST_USED_AT, at.atOffset(UTC))
                .where(MODEL_INSTANCE.ID.eq(instanceId.value()))
                .execute() == 1;
    }
}
