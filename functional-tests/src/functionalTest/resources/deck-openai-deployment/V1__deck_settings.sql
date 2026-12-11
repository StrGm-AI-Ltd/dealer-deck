-- The OpenAI-compatible DECK's settings, as an installation's own migration inserts them. It fronts a fake provider on
-- the test network as a local server (D396), through Toxiproxy's provider proxy (DealerDeckStack.PROVIDER_PROXY_PORT),
-- pricing in US dollars.
INSERT INTO deck.deck_settings (server_type, currency, upstream_provider, upstream_base_url)
VALUES ('LOCAL', 'USD', 'fake', 'http://toxiproxy:8666/v1/');
