package com.strgmai.deck.repository;

import static com.strgmai.deck.jooq.Tables.DECK_SETTINGS;
import static com.strgmai.util.Nulls.mapNullable;

import com.strgmai.deck.jooq.tables.records.DeckSettingsRecord;
import com.strgmai.deck.model.DeckSettings;
import com.strgmai.deck.model.ServerType;
import com.strgmai.types.DeckServerId;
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
