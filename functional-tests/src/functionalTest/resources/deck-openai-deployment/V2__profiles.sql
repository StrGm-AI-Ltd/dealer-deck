-- The fake provider's two models, as the OpenAI-compatible DECK's deployment migration inserts them. Profile
-- fake/stream allows any number of leases at a time. Profile fake/single allows one lease at a time, so a second
-- session's request needs an eviction.
INSERT INTO deck.model_definition (id, name)
VALUES ('019b0c30-0000-7000-8000-000000000301', 'stream'),
       ('019b0c30-0000-7000-8000-000000000302', 'single');

-- The fake only streams text, so neither profile serves a capability.
INSERT INTO deck.model_profile (id, name, model_definition_id, context_window, capabilities, max_concurrency, upstream_model_name)
VALUES ('019b0c30-0001-7000-8000-000000000301', 'fake/stream', '019b0c30-0000-7000-8000-000000000301', 65536, '{}', NULL, 'stream'),
       ('019b0c30-0001-7000-8000-000000000302', 'fake/single', '019b0c30-0000-7000-8000-000000000302', 65536, '{}', 1, 'single');

INSERT INTO deck.profile_price (model_profile_id, valid_from, input_per_million, cached_input_per_million, output_per_million)
SELECT id, timestamptz '2026-01-01 00:00:00+00', 0.1, 0.05, 0.3
FROM deck.model_profile;
