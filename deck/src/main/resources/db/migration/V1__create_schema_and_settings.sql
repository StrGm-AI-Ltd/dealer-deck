-- DECK's own schema, and the server's settings (the domain model's deck_settings).
-- IF NOT EXISTS: jOOQ's code generation migrates its container with Flyway set to the `deck` schema, which then
-- creates the schema itself before this script runs. DECK's Flyway keeps its history in `public`.
CREATE SCHEMA IF NOT EXISTS deck;

-- One row per server, which the deployment's own migrations insert. Its type, its currency and, for an EXTERNAL
-- server, its provider never change.
CREATE TABLE deck.deck_settings (
    id                 boolean PRIMARY KEY DEFAULT true CHECK (id),
    server_type        text    NOT NULL CHECK (server_type IN ('LOCAL', 'EXTERNAL')),
    currency           char(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    deck_server_id     uuid,
    catalogue_version  bigint,
    lease_list_version bigint,
    upstream_provider  text,
    upstream_base_url  text,
    -- an EXTERNAL server has a provider and its address; a LOCAL one has neither
    CHECK ((server_type = 'EXTERNAL' AND upstream_provider IS NOT NULL AND upstream_base_url IS NOT NULL)
        OR (server_type = 'LOCAL' AND upstream_provider IS NULL AND upstream_base_url IS NULL))
);

CREATE FUNCTION deck.keep_settings_fixed() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.server_type IS DISTINCT FROM OLD.server_type
            OR NEW.currency IS DISTINCT FROM OLD.currency
            OR NEW.upstream_provider IS DISTINCT FROM OLD.upstream_provider THEN
        RAISE EXCEPTION 'A DECK server''s type, currency and provider never change';
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER deck_settings_fixed
    BEFORE UPDATE ON deck.deck_settings
    FOR EACH ROW EXECUTE FUNCTION deck.keep_settings_fixed();
