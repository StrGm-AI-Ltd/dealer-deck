package com.strgmai.deck.repository;

import static com.strgmai.deck.jooq.Tables.DECK_SETTINGS;
import static com.strgmai.deck.model.ServerType.EXTERNAL;
import static com.strgmai.deck.model.ServerType.LOCAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.strgmai.deck.model.DeckSettings;
import com.strgmai.types.DeckServerId;
import java.net.URI;
import java.util.Currency;
import java.util.UUID;
import org.jooq.exception.DataAccessException;
import org.jooq.exception.IntegrityConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The server's settings, as the deployment's migrations insert them, on a real PostgreSQL. */
class DeckSettingsRepositoryTest {
    private static final UUID DEALERS_ID = UUID.fromString("019b0c2e-4f1a-7b3c-8d2e-1a2b3c4d5e6f");
    private static final String NEBIUS_URL = "https://api.tokenfactory.nebius.com/v1/";
    private static final String OMLX_URL = "http://127.0.0.1:9191/v1/";
    private static final long CATALOGUE_VERSION = 3;
    private static final long LEASE_LIST_VERSION = 7;

    private final JooqDeckSettingsRepository repository = new JooqDeckSettingsRepository(
            TestDatabase.dslContext()
    );

    @BeforeEach
    void startFromAnEmptyDatabase() {
        TestDatabase.reset();
    }

    @Test
    void thereAreNoSettingsUntilTheDeploymentInsertsThem() {
        assertThat(repository.settings()).isEmpty();
    }

    @Test
    void anExternalServersSettingsReadBackWhole() {
        TestDatabase.dslContext()
                .insertInto(DECK_SETTINGS)
                .set(DECK_SETTINGS.SERVER_TYPE, "EXTERNAL")
                .set(DECK_SETTINGS.CURRENCY, "USD")
                .set(DECK_SETTINGS.DECK_SERVER_ID, DEALERS_ID)
                .set(DECK_SETTINGS.CATALOGUE_VERSION, CATALOGUE_VERSION)
                .set(DECK_SETTINGS.LEASE_LIST_VERSION, LEASE_LIST_VERSION)
                .set(DECK_SETTINGS.UPSTREAM_PROVIDER, "nebius")
                .set(DECK_SETTINGS.UPSTREAM_BASE_URL, NEBIUS_URL)
                .execute();

        assertThat(repository.settings())
                .contains(
                        new DeckSettings(
                                EXTERNAL,
                                Currency.getInstance("USD"),
                                new DeckServerId(DEALERS_ID),
                                CATALOGUE_VERSION,
                                LEASE_LIST_VERSION,
                                "nebius",
                                URI.create(NEBIUS_URL)
                        )
                );
    }

    @Test
    void aLocalServersSettingsHaveNoProviderAndMayLackDealersId() {
        insertLocal("GBP");

        assertThat(repository.settings())
                .contains(
                        new DeckSettings(
                                LOCAL,
                                Currency.getInstance("GBP"),
                                null,
                                null,
                                null,
                                null,
                                null
                        )
                );
    }

    @Test
    void aServerHasOneRowOfSettings() {
        insertLocal("USD");

        assertThatThrownBy(() -> insertLocal("EUR"))
                .isInstanceOf(IntegrityConstraintViolationException.class);
    }

    /** D396: until the local DECK server (#160), a LOCAL server may front a model server on the operator's machines. */
    @Test
    void aLocalServerMayFrontAModelServerWithItsAddress() {
        TestDatabase.dslContext()
                .insertInto(DECK_SETTINGS)
                .set(DECK_SETTINGS.SERVER_TYPE, "LOCAL")
                .set(DECK_SETTINGS.CURRENCY, "USD")
                .set(DECK_SETTINGS.UPSTREAM_PROVIDER, "omlx")
                .set(DECK_SETTINGS.UPSTREAM_BASE_URL, OMLX_URL)
                .execute();

        assertThat(repository.settings())
                .contains(
                        new DeckSettings(
                                LOCAL,
                                Currency.getInstance("USD"),
                                null,
                                null,
                                null,
                                "omlx",
                                URI.create(OMLX_URL)
                        )
                );
    }

    @Test
    void aLocalServerHasAProviderOnlyWithItsAddress() {
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .insertInto(DECK_SETTINGS)
                .set(DECK_SETTINGS.SERVER_TYPE, "LOCAL")
                .set(DECK_SETTINGS.CURRENCY, "USD")
                .set(DECK_SETTINGS.UPSTREAM_PROVIDER, "omlx")
                .execute())
                .isInstanceOf(IntegrityConstraintViolationException.class);
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .insertInto(DECK_SETTINGS)
                .set(DECK_SETTINGS.SERVER_TYPE, "LOCAL")
                .set(DECK_SETTINGS.CURRENCY, "USD")
                .set(DECK_SETTINGS.UPSTREAM_BASE_URL, OMLX_URL)
                .execute())
                .isInstanceOf(IntegrityConstraintViolationException.class);
    }

    @Test
    void anExternalServerHasItsProviderAndItsAddress() {
        assertThatThrownBy(() -> insert("EXTERNAL", "USD"))
                .isInstanceOf(IntegrityConstraintViolationException.class);
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .insertInto(DECK_SETTINGS)
                .set(DECK_SETTINGS.SERVER_TYPE, "EXTERNAL")
                .set(DECK_SETTINGS.CURRENCY, "USD")
                .set(DECK_SETTINGS.UPSTREAM_PROVIDER, "nebius")
                .execute())
                .isInstanceOf(IntegrityConstraintViolationException.class);
    }

    @Test
    void aServersTypeAndCurrencyNeverChange() {
        insertLocal("USD");

        assertThatThrownBy(() -> TestDatabase.dslContext()
                .update(DECK_SETTINGS)
                .set(DECK_SETTINGS.SERVER_TYPE, "EXTERNAL")
                .execute())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("never change");
        assertThatThrownBy(() -> TestDatabase.dslContext()
                .update(DECK_SETTINGS)
                .set(DECK_SETTINGS.CURRENCY, "EUR")
                .execute())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("never change");
    }

    @Test
    void dealersIdAndTheVersionsCanChange() {
        insertLocal("USD");

        TestDatabase.dslContext()
                .update(DECK_SETTINGS)
                .set(DECK_SETTINGS.DECK_SERVER_ID, DEALERS_ID)
                .set(DECK_SETTINGS.CATALOGUE_VERSION, CATALOGUE_VERSION)
                .execute();

        assertThat(repository.settings())
                .map(DeckSettings::deckServerId)
                .contains(new DeckServerId(DEALERS_ID));
    }

    @Test
    void anUnknownTypeOrABadCurrencyIsRefused() {
        assertThatThrownBy(() -> insert("REMOTE", "USD"))
                .isInstanceOf(IntegrityConstraintViolationException.class);
        assertThatThrownBy(() -> insert("LOCAL", "usd"))
                .isInstanceOf(IntegrityConstraintViolationException.class);
    }

    private static void insertLocal(final String currency) {
        insert("LOCAL", currency);
    }

    private static void insert(final String serverType, final String currency) {
        TestDatabase.dslContext()
                .insertInto(DECK_SETTINGS)
                .set(DECK_SETTINGS.SERVER_TYPE, serverType)
                .set(DECK_SETTINGS.CURRENCY, currency)
                .execute();
    }
}
