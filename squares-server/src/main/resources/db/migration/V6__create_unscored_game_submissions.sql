CREATE TABLE unscored_game_submissions (
    game_id uuid NOT NULL,
    submitted_by_account_id uuid NOT NULL REFERENCES accounts (account_id),
    submitted_by_player_id uuid NOT NULL REFERENCES player_identities (player_id),
    installation_id uuid NOT NULL,
    submitted_by_seat varchar(8) NOT NULL,
    network boolean NOT NULL,
    finished_at timestamptz NOT NULL,
    received_at timestamptz NOT NULL,
    payload_hash bytea NOT NULL,
    semantic_payload_hash bytea NOT NULL,
    PRIMARY KEY (game_id, submitted_by_player_id),
    FOREIGN KEY (submitted_by_account_id, installation_id)
        REFERENCES installations (account_id, installation_id),
    CONSTRAINT unscored_seat CHECK (submitted_by_seat IN ('RED', 'BLUE')),
    CONSTRAINT unscored_payload CHECK (octet_length(payload_hash) = 32),
    CONSTRAINT unscored_semantic CHECK (octet_length(semantic_payload_hash) = 32)
);

COMMENT ON TABLE unscored_game_submissions IS
    'Owner-only receipt, independent of games and seats. Check account/player ownership before insert.';
COMMENT ON COLUMN unscored_game_submissions.network IS
    'Distinguishes the original NETWORK submission status without retaining the request.';
COMMENT ON COLUMN unscored_game_submissions.received_at IS
    'First receipt, also the update time for this immutable decision.';
COMMENT ON COLUMN unscored_game_submissions.payload_hash IS
    'SHA-256 of the original serialized request as in game_submissions.';
COMMENT ON COLUMN unscored_game_submissions.semantic_payload_hash IS
    'SHA-256 of stable own-submission data excluding only coreVersion, retaining seat and array order.';
