package com.strgmai.deck.repository;

import static com.strgmai.deck.jooq.Tables.DECK_SETTINGS;
import static com.strgmai.util.Nulls.mapNullable;

import com.strgmai.deck.jooq.tables.records.DeckSettingsRecord;
import com.strgmai.deck.model.DeckSettings;
import com.strgmai.deck.model.ServerType;
import com.strgmai.deck.service.DeckSettingsRepository;
import com.strgmai.types.DeckServerId;
import java.net.URI;
import java.util.Currency;
import java.util.Optional;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

/** The {@link DeckSettingsRepository} on PostgreSQL, through jOOQ. */
@Repository
public class JooqDeckSettingsRepository implements DeckSettingsRepository {
    private final DSLContext dslContext;

    public JooqDeckSettingsRepository(final DSLContext dslContext) {
        this.dslContext = dslContext;
    }

    @Override
    public Optional<DeckSettings> settings() {
        return dslContext.selectFrom(DECK_SETTINGS)
                .fetchOptional()
                .map(JooqDeckSettingsRepository::deckSettings);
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
