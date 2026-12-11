package com.strgmai.deck.repository;

import static com.strgmai.deck.jooq.Tables.MODEL_INSTANCE;
import static com.strgmai.deck.jooq.Tables.MODEL_INSTANCE_WORKER;
import static com.strgmai.deck.jooq.Tables.MODEL_PROFILE;
import static com.strgmai.util.Nulls.mapNullable;
import static java.time.ZoneOffset.UTC;
import static org.jooq.impl.DSL.multiset;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.val;

import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.deck.model.WorkerId;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ProfileId;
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

/**
 * The model instances DECK starts on its workers. DECK records each one before it starts it, so it finds them again
 * after a restart, and moves it through its states only as the domain model's state machine allows, and only from the
 * state the caller expects, so two moves can't both succeed.
 */
@Repository
public class ModelInstanceRepository {
    private static final Logger log = LoggerFactory.getLogger(ModelInstanceRepository.class);
    /**
     * Runs the checks on an instance's parts now. They wait for the end of the transaction, so that all of an instance's
     * parts are in first, and a caller's transaction would otherwise put them off until it commits.
     */
    private static final String CHECK_PARTS_NOW = "SET CONSTRAINTS deck.model_instance_parts, deck.model_instance_worker_parts IMMEDIATE";
    /** Makes the checks on an instance's parts wait for the end of the transaction again, for the next instance in it. */
    private static final String DEFER_PART_CHECKS = "SET CONSTRAINTS deck.model_instance_parts, deck.model_instance_worker_parts DEFERRED";

    private final DSLContext dslContext;

    public ModelInstanceRepository(final DSLContext dslContext) {
        this.dslContext = dslContext;
    }

    /**
     * Records a new instance of profile {@code profileId} as PLANNED, with its part on each of its workers, and returns
     * it with the id the database made for it. Its parts need exactly one MAIN part, and shares that add up to 1: the
     * database checks both before this returns, even inside a caller's transaction.
     */
    public ModelInstance plan(
            final ProfileId profileId,
            final List<ModelInstancePart> parts,
            final Instant at
    ) {
        final var instanceId = dslContext.transactionResult(configuration -> {
            final var transactionDsl = configuration.dsl();
            final var modelProfileId = transactionDsl.select(MODEL_PROFILE.ID)
                    .from(MODEL_PROFILE)
                    .where(MODEL_PROFILE.NAME.eq(profileId.value()))
                    .fetchOptional(MODEL_PROFILE.ID)
                    .orElseThrow(() -> new IllegalArgumentException("No model profile " + profileId));
            final var newId = transactionDsl.insertInto(MODEL_INSTANCE)
                    .set(MODEL_INSTANCE.MODEL_PROFILE_ID, modelProfileId)
                    .set(MODEL_INSTANCE.STATE, ModelInstanceState.PLANNED.name())
                    .set(MODEL_INSTANCE.CREATED_AT, at.atOffset(UTC))
                    .returning(MODEL_INSTANCE.ID)
                    .fetchSingle()
                    .getId();
            parts.forEach(part -> transactionDsl.insertInto(MODEL_INSTANCE_WORKER)
                    .set(MODEL_INSTANCE_WORKER.MODEL_INSTANCE_ID, newId)
                    .set(MODEL_INSTANCE_WORKER.WORKER_ID, part.workerId().value())
                    .set(MODEL_INSTANCE_WORKER.ROLE, part.role().name())
                    .set(MODEL_INSTANCE_WORKER.MEMORY_BYTES, part.memoryBytes())
                    .set(MODEL_INSTANCE_WORKER.SHARE, BigDecimal.valueOf(part.share().value()))
                    .execute());
            transactionDsl.execute(CHECK_PARTS_NOW);
            // immediate checks would stay so for the rest of a caller's transaction, and refuse its next instance at once,
            // before its parts are in
            transactionDsl.execute(DEFER_PART_CHECKS);
            return new ModelInstanceId(newId);
        });
        log.debug("Planned instance {} of {} on {} workers", instanceId, profileId, parts.size());
        return instance(instanceId).orElseThrow();
    }

    /** Instance {@code instanceId}, if DECK has a record of it. */
    public Optional<ModelInstance> instance(final ModelInstanceId instanceId) {
        return instances(MODEL_INSTANCE.ID.eq(instanceId.value())).stream()
                .findFirst();
    }

    /** Every instance that hasn't stopped, the oldest first. */
    public List<ModelInstance> liveInstances() {
        return instances(MODEL_INSTANCE.STATE.ne(ModelInstanceState.STOPPED.name()));
    }

    private List<ModelInstance> instances(final Condition condition) {
        final var parts = multiset(select(MODEL_INSTANCE_WORKER.WORKER_ID, MODEL_INSTANCE_WORKER.ROLE, MODEL_INSTANCE_WORKER.MEMORY_BYTES,
                        MODEL_INSTANCE_WORKER.SHARE)
                .from(MODEL_INSTANCE_WORKER)
                .where(MODEL_INSTANCE_WORKER.MODEL_INSTANCE_ID.eq(MODEL_INSTANCE.ID))
                // the MAIN part first, then the helpers, the largest share first
                .orderBy(MODEL_INSTANCE_WORKER.ROLE.desc(), MODEL_INSTANCE_WORKER.SHARE.desc(), MODEL_INSTANCE_WORKER.WORKER_ID))
                .convertFrom(partRows -> partRows.map(partRow -> new ModelInstancePart(new WorkerId(partRow.value1()),
                        InstanceRole.valueOf(partRow.value2()), partRow.value3(), new Share(partRow.value4().doubleValue()))));
        return dslContext.select(MODEL_INSTANCE.ID, MODEL_PROFILE.NAME, MODEL_INSTANCE.STATE, MODEL_INSTANCE.ADDRESS, MODEL_INSTANCE.CREATED_AT,
                        MODEL_INSTANCE.LAST_USED_AT, MODEL_INSTANCE.STOPPED_AT, parts)
                .from(MODEL_INSTANCE)
                .join(MODEL_PROFILE).on(MODEL_PROFILE.ID.eq(MODEL_INSTANCE.MODEL_PROFILE_ID))
                .where(condition)
                .orderBy(MODEL_INSTANCE.CREATED_AT, MODEL_INSTANCE.ID)
                .fetch(instanceRow -> new ModelInstance(
                        new ModelInstanceId(instanceRow.get(MODEL_INSTANCE.ID)),
                        new ProfileId(instanceRow.get(MODEL_PROFILE.NAME)),
                        ModelInstanceState.valueOf(instanceRow.get(MODEL_INSTANCE.STATE)),
                        mapNullable(instanceRow.get(MODEL_INSTANCE.ADDRESS), InferenceServerAddress::new),
                        instanceRow.get(MODEL_INSTANCE.CREATED_AT).toInstant(),
                        mapNullable(instanceRow.get(MODEL_INSTANCE.LAST_USED_AT), OffsetDateTime::toInstant),
                        mapNullable(instanceRow.get(MODEL_INSTANCE.STOPPED_AT), OffsetDateTime::toInstant),
                        instanceRow.get(parts)
                ));
    }

    /**
     * Forgets instance {@code instanceId} and its parts if it's still PLANNED, as when its lease ends before it starts.
     * False if it isn't PLANNED, or doesn't exist.
     */
    public boolean forgetPlanned(final ModelInstanceId instanceId) {
        final var forgotten = dslContext.deleteFrom(MODEL_INSTANCE)
                .where(MODEL_INSTANCE.ID.eq(instanceId.value()), MODEL_INSTANCE.STATE.eq(ModelInstanceState.PLANNED.name()))
                .execute() == 1;
        log.debug("Instance {} {}", instanceId, forgotten ? "forgotten before it started" : "not forgotten: it isn't PLANNED");
        return forgotten;
    }

    /**
     * Moves instance {@code instanceId} from {@code from} to {@code to}, if it's still in {@code from}; a STOPPED one
     * records {@code at} as when it stopped. False if it wasn't in {@code from}, e.g. because something else moved it
     * first. Throws if the state machine doesn't allow the move, or for RUNNING, which {@link #markRunning} records.
     */
    public boolean moveTo(
            final ModelInstanceId instanceId,
            final ModelInstanceState from,
            final ModelInstanceState to,
            final Instant at
    ) {
        if (!from.canMoveTo(to)) {
            throw new IllegalArgumentException("A model instance can't move from " + from + " to " + to);
        }
        if (to == ModelInstanceState.RUNNING) {
            throw new IllegalArgumentException("A running model instance has an address: record it with markRunning");
        }
        final var moved = dslContext.update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.STATE, to.name())
                .set(MODEL_INSTANCE.STOPPED_AT, stoppedAt(to, at))
                .where(MODEL_INSTANCE.ID.eq(instanceId.value()), MODEL_INSTANCE.STATE.eq(from.name()))
                .execute() == 1;
        log.debug("Instance {}: {} to {} {}", instanceId, from, to, moved ? "done" : "not done: it wasn't " + from);
        return moved;
    }

    private static Field<OffsetDateTime> stoppedAt(final ModelInstanceState to, final Instant at) {
        return to == ModelInstanceState.STOPPED ? val(at.atOffset(UTC)) : MODEL_INSTANCE.STOPPED_AT;
    }

    /**
     * Records that instance {@code instanceId} is running, with the address its main part answers at, as the worker's
     * program reports it, if it's still STARTING. False if it isn't, e.g. because it's been stopped meanwhile.
     */
    public boolean markRunning(
            final ModelInstanceId instanceId,
            final InferenceServerAddress address
    ) {
        final var marked = dslContext.update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.STATE, ModelInstanceState.RUNNING.name())
                .set(MODEL_INSTANCE.ADDRESS, address.value())
                .where(MODEL_INSTANCE.ID.eq(instanceId.value()), MODEL_INSTANCE.STATE.eq(ModelInstanceState.STARTING.name()))
                .execute() == 1;
        log.debug("Instance {} {}", instanceId, marked ? "is running at " + address : "isn't marked running: it isn't STARTING");
        return marked;
    }

    /** Records that a lease used instance {@code instanceId} at {@code at}. False if it has stopped, or doesn't exist. */
    public boolean markUsed(final ModelInstanceId instanceId, final Instant at) {
        return dslContext.update(MODEL_INSTANCE)
                .set(MODEL_INSTANCE.LAST_USED_AT, at.atOffset(UTC))
                .where(MODEL_INSTANCE.ID.eq(instanceId.value()), MODEL_INSTANCE.STATE.ne(ModelInstanceState.STOPPED.name()))
                .execute() == 1;
    }
}
