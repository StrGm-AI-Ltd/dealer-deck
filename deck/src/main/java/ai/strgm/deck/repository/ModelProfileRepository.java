package ai.strgm.deck.repository;

import static ai.strgm.deck.jooq.Tables.MODEL_DEFINITION;
import static ai.strgm.deck.jooq.Tables.MODEL_PROFILE;
import static ai.strgm.deck.jooq.Tables.PROFILE_PRICE;
import static ai.strgm.util.Nulls.mapNullable;
import static java.time.ZoneOffset.UTC;
import static org.jooq.impl.DSL.noCondition;
import static org.jooq.impl.DSL.selectOne;

import ai.strgm.deck.model.ModelProfile;
import ai.strgm.types.ModelName;
import ai.strgm.types.ProfileId;
import ai.strgm.types.TokenPrices;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.types.YearToSecond;
import org.springframework.stereotype.Repository;

/**
 * The server's model profiles, which the deployment's own migrations insert. A profile is on offer while it's active
 * and has a price in force: the one that started last.
 */
@Repository
public class ModelProfileRepository {
    private static final String ACTIVE = "ACTIVE";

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
            final ProfileId profileId,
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
        return dslContext.select(MODEL_PROFILE.NAME, MODEL_DEFINITION.NAME, MODEL_PROFILE.CONTEXT_WINDOW, MODEL_PROFILE.LOADING_TIME,
                        MODEL_PROFILE.MAX_CONCURRENCY, MODEL_PROFILE.UPSTREAM_MODEL_NAME, PROFILE_PRICE.INPUT_PER_MILLION,
                        PROFILE_PRICE.CACHED_INPUT_PER_MILLION, PROFILE_PRICE.OUTPUT_PER_MILLION)
                .from(MODEL_PROFILE)
                .join(MODEL_DEFINITION).on(MODEL_DEFINITION.ID.eq(MODEL_PROFILE.MODEL_DEFINITION_ID))
                .join(PROFILE_PRICE).on(PROFILE_PRICE.MODEL_PROFILE_ID.eq(MODEL_PROFILE.ID), PROFILE_PRICE.VALID_FROM.le(inForceAt))
                .where(MODEL_PROFILE.STATE.eq(ACTIVE), condition)
                // the price in force is the one that started last
                .andNotExists(selectOne()
                        .from(laterPrice)
                        .where(laterPrice.MODEL_PROFILE_ID.eq(MODEL_PROFILE.ID), laterPrice.VALID_FROM.gt(PROFILE_PRICE.VALID_FROM),
                                laterPrice.VALID_FROM.le(inForceAt)))
                .orderBy(MODEL_PROFILE.NAME)
                .fetch(ModelProfileRepository::modelProfile);
    }

    // TODO(#104): money amounts with the server's currency, instead of doubles
    private static ModelProfile modelProfile(final Record profile) {
        return new ModelProfile(
                new ProfileId(profile.get(MODEL_PROFILE.NAME)),
                new ModelName(profile.get(MODEL_DEFINITION.NAME)),
                profile.get(MODEL_PROFILE.CONTEXT_WINDOW),
                mapNullable(profile.get(MODEL_PROFILE.LOADING_TIME), YearToSecond::toDuration),
                profile.get(MODEL_PROFILE.MAX_CONCURRENCY),
                new ModelName(profile.get(MODEL_PROFILE.UPSTREAM_MODEL_NAME)),
                new TokenPrices(profile.get(PROFILE_PRICE.INPUT_PER_MILLION).doubleValue(),
                        profile.get(PROFILE_PRICE.CACHED_INPUT_PER_MILLION).doubleValue(),
                        profile.get(PROFILE_PRICE.OUTPUT_PER_MILLION).doubleValue())
        );
    }
}
