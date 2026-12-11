-- The server's copy of DEALER's catalogue, its model profiles and their prices: the domain model's model_definition,
-- model_profile and profile_price. The deployment's own migrations insert them.

-- A copy of the real definitions in DEALER's catalogue, with DEALER's ids. A disabled definition's profiles, and those
-- of every definition below it, aren't offered.
CREATE TABLE deck.model_definition (
    id uuid PRIMARY KEY,
    name text NOT NULL,
    parent_id uuid REFERENCES deck.model_definition (id),
    state text NOT NULL DEFAULT 'ACTIVE' CHECK (state IN ('ACTIVE', 'DISABLED'))
);

-- Names are unique ignoring case.
CREATE UNIQUE INDEX model_definition_name_key ON deck.model_definition (lower(name));

-- One model definition served one way on this server. The provider's name for the model, the engine and the memory
-- never leave DECK.
CREATE TABLE deck.model_profile (
    -- a deployment's migrations give each profile a fixed id, so a database rebuilt from them has the same ones
    id uuid PRIMARY KEY DEFAULT uuidv7(),
    name text NOT NULL,
    model_definition_id uuid NOT NULL REFERENCES deck.model_definition (id),
    context_window integer NOT NULL CHECK (context_window > 0),
    -- its model's capabilities that this profile serves: not VISION when the model runs without its vision file. No
    -- default, so every profile states them; one left out only keeps away the requests that need it
    capabilities text[] NOT NULL
        CHECK (capabilities <@ ARRAY['CODING', 'VISION', 'REASONING', 'TOOL_CALLING']),
    -- null without a load step
    loading_time interval CHECK (loading_time >= interval '0'),
    -- the most leases at once: an EXTERNAL server's limit, or, until the local DECK server (#160), the limit of a model
    -- server a LOCAL one fronts (D396); null for none
    max_concurrency integer CHECK (max_concurrency > 0),
    upstream_model_name text NOT NULL,
    -- a LOCAL server's: the engine it needs, and the memory it needs in total
    engine text,
    memory_bytes bigint CHECK (memory_bytes > 0),
    state text NOT NULL DEFAULT 'ACTIVE' CHECK (state IN ('ACTIVE', 'DISABLED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((engine IS NULL) = (memory_bytes IS NULL))
);

CREATE UNIQUE INDEX model_profile_name_key ON deck.model_profile (lower(name));

-- Serving something else is a new profile.
CREATE FUNCTION deck.keep_profile_fixed() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.model_definition_id IS DISTINCT FROM OLD.model_definition_id
            OR NEW.context_window IS DISTINCT FROM OLD.context_window THEN
        RAISE EXCEPTION 'A model profile''s definition and context window never change';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER model_profile_fixed
    BEFORE UPDATE ON deck.model_profile
    FOR EACH ROW EXECUTE FUNCTION deck.keep_profile_fixed();

-- A profile's prices per million tokens, in the server's currency, each from a date on. A profile without a price in
-- force isn't offered.
CREATE TABLE deck.profile_price (
    model_profile_id uuid NOT NULL REFERENCES deck.model_profile (id),
    valid_from timestamptz NOT NULL,
    input_per_million numeric NOT NULL CHECK (input_per_million >= 0),
    cached_input_per_million numeric NOT NULL CHECK (cached_input_per_million >= 0),
    output_per_million numeric NOT NULL CHECK (output_per_million >= 0),
    PRIMARY KEY (model_profile_id, valid_from)
);
