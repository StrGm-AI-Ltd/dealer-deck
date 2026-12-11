-- The stub's three models, as a copy of DEALER's catalogue holds them, its profiles of them, and their prices: free.
-- DEALER has no catalogue yet (#156), so these ids are the stub's own.
INSERT INTO deck.model_definition (id, name)
VALUES ('019b0c30-0000-7000-8000-000000000001', 'stub/small-a'),
       ('019b0c30-0000-7000-8000-000000000002', 'stub/small-b'),
       ('019b0c30-0000-7000-8000-000000000003', 'stub/large');

-- What the stub simulates of each profile's hardware (its workers and speeds) is in its code, by profile name. It
-- only writes made-up text, so its profiles serve none of the capabilities.
INSERT INTO deck.model_profile (id, name, model_definition_id, context_window, capabilities, loading_time, upstream_model_name)
VALUES ('019b0c30-0001-7000-8000-000000000001', 'small-a', '019b0c30-0000-7000-8000-000000000001', 32768, '{}', interval '3 seconds', 'stub/small-a'),
       ('019b0c30-0001-7000-8000-000000000002', 'small-b', '019b0c30-0000-7000-8000-000000000002', 32768, '{}', interval '3 seconds', 'stub/small-b'),
       ('019b0c30-0001-7000-8000-000000000003', 'large', '019b0c30-0000-7000-8000-000000000003', 131072, '{}', interval '6 seconds', 'stub/large');

INSERT INTO deck.profile_price (model_profile_id, valid_from, input_per_million, cached_input_per_million, output_per_million)
SELECT id, timestamptz '2026-01-01 00:00:00+00', 0, 0, 0
FROM deck.model_profile;
