-- The LOCAL server's workers, the engines each runs, and the model instances DECK starts on them: the domain model's
-- worker, worker_engine, model_instance and model_instance_worker (#160). The deployment's own migrations insert the
-- workers and their engines; DECK records each instance before it starts it.

-- The engines DECK can drive: llama.cpp alone in v0.6. A profile names the one it needs.
ALTER TABLE deck.model_profile ADD CONSTRAINT model_profile_engine_check CHECK (engine IN ('LLAMA_CPP'));

-- One board, with the program that starts and stops its inference servers. Its address and keys never leave DECK.
CREATE TABLE deck.worker (
    -- a deployment's migrations give each worker a fixed id, so a database rebuilt from them has the same ones
    id uuid PRIMARY KEY DEFAULT uuidv7(),
    name text NOT NULL,
    -- the program's base URL
    address text NOT NULL,
    -- the file the program's key is read from
    key_ref text NOT NULL,
    -- the memory its models can use
    memory_bytes bigint NOT NULL CHECK (memory_bytes > 0),
    state text NOT NULL DEFAULT 'ACTIVE' CHECK (state IN ('ACTIVE', 'DISABLED'))
);

CREATE UNIQUE INDEX worker_name_key ON deck.worker (lower(name));

-- The engines a worker runs, each with the file its inference servers' key is read from.
CREATE TABLE deck.worker_engine (
    worker_id uuid NOT NULL REFERENCES deck.worker (id),
    engine text NOT NULL CHECK (engine IN ('LLAMA_CPP')),
    key_ref text NOT NULL,
    PRIMARY KEY (worker_id, engine)
);

-- One running copy of a profile's model, on one worker or split across several. Its id is the one the workers' programs
-- know it by.
CREATE TABLE deck.model_instance (
    id uuid PRIMARY KEY DEFAULT uuidv7(),
    model_profile_id uuid NOT NULL REFERENCES deck.model_profile (id),
    state text NOT NULL DEFAULT 'PLANNED'
        CHECK (state IN ('PLANNED', 'STARTING', 'RUNNING', 'STOPPING', 'STOPPED')),
    -- where its inference server answers, once a worker has started it
    address text,
    created_at timestamptz NOT NULL DEFAULT now(),
    -- the instance unused longest is stopped first
    last_used_at timestamptz,
    stopped_at timestamptz,
    CHECK ((state = 'STOPPED') = (stopped_at IS NOT NULL)),
    CHECK (state <> 'PLANNED' OR address IS NULL)
);

-- The workers an instance is on, with DECK's split of its memory and layers. They never change.
CREATE TABLE deck.model_instance_worker (
    model_instance_id uuid NOT NULL REFERENCES deck.model_instance (id),
    worker_id uuid NOT NULL REFERENCES deck.worker (id),
    memory_bytes bigint NOT NULL CHECK (memory_bytes > 0),
    -- its part of the model's layers, which DECK plans and the engine's memory fit places (D398)
    share numeric NOT NULL CHECK (share > 0 AND share <= 1),
    PRIMARY KEY (model_instance_id, worker_id)
);

CREATE FUNCTION deck.keep_instance_fixed() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.model_profile_id IS DISTINCT FROM OLD.model_profile_id THEN
        RAISE EXCEPTION 'A model instance''s profile never changes';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER model_instance_fixed
    BEFORE UPDATE ON deck.model_instance
    FOR EACH ROW EXECUTE FUNCTION deck.keep_instance_fixed();

CREATE FUNCTION deck.keep_instance_workers_fixed() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    RAISE EXCEPTION 'A model instance''s workers and their memory never change';
END;
$$;

CREATE TRIGGER model_instance_worker_fixed
    BEFORE UPDATE ON deck.model_instance_worker
    FOR EACH ROW EXECUTE FUNCTION deck.keep_instance_workers_fixed();

-- An instance is on at least one worker, and its shares add up to 1, checked when its transaction commits, once all its
-- workers are in. A share is a plan, so the sum may be off by rounding, never by more.
CREATE FUNCTION deck.check_instance_shares() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    total numeric;
BEGIN
    SELECT sum(share) INTO total FROM deck.model_instance_worker WHERE model_instance_id = NEW.id;
    IF total IS NULL OR abs(total - 1) > 0.000001 THEN
        RAISE EXCEPTION 'Model instance %''s shares add up to %, not 1', NEW.id, coalesce(total, 0);
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER model_instance_shares
    AFTER INSERT ON deck.model_instance
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION deck.check_instance_shares();
