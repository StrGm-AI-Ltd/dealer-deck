-- Until the local DECK server is built (#160), a LOCAL server may also have a provider and its address: the
-- OpenAI-compatible server in front of a model server on the operator's own machines, such as oMLX or the boards'
-- llama.cpp (D396). An EXTERNAL server still has both. #160 restores the rule that only an EXTERNAL server has them.
ALTER TABLE deck.deck_settings DROP CONSTRAINT deck_settings_check;

ALTER TABLE deck.deck_settings ADD CONSTRAINT deck_settings_upstream_check
    CHECK ((upstream_provider IS NULL) = (upstream_base_url IS NULL)
        AND (server_type = 'LOCAL' OR upstream_provider IS NOT NULL));
