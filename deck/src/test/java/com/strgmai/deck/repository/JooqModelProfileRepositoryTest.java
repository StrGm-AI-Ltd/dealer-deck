package com.strgmai.deck.repository;

import static com.strgmai.deck.TestMemory.gib;
import static com.strgmai.deck.jooq.Tables.MODEL_DEFINITION;
import static com.strgmai.deck.jooq.Tables.MODEL_PROFILE;
import static com.strgmai.deck.jooq.Tables.PROFILE_PRICE;
import static com.strgmai.deck.model.Engine.LLAMA_CPP;
import static java.time.ZoneOffset.UTC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.model.LocalProfileNeeds;
import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.service.ModelProfileRepository;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.TokenPrices;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;
import org.jooq.conf.Settings;
import org.jooq.exception.DataAccessException;
import org.jooq.exception.IntegrityConstraintViolationException;
import org.jooq.types.YearToSecond;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** The server's profiles and their prices, as the deployment's migrations insert them, on a real PostgreSQL. */
class JooqModelProfileRepositoryTest {
    private static final Instant NOW = Instant.parse("2026-12-11T12:00:00Z");
    private static final Instant LAST_MONTH = Instant.parse("2026-11-01T00:00:00Z");
    private static final Instant NEXT_MONTH = Instant.parse("2027-01-01T00:00:00Z");
    private static final UUID QWEN_ID = UUID.fromString("019b0c2e-4f1a-7b3c-8d2e-1a2b3c4d5e6f");
    private static final String QWEN = "Qwen3-30B-A3B-Instruct-2507";
    /** A variant of the model, below it in the catalogue. */
    private static final UUID QWEN_FP8_ID = UUID.fromString("019b0c2e-4f1a-7b3c-8d2e-1a2b3c4d5e70");
    private static final String NEBIUS_QWEN = "nebius/Qwen/Qwen3-30B-A3B-Instruct-2507";
    private static final int CONTEXT_WINDOW = 262144;
    private static final String[] QWEN_CAPABILITIES = {"CODING", "TOOL_CALLING"};
    private static final TokenPrices NEBIUS_PRICES = new TokenPrices(0.1, 0.05, 0.3);
    /** How long a query may run in a test that checks that the query ends. */
    private static final int QUERY_TIME_LIMIT_SECONDS = 5;

    private final ModelProfileRepository repository = new JooqModelProfileRepository(
            TestDatabase.dslContext()
    );

    @BeforeEach
    void startFromAnEmptyDatabase() {
        TestDatabase.reset();
        TestDatabase.dslContext()
                .insertInto(MODEL_DEFINITION)
                .set(MODEL_DEFINITION.ID, QWEN_ID)
                .set(MODEL_DEFINITION.NAME, QWEN)
                .execute();
    }

    @Test
    void thereAreNoProfilesUntilTheDeploymentInsertsThem() {
        assertThat(repository.profilesOnOffer(NOW)).isEmpty();
    }

    @Test
    void aProfileWithAPriceInForceReadsBackWhole() {
        final var profileId = TestDatabase.dslContext()
                .insertInto(MODEL_PROFILE)
                .set(MODEL_PROFILE.NAME, NEBIUS_QWEN)
                .set(MODEL_PROFILE.MODEL_DEFINITION_ID, QWEN_ID)
                .set(MODEL_PROFILE.CONTEXT_WINDOW, CONTEXT_WINDOW)
                .set(MODEL_PROFILE.CAPABILITIES, QWEN_CAPABILITIES)
                .set(MODEL_PROFILE.LOADING_TIME, YearToSecond.valueOf(Duration.ofSeconds(90)))
                .set(MODEL_PROFILE.MAX_CONCURRENCY, 2)
                .set(MODEL_PROFILE.UPSTREAM_MODEL_NAME, "Qwen/Qwen3-30B-A3B-Instruct-2507")
                .returning(MODEL_PROFILE.ID)
                .fetchSingle()
                .getId();
        insertPrice(profileId, LAST_MONTH, NEBIUS_PRICES);

        assertThat(repository.profilesOnOffer(NOW))
                .containsExactly(
                        new ModelProfile(
                                new ModelProfileId(NEBIUS_QWEN),
                                new ModelName(QWEN),
                                CONTEXT_WINDOW,
                                Duration.ofSeconds(90),
                                2,
                                new ModelName("Qwen/Qwen3-30B-A3B-Instruct-2507"),
                                NEBIUS_PRICES,
                                null
                        )
                );
    }

    @Test
    void aProfileWithoutALoadStepOrALimitHasNeither() {
        insertPrice(insertProfile(NEBIUS_QWEN), LAST_MONTH, NEBIUS_PRICES);

        assertThat(repository.profilesOnOffer(NOW))
                .singleElement()
                .satisfies(profile -> {
                    assertThat(profile.loadingTime()).isNull();
                    assertThat(profile.maxConcurrency()).isNull();
                });
    }

    @Test
    void aLocalProfileReadsBackWithTheEngineAndMemoryItNeeds() {
        final var profileId = insertProfile("boards/qwen3-8b");
        TestDatabase.dslContext()
                .update(MODEL_PROFILE)
                .set(MODEL_PROFILE.ENGINE, "LLAMA_CPP")
                .set(MODEL_PROFILE.MEMORY_BYTES, 6L << 30)
                .where(MODEL_PROFILE.ID.eq(profileId))
                .execute();
        insertPrice(profileId, LAST_MONTH, NEBIUS_PRICES);
        insertPrice(insertProfile(NEBIUS_QWEN), LAST_MONTH, NEBIUS_PRICES);

        assertThat(repository.profilesOnOffer(NOW))
                .extracting(ModelProfile::localNeeds)
                .containsExactly(new LocalProfileNeeds(LLAMA_CPP, gib(6)), null);
    }

    @Test
    void aProfileWithoutAPriceIsNotOffered() {
        insertProfile(NEBIUS_QWEN);

        assertThat(repository.profilesOnOffer(NOW)).isEmpty();
        assertThat(repository.profileOnOffer(new ModelProfileId(NEBIUS_QWEN), NOW)).isEmpty();
    }

    @Test
    void aProfileWhosePriceStartsLaterIsOfferedFromThatDate() {
        insertPrice(insertProfile(NEBIUS_QWEN), NEXT_MONTH, NEBIUS_PRICES);

        assertThat(repository.profilesOnOffer(NOW)).isEmpty();
        assertThat(repository.profilesOnOffer(NEXT_MONTH))
                .extracting(ModelProfile::id)
                .containsExactly(new ModelProfileId(NEBIUS_QWEN));
    }

    @Test
    void thePriceInForceIsTheOneThatStartedLast() {
        final var profileId = insertProfile(NEBIUS_QWEN);
        final var lastMonthsPrices = new TokenPrices(0.2, 0.1, 0.6);
        final var nextMonthsPrices = new TokenPrices(0.05, 0.02, 0.15);
        insertPrice(
                profileId,
                Instant.parse("2026-10-01T00:00:00Z"),
                new TokenPrices(0.4, 0.2, 1.2)
        );
        insertPrice(profileId, LAST_MONTH, lastMonthsPrices);
        insertPrice(profileId, NEXT_MONTH, nextMonthsPrices);

        assertThat(repository.profileOnOffer(new ModelProfileId(NEBIUS_QWEN), NOW))
                .map(ModelProfile::prices)
                .contains(lastMonthsPrices);
        assertThat(repository.profileOnOffer(new ModelProfileId(NEBIUS_QWEN), NEXT_MONTH))
                .map(ModelProfile::prices)
                .contains(nextMonthsPrices);
    }

    @Test
    void aDisabledProfileIsNotOffered() {
        final var profileId = insertProfile(NEBIUS_QWEN);
        insertPrice(profileId, LAST_MONTH, NEBIUS_PRICES);

        TestDatabase.dslContext()
                .update(MODEL_PROFILE)
                .set(MODEL_PROFILE.STATE, "DISABLED")
                .where(MODEL_PROFILE.ID.eq(profileId))
                .execute();

        assertThat(repository.profilesOnOffer(NOW)).isEmpty();
    }

    /** A disabled definition can't be asked for, and neither can anything below it in the catalogue. */
    @Test
    void aProfileOfADisabledDefinitionOrOfOneBelowItIsNotOffered() {
        TestDatabase.dslContext()
                .insertInto(MODEL_DEFINITION)
                .set(MODEL_DEFINITION.ID, QWEN_FP8_ID)
                .set(MODEL_DEFINITION.NAME, QWEN + "-FP8")
                .set(MODEL_DEFINITION.PARENT_ID, QWEN_ID)
                .execute();
        insertPrice(insertProfile(NEBIUS_QWEN), LAST_MONTH, NEBIUS_PRICES);
        insertPrice(insertProfile(NEBIUS_QWEN + "-FP8", QWEN_FP8_ID), LAST_MONTH, NEBIUS_PRICES);

        setDefinitionState(QWEN_FP8_ID, "DISABLED");
        assertThat(repository.profilesOnOffer(NOW))
                .extracting(ModelProfile::id)
                .containsExactly(new ModelProfileId(NEBIUS_QWEN));

        setDefinitionState(QWEN_FP8_ID, "ACTIVE");
        setDefinitionState(QWEN_ID, "DISABLED");
        assertThat(repository.profilesOnOffer(NOW)).isEmpty();
        assertThat(repository.profileOnOffer(new ModelProfileId(NEBIUS_QWEN + "-FP8"), NOW))
                .isEmpty();
    }

    /**
     * A loop of parents is an error in the deployment's data. The database doesn't prevent it. A disabled definition in
     * such a loop still hides its profiles and those below it. The query still ends (#419).
     */
    @Test
    void aDisabledDefinitionInALoopOfParentsHidesTheLoopsProfilesAndTheQueryEnds() {
        final var llamaId = UUID.fromString("019b0c2e-4f1a-7b3c-8d2e-1a2b3c4d5e71");
        final var llamaFp8Id = UUID.fromString("019b0c2e-4f1a-7b3c-8d2e-1a2b3c4d5e72");
        TestDatabase.dslContext()
                .insertInto(MODEL_DEFINITION)
                .set(MODEL_DEFINITION.ID, llamaId)
                .set(MODEL_DEFINITION.NAME, "Llama-3.3-70B")
                .execute();
        TestDatabase.dslContext()
                .insertInto(MODEL_DEFINITION)
                .set(MODEL_DEFINITION.ID, llamaFp8Id)
                .set(MODEL_DEFINITION.NAME, "Llama-3.3-70B-FP8")
                .set(MODEL_DEFINITION.PARENT_ID, llamaId)
                .execute();
        TestDatabase.dslContext()
                .update(MODEL_DEFINITION)
                .set(MODEL_DEFINITION.PARENT_ID, llamaFp8Id)
                .where(MODEL_DEFINITION.ID.eq(llamaId))
                .execute();
        setDefinitionState(llamaId, "DISABLED");
        insertPrice(insertProfile(NEBIUS_QWEN), LAST_MONTH, NEBIUS_PRICES);
        insertPrice(
                insertProfile("nebius/llama-3.3-70b-fp8", llamaFp8Id),
                LAST_MONTH,
                NEBIUS_PRICES
        );
        // each query has a time limit, so one that never ends fails the test instead of hanging the build
        final var timedRepository = new JooqModelProfileRepository(TestDatabase.dslContext()
                .configuration()
                .derive(new Settings().withQueryTimeout(QUERY_TIME_LIMIT_SECONDS))
                .dsl());

        assertThat(timedRepository.profilesOnOffer(NOW))
                .extracting(ModelProfile::id)
                .containsExactly(new ModelProfileId(NEBIUS_QWEN));
        assertThat(timedRepository.profileOnOffer(new ModelProfileId(NEBIUS_QWEN), NOW))
                .isPresent();
        assertThat(
                timedRepository.profileOnOffer(new ModelProfileId("nebius/llama-3.3-70b-fp8"), NOW)
        )
                .isEmpty();
    }

    @Test
    void oneProfileIsFoundByItsName() {
        insertPrice(insertProfile("nebius/a"), LAST_MONTH, NEBIUS_PRICES);
        insertPrice(insertProfile("nebius/b"), LAST_MONTH, NEBIUS_PRICES);

        assertThat(repository.profileOnOffer(new ModelProfileId("nebius/b"), NOW))
                .map(ModelProfile::id)
                .contains(new ModelProfileId("nebius/b"));
        assertThat(repository.profileOnOffer(new ModelProfileId("nebius/c"), NOW)).isEmpty();
    }

    @Test
    void profilesComeByName() {
        insertPrice(insertProfile("nebius/b"), LAST_MONTH, NEBIUS_PRICES);
        insertPrice(insertProfile("nebius/a"), LAST_MONTH, NEBIUS_PRICES);

        assertThat(repository.profilesOnOffer(NOW))
                .extracting(ModelProfile::id)
                .containsExactly(new ModelProfileId("nebius/a"), new ModelProfileId("nebius/b"));
    }

    @Test
    void aProfilesDefinitionAndContextWindowNeverChange() {
        final var profileId = insertProfile(NEBIUS_QWEN);
        final var otherDefinitionId = UUID.fromString("019b0c2e-4f1a-7b3c-8d2e-1a2b3c4d5e70");
        TestDatabase.dslContext()
                .insertInto(MODEL_DEFINITION)
                .set(MODEL_DEFINITION.ID, otherDefinitionId)
                .set(MODEL_DEFINITION.NAME, "Llama-3.3-70B")
                .execute();

        assertThatThrownBy(() -> TestDatabase.dslContext()
                .update(MODEL_PROFILE)
                .set(MODEL_PROFILE.MODEL_DEFINITION_ID, otherDefinitionId)
                .where(MODEL_PROFILE.ID.eq(profileId))
                .execute())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("never change");
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .update(MODEL_PROFILE)
                .set(MODEL_PROFILE.CONTEXT_WINDOW, CONTEXT_WINDOW / 2)
                .where(MODEL_PROFILE.ID.eq(profileId))
                .execute())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("never change");
    }

    @Test
    void aProfilesOtherDetailsCanChange() {
        final var profileId = insertProfile(NEBIUS_QWEN);
        insertPrice(profileId, LAST_MONTH, NEBIUS_PRICES);

        TestDatabase.dslContext()
                .update(MODEL_PROFILE)
                .set(MODEL_PROFILE.MAX_CONCURRENCY, 4)
                .where(MODEL_PROFILE.ID.eq(profileId))
                .execute();

        assertThat(repository.profilesOnOffer(NOW))
                .extracting(ModelProfile::maxConcurrency)
                .containsExactly(4);
    }

    @Test
    void aProfileNamesOnlyKnownCapabilitiesAndHasAnEngineOnlyWithItsMemory() {
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .insertInto(MODEL_PROFILE)
                .set(MODEL_PROFILE.NAME, NEBIUS_QWEN)
                .set(MODEL_PROFILE.MODEL_DEFINITION_ID, QWEN_ID)
                .set(MODEL_PROFILE.CONTEXT_WINDOW, CONTEXT_WINDOW)
                .set(MODEL_PROFILE.UPSTREAM_MODEL_NAME, QWEN)
                .set(MODEL_PROFILE.CAPABILITIES, new String[] {"TELEPATHY"})
                .execute())
                .isInstanceOf(IntegrityConstraintViolationException.class);
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .insertInto(MODEL_PROFILE)
                .set(MODEL_PROFILE.NAME, NEBIUS_QWEN)
                .set(MODEL_PROFILE.MODEL_DEFINITION_ID, QWEN_ID)
                .set(MODEL_PROFILE.CONTEXT_WINDOW, CONTEXT_WINDOW)
                .set(MODEL_PROFILE.CAPABILITIES, QWEN_CAPABILITIES)
                .set(MODEL_PROFILE.UPSTREAM_MODEL_NAME, QWEN)
                .set(MODEL_PROFILE.ENGINE, "llama.cpp")
                .execute())
                .isInstanceOf(IntegrityConstraintViolationException.class);
    }

    @Test
    void aProfileStatesTheCapabilitiesItServesEvenWhenItServesNone() {
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .insertInto(MODEL_PROFILE)
                .set(MODEL_PROFILE.NAME, NEBIUS_QWEN)
                .set(MODEL_PROFILE.MODEL_DEFINITION_ID, QWEN_ID)
                .set(MODEL_PROFILE.CONTEXT_WINDOW, CONTEXT_WINDOW)
                .set(MODEL_PROFILE.UPSTREAM_MODEL_NAME, QWEN)
                .execute())
                .isInstanceOf(IntegrityConstraintViolationException.class);

        assertThat(TestDatabase.dslContext()
                .insertInto(MODEL_PROFILE)
                .set(MODEL_PROFILE.NAME, NEBIUS_QWEN)
                .set(MODEL_PROFILE.MODEL_DEFINITION_ID, QWEN_ID)
                .set(MODEL_PROFILE.CONTEXT_WINDOW, CONTEXT_WINDOW)
                .set(MODEL_PROFILE.CAPABILITIES, new String[] {})
                .set(MODEL_PROFILE.UPSTREAM_MODEL_NAME, QWEN)
                .execute())
                .isOne();
    }

    @Test
    void aProfilesNameIsUniqueOnTheServerIgnoringCase() {
        insertProfile(NEBIUS_QWEN);

        assertThatThrownBy(() -> insertProfile(NEBIUS_QWEN))
                .isInstanceOf(IntegrityConstraintViolationException.class);
        assertThatThrownBy(() -> insertProfile(NEBIUS_QWEN.toUpperCase(Locale.ROOT)))
                .isInstanceOf(IntegrityConstraintViolationException.class);
    }

    @Test
    void aDefinitionsNameIsUniqueIgnoringCase() {
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .insertInto(MODEL_DEFINITION)
                .set(MODEL_DEFINITION.ID, QWEN_FP8_ID)
                .set(MODEL_DEFINITION.NAME, QWEN.toLowerCase(Locale.ROOT))
                .execute())
                .isInstanceOf(IntegrityConstraintViolationException.class);
    }

    private static void setDefinitionState(
            final UUID definitionId,
            final String state
    ) {
        TestDatabase.dslContext()
                .update(MODEL_DEFINITION)
                .set(MODEL_DEFINITION.STATE, state)
                .where(MODEL_DEFINITION.ID.eq(definitionId))
                .execute();
    }

    /**
     * A profile's name goes unchanged into DEALER's headers and comment, so the database refuses a name in another form
     * (D432). The deployment's migrations insert the profiles, so each insert passes the check. A migration could drop
     * the check, since it runs as the same role. The record then still refuses the name when DECK reads it.
     */
    @Test
    void aProfileNameInAnotherFormIsRefused() {
        assertThatThrownBy(() -> insertProfile("boards/qwen 3"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("model_profile_name_has_placement_form");
        assertThatThrownBy(() -> insertProfile("boards/qwen3\n: dealer-placement server=boards"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("model_profile_name_has_placement_form");
        assertThat(insertProfile("nebius/Qwen/Qwen3-30B-A3B-Instruct-2507")).isNotNull();
    }

    /**
     * Names where PostgreSQL's regular expressions and Java's could differ: letters outside ASCII, line breaks, and the
     * limit's length.
     */
    static Stream<String> namesAtTheFormsEdges() {
        return Stream.of(
                "small-a",
                "Qwen3_8B",
                "qwen3:30b",
                "boards/qwen3.6-35b-a3b",
                "small a",
                "small=a",
                "-small-a",
                "boards\n",
                "boards\r",
                "\nboards",
                "small\u2028a",
                "qwén3",
                "Ｑwen3",
                "q".repeat(ModelProfileId.MAX_LENGTH),
                "q".repeat(ModelProfileId.MAX_LENGTH + 1)
        );
    }

    /**
     * The database's check and the record agree on each name, so DECK can read back every profile that the database
     * holds (D432). They state the form in two languages, so a change to one must be made to the other.
     */
    @ParameterizedTest
    @MethodSource("namesAtTheFormsEdges")
    void theDatabaseAndTheRecordAgreeOnEachName(final String name) {
        assertThat(theDatabaseStores(name)).isEqualTo(theRecordAccepts(name));
    }

    private static boolean theDatabaseStores(final String name) {
        try {
            insertProfile(name);
            return true;
        } catch (DataAccessException exception) {
            assertThat(exception).hasMessageContaining("model_profile_name_has_placement_form");
            return false;
        }
    }

    private static boolean theRecordAccepts(final String name) {
        try {
            new ModelProfileId(name);
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static UUID insertProfile(final String name) {
        return insertProfile(name, QWEN_ID);
    }

    private static UUID insertProfile(
            final String name,
            final UUID definitionId
    ) {
        return TestDatabase.dslContext()
                .insertInto(MODEL_PROFILE)
                .set(MODEL_PROFILE.NAME, name)
                .set(MODEL_PROFILE.MODEL_DEFINITION_ID, definitionId)
                .set(MODEL_PROFILE.CONTEXT_WINDOW, CONTEXT_WINDOW)
                .set(MODEL_PROFILE.CAPABILITIES, QWEN_CAPABILITIES)
                .set(MODEL_PROFILE.UPSTREAM_MODEL_NAME, QWEN)
                .returning(MODEL_PROFILE.ID)
                .fetchSingle()
                .getId();
    }

    private static void insertPrice(
            final UUID profileId,
            final Instant validFrom,
            final TokenPrices prices
    ) {
        TestDatabase.dslContext()
                .insertInto(PROFILE_PRICE)
                .set(PROFILE_PRICE.MODEL_PROFILE_ID, profileId)
                .set(PROFILE_PRICE.VALID_FROM, validFrom.atOffset(UTC))
                .set(PROFILE_PRICE.INPUT_PER_MILLION, BigDecimal.valueOf(prices.inputPerMTok()))
                .set(PROFILE_PRICE.CACHED_INPUT_PER_MILLION, BigDecimal.valueOf(prices.cachedInputPerMTok()))
                .set(PROFILE_PRICE.OUTPUT_PER_MILLION, BigDecimal.valueOf(prices.outputPerMTok()))
                .execute();
    }
}
