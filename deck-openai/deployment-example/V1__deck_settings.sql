-- An example of a deployment's own migration, for the Nebius DECK server in demo.sh and local runs: its settings, as
-- the domain model's deck_settings has them. A real deployment keeps its migrations in a private repository.
INSERT INTO deck.deck_settings (server_type, currency, upstream_provider, upstream_base_url)
VALUES ('EXTERNAL', 'USD', 'nebius', 'https://api.tokenfactory.nebius.com/v1/');
