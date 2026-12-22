-- The OpenAI-compatible DECK's settings, as an installation's own migration inserts them. This DECK is a local server
-- (D396) that forwards requests to a fake provider on the test network. The DECK reaches the provider through
-- Toxiproxy's provider proxy (DealerDeckStack.PROVIDER_PROXY_PORT). The DECK's prices are in US dollars.
INSERT INTO deck.deck_settings (server_type, currency, upstream_provider, upstream_base_url)
VALUES ('LOCAL', 'USD', 'fake', 'http://toxiproxy:8666/v1/');
