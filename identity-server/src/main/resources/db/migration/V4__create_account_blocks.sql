CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE account_blocks (
    block_id uuid PRIMARY KEY,
    account_id uuid NOT NULL REFERENCES accounts (account_id),
    blocked_at timestamptz NOT NULL,
    scheduled_end_at timestamptz,
    unblocked_at timestamptz,
    reason varchar(500) NOT NULL,
    blocked_by varchar(100) NOT NULL,
    unblocked_by varchar(100),
    unblock_reason varchar(500),
    origin varchar(6) NOT NULL,
    -- PostgreSQL LEAST ignores a single NULL. Two NULLs give an unbounded upper limit.
    effective_period tstzrange GENERATED ALWAYS AS
        (tstzrange(blocked_at, least(scheduled_end_at, unblocked_at), '[)')) STORED NOT NULL,
    CONSTRAINT account_blocks_times CHECK (
        isfinite(blocked_at)
        AND (scheduled_end_at IS NULL OR (isfinite(scheduled_end_at) AND scheduled_end_at > blocked_at))
        AND (unblocked_at IS NULL OR (isfinite(unblocked_at) AND unblocked_at > blocked_at))
    ),
    CONSTRAINT account_blocks_source CHECK (origin IN ('ADMIN', 'LEGACY')),
    CONSTRAINT account_blocks_reason CHECK (reason ~ '[^[:space:]]' AND blocked_by ~ '[^[:space:]]'),
    CONSTRAINT account_blocks_closure CHECK (
        (unblocked_at IS NULL AND unblocked_by IS NULL AND unblock_reason IS NULL)
        OR (unblocked_at IS NOT NULL AND unblocked_by IS NOT NULL AND unblock_reason IS NOT NULL
            AND unblocked_by ~ '[^[:space:]]' AND unblock_reason ~ '[^[:space:]]')
    ),
    CONSTRAINT account_blocks_no_overlap EXCLUDE USING gist
        (account_id WITH =, effective_period WITH &&)
);

CREATE UNIQUE INDEX account_blocks_one_open ON account_blocks (account_id)
    WHERE unblocked_at IS NULL;

COMMENT ON COLUMN account_blocks.effective_period IS
    'Half-open [start, earlier of scheduled and actual end). Actual closure is never backdated.';

-- Keep the coverage boundary even if there were no blocked accounts at upgrade.
CREATE TABLE account_block_history_start (
    singleton boolean PRIMARY KEY CHECK (singleton),
    started_at timestamptz NOT NULL CHECK (isfinite(started_at))
);

LOCK TABLE accounts IN SHARE MODE;
INSERT INTO account_block_history_start VALUES (true, clock_timestamp());

INSERT INTO account_blocks (block_id, account_id, blocked_at, reason, blocked_by, origin)
SELECT gen_random_uuid(), a.account_id, h.started_at,
       'Blocked before V4. Original block start is unknown.', 'migration:V4', 'LEGACY'
FROM accounts a CROSS JOIN account_block_history_start h
WHERE a.status = 'BLOCKED';
