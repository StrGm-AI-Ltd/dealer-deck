-- The OpenAI-compatible DECK's settings, as an installation's own migration inserts them. It fronts a fake provider on
-- the test network as a local server (--deck.upstream.implementation=local), pricing in US dollars.
INSERT INTO deck.deck_settings (server_type, currency) VALUES ('LOCAL', 'USD');
