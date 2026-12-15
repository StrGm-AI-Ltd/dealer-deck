-- The LOCAL DECK server's settings, as an installation's own migration inserts them: it runs models on its workers'
-- boards, pricing in US dollars.
INSERT INTO deck.deck_settings (server_type, currency)
VALUES ('LOCAL', 'USD');
