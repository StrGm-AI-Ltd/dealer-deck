-- One board, and one profile that the board runs. The board is the stand-in on the test network (DealerDeckStack's
-- "board"). WireMock plays the board's worker program and its llama.cpp server. The profile is Qwen3-8B on llama.cpp,
-- in 6 GiB of the board's 14 GiB.
INSERT INTO deck.model_definition (id, name)
VALUES ('019b0c30-0000-7000-8000-000000000401', 'Qwen3-8B');

INSERT INTO deck.model_profile (id, name, model_definition_id, context_window, capabilities, upstream_model_name, engine, memory_bytes)
VALUES ('019b0c30-0001-7000-8000-000000000401', 'boards/qwen3-8b', '019b0c30-0000-7000-8000-000000000401', 32768, '{}', 'qwen3-8b', 'LLAMA_CPP', 6442450944);

INSERT INTO deck.profile_price (model_profile_id, valid_from, input_per_million, cached_input_per_million, output_per_million)
SELECT id, timestamptz '2026-01-01 00:00:00+00', 0, 0, 0
FROM deck.model_profile;

-- The worker's program answers at the stand-in's address; the keys are files in the server's container.
INSERT INTO deck.worker (id, name, address, key_ref, memory_bytes)
VALUES ('019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1', 'board-1', 'http://board:8080', '/etc/deck/board-1.key', 15032385536);

INSERT INTO deck.worker_engine (worker_id, engine, key_ref)
VALUES ('019b1a2c-3d4e-7f50-8a61-72b3c4d5e6f1', 'LLAMA_CPP', '/etc/deck/board-1-inference.key');
