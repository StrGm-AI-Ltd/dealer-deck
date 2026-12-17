package com.strgmai.deck.repository;

import static com.strgmai.deck.jooq.Tables.MODEL_INSTANCE;
import static com.strgmai.deck.jooq.Tables.MODEL_INSTANCE_WORKER;
import static com.strgmai.deck.jooq.Tables.MODEL_PROFILE;
import static com.strgmai.deck.model.ModelInstanceState.PLANNED;
import static com.strgmai.deck.model.ModelInstanceState.RUNNING;
import static com.strgmai.deck.model.ModelInstanceState.STARTING;
import static com.strgmai.deck.model.ModelInstanceState.STOPPED;
import static com.strgmai.util.Nulls.mapNullable;
import static java.time.ZoneOffset.UTC;
import static org.jooq.impl.DSL.multiset;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.val;

import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.deck.service.ModelInstanceRepository;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.MemoryBytes;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.Share;
import com.strgmai.worker.api.model.InstanceRole;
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

/** The {@link ModelInstanceRepository} on PostgreSQL, through jOOQ. */
@Repository
public class JooqModelInstanceRepository implements ModelInstanceRepository {
    private static final Logger log = LoggerFactory.getLogger(JooqModelInstanceRepository.class);

    private final DSLContext dslContext;

    public JooqModelInstanceRepository(final DSLContext dslContext) {
        this.dslContext = dslContext;
    }

    @Override
    public ModelInstance plan(
            final ModelInstanceId instanceId,
            final ModelProfileId profileId,
            final List<ModelInstancePart> parts,
            final Instant at
    ) {
        dslContext.transaction(configuration -> {
            final var transactionDsl = configuration.dsl();
            final var modelProfileId = transactionDsl.select(MODEL_PROFILE.ID)
                    .from(MODEL_PROFILE)
                    .where(MODEL_PROFILE.NAME.eq(profileId.value()))
                    .fetchOptional(MODEL_PROFILE.ID)
                    .orElseThrow(() -> new IllegalArgumentException("No model profile " + profileId));
            transactionDsl.insertInto(MODEL_INSTANCE)
                    .set(MODEL_INSTANCE.ID, instanceId.value())
                    .set(MODEL_INSTANCE.MODEL_PROFILE_ID, modelProfileId)
                    .set(MODEL_INSTANCE.STATE, PLANNED.name())
                    .set(MODEL_INSTANCE.CREATED_AT, at.atOffset(UTC))
                    .execute();
            parts.forEach(part -> transactionDsl.insertInto(MODEL_INSTANCE_WORKER)
                    .set(MODEL_INSTANCE_WORKER.MODEL_INSTANCE_ID, instanceId.value())
                    .set(MODEL_INSTANCE_WORKER.WORKER_ID, part.workerId().value())
                    .set(MODEL_INSTANCE_WORKER.ROLE, part.role().name())
                    .set(MODEL_INSTANCE_WORKER.MEMORY_BYTES, part.memoryBytes().value())
                    .set(MODEL_INSTANCE_WORKER.SHARE, BigDecimal.valueOf(part.share().value()))
                    .execute());
        });
        log.debug("Planned instance {} of {} on {} workers", instanceId, profileId, parts.size());
        return modelInstance(instanceId).orElseThrow();
    }

    @Override
    public Optional<ModelInstance> modelInstance(final ModelInstanceId instanceId) {
        return modelInstances(MODEL_INSTANCE.ID.eq(instanceId.value())).stream()
                .findFirst();
    }

    @Override
    public List<ModelInstance> liveModelInstances() {
        return modelInstances(MODEL_INSTANCE.STATE.ne(STOPPED.name()));
    }

    private List<ModelInstance> modelInstances(final Condition condition) {
        final var parts = multiset(select(MODEL_INSTANCE_WORKER.WORKER_ID, MODEL_INSTANCE_WORKER.ROLE, MODEL_INSTANCE_WORKER.MEMORY_BYTES,
                        MODEL_INSTANCE_WORKER.SHARE)
                .from(MODEL_INSTANCE_WORKER)
                // no ORDER BY: jOOQ aggregates these rows into JSON, whose input order PostgreSQL leaves unspecified, so
                // ModelInstance orders its parts itself
                .where(MODEL_INSTANCE_WORKER.MODEL_INSTANCE_ID.eq(MODEL_INSTANCE.ID)))
                .convertFrom(partRows -> partRows.map(partRow -> new ModelInstancePart(
                        new WorkerId(partRow.value1()),
                        InstanceRole.valueOf(partRow.value2()),
                        new MemoryBytes(partRow.value3()),
                        new Share(partRow.value4().doubleValue())
                )));
        return dslContext.select(MODEL_INSTANCE.ID, MODEL_PROFILE.NAME, MODEL_INSTANCE.STATE, MODEL_INSTANCE.ADDRESS, MODEL_INSTANCE.CREATED_AT,
                        MODEL_INSTANCE.LAST_USED_AT, MODEL_INSTANCE.STOPPED_AT, parts)
                .from(MODEL_INSTANCE)
                .join(MODEL_PROFILE).on(MODEL_PROFILE.ID.eq(MODEL_INSTANCE.MODEL_PROFILE_ID))
                .where(condition)
                .orderBy(MODEL_INSTANCE.CREATED_AT, MODEL_INSTANCE.ID)
                .fetch(instanceRow -> new ModelInstance(
                        new ModelInstanceId(instanceRow.get(MODEL_INSTANCE.ID)),
                        new ModelProfileId(instanceRow.get(MODEL_PROFILE.NAME)),
                        ModelInstanceState.valueOf(instanceRow.get(MODEL_INSTANCE.STATE)),
                        mapNullable(instanceRow.get(MODEL_INSTANCE.ADDRESS), InferenceServerAddress::new),
                        instanceRow.get(MODEL_INSTANCE.CREATED_AT).toInstant(),
                        mapNullable(instanceRow.get(MODEL_INSTANCE.LAST_USED_AT), OffsetDateTime::toInstant),
                        mapNullable(instanceRow.get(MODEL_INSTANCE.STOPPED_AT), OffsetDateTime::toInstant),
                        instanceRow.get(parts)
                ));
    }

    @Override
    public boolean forgetPlannedModelInstance(final ModelInstanceId instanceId) {
        final var forgotten = dslContext.deleteFrom(MODEL_INSTANCE)
                .where(MODEL_INSTANCE.ID.eq(instanceId.value()), MODEL_INSTANCE.STATE.eq(PLANNED.name()))
                .execute() == 1;
        log.debug(
                "Instance {} {}",
                instanceId,
                forgotten ? "forgotten before it started" : "not forgotten: it isn't PLANNED"
        );
        return forgotten;
    }

    @Override
    public boolean changeModelInstanceState(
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
                    "A running model instance has an address: record it with markModelInstanceRunning"
            );
        }
        final var moved = dslContext.update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.STATE, to.name())
                .set(MODEL_INSTANCE.STOPPED_AT, stoppedAt(to, at))
                .where(MODEL_INSTANCE.ID.eq(instanceId.value()), MODEL_INSTANCE.STATE.eq(from.name()))
                .execute() == 1;
        log.debug(
                "Instance {}: {} to {} {}",
                instanceId,
                from,
                to,
                moved ? "done" : "not done: it wasn't " + from
        );
        return moved;
    }

    private static Field<OffsetDateTime> stoppedAt(final ModelInstanceState to, final Instant at) {
        return to == STOPPED ? val(at.atOffset(UTC)) : MODEL_INSTANCE.STOPPED_AT;
    }

    @Override
    public boolean markModelInstanceRunning(
            final ModelInstanceId instanceId,
            final InferenceServerAddress address
    ) {
        final var marked = dslContext.update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.STATE, RUNNING.name())
                .set(MODEL_INSTANCE.ADDRESS, address.value())
                .where(MODEL_INSTANCE.ID.eq(instanceId.value()), MODEL_INSTANCE.STATE.eq(STARTING.name()))
                .execute() == 1;
        log.debug(
                "Instance {} {}",
                instanceId,
                marked ? "is running at " + address : "isn't marked running: it isn't STARTING"
        );
        return marked;
    }

    @Override
    public boolean markModelInstanceUsed(final ModelInstanceId instanceId, final Instant at) {
        return dslContext.update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.LAST_USED_AT, at.atOffset(UTC))
                .where(MODEL_INSTANCE.ID.eq(instanceId.value()), MODEL_INSTANCE.STATE.ne(STOPPED.name()))
                .execute() == 1;
    }
}
