package ai.strgm.deck.repository;

import static ai.strgm.deck.jooq.Tables.DECK_SETTINGS;
import static ai.strgm.util.Nulls.mapNullable;

import ai.strgm.deck.jooq.tables.records.DeckSettingsRecord;
import ai.strgm.deck.model.DeckSettings;
import ai.strgm.deck.model.ServerType;
import ai.strgm.types.DeckServerId;
import java.net.URI;
import java.util.Currency;
import java.util.Optional;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

/** The server's settings: one row, which the deployment's own migrations insert. */
@Repository
public class DeckSettingsRepository {
    private final DSLContext dslContext;

    public DeckSettingsRepository(final DSLContext dslContext) {
        this.dslContext = dslContext;
    }

    /** The server's settings, or nothing until the deployment's migrations have inserted them. */
    public Optional<DeckSettings> settings() {
        return dslContext.selectFrom(DECK_SETTINGS)
                .fetchOptional()
                .map(DeckSettingsRepository::deckSettings);
    }

    private static DeckSettings deckSettings(final DeckSettingsRecord settings) {
        return new DeckSettings(
                ServerType.valueOf(settings.getServerType()),
                Currency.getInstance(settings.getCurrency()),
                mapNullable(settings.getDeckServerId(), DeckServerId::new),
                settings.getCatalogueVersion(),
                settings.getLeaseListVersion(),
                settings.getUpstreamProvider(),
                mapNullable(settings.getUpstreamBaseUrl(), URI::create)
        );
    }
}
