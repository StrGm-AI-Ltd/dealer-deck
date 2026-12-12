-- The LOCAL server's workers, the engines each runs, and the model instances DECK starts on them: the domain model's
-- worker, worker_engine, model_instance and model_instance_worker (#160). The deployment's own migrations insert the
-- workers and their engines; DECK records each instance before it starts it.

-- The engines DECK can drive: llama.cpp alone in v0.6 (D401). A profile names the one it needs.
ALTER TABLE deck.model_profile ADD CONSTRAINT model_profile_engine_check CHECK (engine IN ('LLAMA_CPP'));

-- One board, with the program that starts and stops its inference servers. Its address and keys never leave DECK.
CREATE TABLE deck.worker (
    -- a deployment's migrations give each worker a fixed id, so a database rebuilt from them has the same ones
    id uuid PRIMARY KEY DEFAULT uuidv7(),
    name text NOT NULL,
    -- the program's base URL: plain HTTP, as on the boards' LAN, or HTTPS
    address text NOT NULL CHECK (address ~ '^(http|https)://'),
    -- the file the program's key is read from
    key_ref text NOT NULL,
    -- the memory its models can use in all; its free memory is this less the parts of the instances on it that have a lease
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

-- One running copy of a profile's model, on one worker or split across several. The database makes its id, which the
-- workers' programs then know it by.
CREATE TABLE deck.model_instance (
    id uuid PRIMARY KEY DEFAULT uuidv7(),
    model_profile_id uuid NOT NULL REFERENCES deck.model_profile (id),
    state text NOT NULL DEFAULT 'PLANNED'
        CHECK (state IN ('PLANNED', 'STARTING', 'RUNNING', 'STOPPING', 'STOPPED')),
    -- where its main part answers, a host and a port as worker.yaml's InferenceServerAddress: known once it's running,
    -- as the worker's program reports it
    address text CHECK (address ~ '^(\[[0-9A-Fa-f:.]+\]|[A-Za-z0-9.-]+):[0-9]{1,5}$'),
    created_at timestamptz NOT NULL DEFAULT now(),
    -- the instance unused longest is stopped first
    last_used_at timestamptz,
    stopped_at timestamptz,
    CHECK ((state = 'STOPPED') = (stopped_at IS NOT NULL)),
    CHECK (state NOT IN ('PLANNED', 'STARTING') OR address IS NULL),
    CHECK (state <> 'RUNNING' OR address IS NOT NULL)
);

CREATE INDEX model_instance_model_profile_id ON deck.model_instance (model_profile_id);

-- The workers an instance is on, with DECK's split of its memory and layers, and each part's role (D402): the MAIN part
-- answers at the instance's address, and each HELPER lends its worker's memory to it. They never change.
CREATE TABLE deck.model_instance_worker (
    model_instance_id uuid NOT NULL REFERENCES deck.model_instance (id) ON DELETE CASCADE,
    worker_id uuid NOT NULL REFERENCES deck.worker (id),
    role text NOT NULL CHECK (role IN ('MAIN', 'HELPER')),
    memory_bytes bigint NOT NULL CHECK (memory_bytes > 0),
    -- its part of the model's layers, which DECK plans and the engine's memory fit places (D398)
    share numeric NOT NULL CHECK (share > 0 AND share <= 1),
    PRIMARY KEY (model_instance_id, worker_id)
);

CREATE INDEX model_instance_worker_worker_id ON deck.model_instance_worker (worker_id);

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

-- An instance's parts are never changed or taken away on their own: only deleting the instance deletes them.
CREATE FUNCTION deck.keep_instance_workers_fixed() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF TG_OP = 'DELETE' AND NOT EXISTS (SELECT FROM deck.model_instance WHERE id = OLD.model_instance_id) THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'A model instance''s workers and their memory never change';
END;
$$;

CREATE TRIGGER model_instance_worker_fixed
    BEFORE UPDATE OR DELETE ON deck.model_instance_worker
    FOR EACH ROW EXECUTE FUNCTION deck.keep_instance_workers_fixed();

-- An instance is on at least one worker, with exactly one MAIN part, and its shares add up to 1. Checked when the
-- transaction that creates it commits, once all its parts are in, and again whenever a part is added later, which
-- always breaks the sum. A share is a plan, so the sum may be off by rounding, never by more.
CREATE FUNCTION deck.check_instance_parts() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    instance_id uuid;
    total numeric;
    main_parts integer;
BEGIN
    -- each table names the instance its own way, and PL/pgSQL resolves a field only on the branch that reads it
    IF TG_TABLE_NAME = 'model_instance' THEN
        instance_id := NEW.id;
    ELSE
        instance_id := NEW.model_instance_id;
    END IF;
    IF NOT EXISTS (SELECT FROM deck.model_instance WHERE id = instance_id) THEN
        RETURN NULL;
    END IF;
    SELECT sum(share), count(*) FILTER (WHERE role = 'MAIN') INTO total, main_parts
        FROM deck.model_instance_worker WHERE model_instance_id = instance_id;
    IF total IS NULL OR abs(total - 1) > 0.000001 THEN
        RAISE EXCEPTION 'Model instance %''s shares add up to %, not 1', instance_id, coalesce(total, 0);
    END IF;
    IF main_parts <> 1 THEN
        RAISE EXCEPTION 'Model instance % has % main parts, not 1', instance_id, main_parts;
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER model_instance_parts
    AFTER INSERT ON deck.model_instance
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION deck.check_instance_parts();

CREATE CONSTRAINT TRIGGER model_instance_worker_parts
    AFTER INSERT ON deck.model_instance_worker
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION deck.check_instance_parts();
