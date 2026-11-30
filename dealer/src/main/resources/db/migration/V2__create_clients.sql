-- DEALER's clients (#128): agents and people alike (D41). A client's API key is kept only as its SHA-256 hash, which
-- a request's key is looked up by. A client is disabled rather than deleted: its sessions, usage and evictions refer to
-- it by name.
CREATE TABLE dealer.clients (
    name             text        PRIMARY KEY,
    api_key_sha256   bytea       NOT NULL UNIQUE,
    priority         integer     NOT NULL CHECK (priority BETWEEN 1 AND 100),
    external_routing boolean     NOT NULL,
    state            text        NOT NULL CHECK (state IN ('active', 'disabled')),
    created_at       timestamptz NOT NULL,
    updated_at       timestamptz NOT NULL
);
