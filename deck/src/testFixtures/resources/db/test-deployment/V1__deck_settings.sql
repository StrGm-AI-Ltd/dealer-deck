-- A test deployment's settings: an EXTERNAL server, pricing in US dollars.
INSERT INTO deck.deck_settings (server_type, currency, upstream_provider, upstream_base_url)
VALUES ('EXTERNAL', 'USD', 'test-provider', 'http://localhost/v1/');
