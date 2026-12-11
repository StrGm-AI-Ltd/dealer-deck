-- An example of a deployment's own migration: the Nebius DECK server's model, as a copy of DEALER's catalogue holds
-- it, its profile of that model, and the profile's prices per million tokens, in the server's currency. Every row a
-- deployment's migrations insert gets a fixed id, so a database rebuilt from them has the same ones. DEALER has no
-- catalogue yet (#156), so the model's id is made up here.
INSERT INTO deck.model_definition (id, name)
VALUES ('019b0c30-0000-7000-8000-000000000101', 'Qwen3-30B-A3B-Instruct-2507');

-- DEALER's clients may ask for the profile by its name, or for its model by the model's name. Nebius's own name for
-- the model never leaves DECK. At most two leases at once. The model codes and calls tools, but doesn't reason before
-- it answers and can't see images.
INSERT INTO deck.model_profile (id, name, model_definition_id, context_window, capabilities, max_concurrency, upstream_model_name)
VALUES ('019b0c30-0001-7000-8000-000000000101', 'nebius/Qwen/Qwen3-30B-A3B-Instruct-2507', '019b0c30-0000-7000-8000-000000000101', 262144,
        '{CODING,TOOL_CALLING}', 2, 'Qwen/Qwen3-30B-A3B-Instruct-2507');

-- A price applies from its date on; a profile without a price in force isn't offered. To change a price, insert a new
-- one in a later migration, from the date it starts.
INSERT INTO deck.profile_price (model_profile_id, valid_from, input_per_million, cached_input_per_million, output_per_million)
VALUES ('019b0c30-0001-7000-8000-000000000101', timestamptz '2026-01-01 00:00:00+00', 0.10, 0.10, 0.30);
