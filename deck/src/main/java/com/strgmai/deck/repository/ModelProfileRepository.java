package com.strgmai.deck.repository;

import static com.strgmai.deck.jooq.Tables.MODEL_DEFINITION;
import static com.strgmai.deck.jooq.Tables.MODEL_PROFILE;
import static com.strgmai.deck.jooq.Tables.PROFILE_PRICE;
import static com.strgmai.util.Nulls.mapNullable;
import static java.time.ZoneOffset.UTC;
import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.name;
import static org.jooq.impl.DSL.noCondition;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.selectOne;
import static org.jooq.impl.DSL.table;

import com.strgmai.deck.model.Engine;
import com.strgmai.deck.model.LifecycleState;
import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.TokenPrices;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.types.YearToSecond;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Repository;

/**
 * The server's model profiles, which the deployment's own migrations insert. A profile is on offer while it's active,
 * its definition is neither disabled nor below a disabled one, and it has a price in force: the one that started last.
 */
@Repository
public class ModelProfileRepository {
    private static final String ACTIVE = LifecycleState.ACTIVE.name();
    private static final String DISABLED = LifecycleState.DISABLED.name();
    /** The definitions whose profiles aren't offered: the disabled ones, and every one below a disabled one. */
    private static final String UNAVAILABLE_DEFINITION = "unavailable_definition";
    private static final String ID = "id";

    private final DSLContext dslContext;

    public ModelProfileRepository(final DSLContext dslContext) {
        this.dslContext = dslContext;
    }

    /** The profiles on offer at {@code at}, by name. */
    public List<ModelProfile> profilesOnOffer(final Instant at) {
        return profilesOnOffer(at, noCondition());
    }

    /** Profile {@code profileId}, if it's on offer at {@code at}. */
    public Optional<ModelProfile> profileOnOffer(
            final ModelProfileId profileId,
            final Instant at
    ) {
        return profilesOnOffer(at, MODEL_PROFILE.NAME.eq(profileId.value())).stream()
                .findFirst();
    }

    private List<ModelProfile> profilesOnOffer(
            final Instant at,
            final Condition condition
    ) {
        final var inForceAt = at.atOffset(UTC);
        final var laterPrice = PROFILE_PRICE.as("later_price");
        final var childDefinition = MODEL_DEFINITION.as("child_definition");
        final var unavailableDefinitionId = field(name(UNAVAILABLE_DEFINITION, ID), UUID.class);
        final var unavailableDefinition = name(UNAVAILABLE_DEFINITION).fields(ID).as(select(MODEL_DEFINITION.ID)
                .from(MODEL_DEFINITION)
                .where(MODEL_DEFINITION.STATE.eq(DISABLED))
                // UNION drops the definitions found already, so a loop of parents ends the recursion (#419)
                .union(select(childDefinition.ID)
                        .from(childDefinition)
                        .join(table(name(UNAVAILABLE_DEFINITION)))
                        .on(childDefinition.PARENT_ID.eq(unavailableDefinitionId))));
        return dslContext.withRecursive(unavailableDefinition)
                .select(MODEL_PROFILE.NAME, MODEL_DEFINITION.NAME, MODEL_PROFILE.CONTEXT_WINDOW, MODEL_PROFILE.LOADING_TIME,
                        MODEL_PROFILE.MAX_CONCURRENCY, MODEL_PROFILE.UPSTREAM_MODEL_NAME, MODEL_PROFILE.ENGINE, MODEL_PROFILE.MEMORY_BYTES, PROFILE_PRICE.INPUT_PER_MILLION,
                        PROFILE_PRICE.CACHED_INPUT_PER_MILLION, PROFILE_PRICE.OUTPUT_PER_MILLION)
                .from(MODEL_PROFILE)
                .join(MODEL_DEFINITION).on(MODEL_DEFINITION.ID.eq(MODEL_PROFILE.MODEL_DEFINITION_ID))
                .join(PROFILE_PRICE).on(PROFILE_PRICE.MODEL_PROFILE_ID.eq(MODEL_PROFILE.ID), PROFILE_PRICE.VALID_FROM.le(inForceAt))
                .where(MODEL_PROFILE.STATE.eq(ACTIVE), condition)
                .andNotExists(selectOne()
                        .from(unavailableDefinition)
                        .where(unavailableDefinitionId.eq(MODEL_PROFILE.MODEL_DEFINITION_ID)))
                // the price in force is the one that started last
                .andNotExists(selectOne()
                        .from(laterPrice)
                        .where(laterPrice.MODEL_PROFILE_ID.eq(MODEL_PROFILE.ID), laterPrice.VALID_FROM.gt(PROFILE_PRICE.VALID_FROM),
                                laterPrice.VALID_FROM.le(inForceAt)))
                .orderBy(MODEL_PROFILE.NAME)
                .fetch(ModelProfileRepository::modelProfile);
    }

    /** A LOCAL profile's engine and memory, which the database keeps set together; null on the EXTERNAL server. */
    private static @Nullable LocalProfileNeeds localNeeds(final Record profile) {
        final var engine = profile.get(MODEL_PROFILE.ENGINE);
        return engine == null ? null : new LocalProfileNeeds(Engine.valueOf(engine), profile.get(MODEL_PROFILE.MEMORY_BYTES));
    }

    // TODO(#104): money amounts with the server's currency, instead of doubles
    private static ModelProfile modelProfile(final Record profile) {
        return new ModelProfile(
                new ModelProfileId(profile.get(MODEL_PROFILE.NAME)),
                new ModelName(profile.get(MODEL_DEFINITION.NAME)),
                profile.get(MODEL_PROFILE.CONTEXT_WINDOW),
                mapNullable(profile.get(MODEL_PROFILE.LOADING_TIME), YearToSecond::toDuration),
                profile.get(MODEL_PROFILE.MAX_CONCURRENCY),
                new ModelName(profile.get(MODEL_PROFILE.UPSTREAM_MODEL_NAME)),
                new TokenPrices(profile.get(PROFILE_PRICE.INPUT_PER_MILLION).doubleValue(),
                        profile.get(PROFILE_PRICE.CACHED_INPUT_PER_MILLION).doubleValue(),
                        profile.get(PROFILE_PRICE.OUTPUT_PER_MILLION).doubleValue()),
                localNeeds(profile)
        );
    }
}
