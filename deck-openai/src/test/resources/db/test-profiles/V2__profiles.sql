-- The test deployment's one profile on the stand-in provider: its model, the profile, and its prices since 2026.
INSERT INTO deck.model_definition (id, name)
VALUES ('019b0c30-0000-7000-8000-000000000201', 'Qwen3-30B-Instruct');

INSERT INTO deck.model_profile (id, name, model_definition_id, context_window, capabilities, upstream_model_name)
VALUES ('019b0c30-0001-7000-8000-000000000201', 'nebius/Qwen3-30B', '019b0c30-0000-7000-8000-000000000201', 262144, '{CODING,TOOL_CALLING}', 'Qwen/Qwen3-30B');

INSERT INTO deck.profile_price (model_profile_id, valid_from, input_per_million, cached_input_per_million, output_per_million)
SELECT id, timestamptz '2026-01-01 00:00:00+00', 0.1, 0.05, 0.3
FROM deck.model_profile;
