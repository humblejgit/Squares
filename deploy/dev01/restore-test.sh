#!/bin/bash
# This test never connects to an existing PostgreSQL server.
set -euo pipefail
cd "$(dirname "$0")"
umask 077
tmp=$(mktemp -d)
container=
cleanup() {
    if [[ -n "$container" ]]; then docker stop -t 10 "$container" >/dev/null || true; fi
    rm -rf -- "$tmp"
}
trap cleanup EXIT
tar -xf "${1:-backups/current.tar}" -C "$tmp" squares.dump identity_db.dump SHA256SUMS
(
    cd "$tmp"
    # Check both expected names, not an arbitrary subset supplied by the manifest.
    [[ $(wc -l < SHA256SUMS) -eq 2 ]]
    grep -Eq '^[0-9a-f]{64} [ *]squares\.dump$' SHA256SUMS
    grep -Eq '^[0-9a-f]{64} [ *]identity_db\.dump$' SHA256SUMS
    sha256sum -c SHA256SUMS
)
image=$(docker compose config --images db | grep '^postgres:')
container=$(docker run --rm -d --network none --user 70:70 --cap-drop ALL \
    --security-opt no-new-privileges --memory 512m --cpus 0.5 --pids-limit 96 \
    -e POSTGRES_HOST_AUTH_METHOD=trust "$image" -c listen_addresses='')
for i in {1..90}; do
    if docker exec "$container" sh -c 'test "$(cat /proc/1/comm)" = postgres && pg_isready -q -U postgres'; then break; fi
    sleep 1
done
docker exec -i "$container" psql -U postgres -v ON_ERROR_STOP=1 <<'SQL'
CREATE ROLE squares;
CREATE ROLE identity_app;
CREATE DATABASE squares OWNER squares;
CREATE DATABASE identity_db OWNER identity_app;
REVOKE ALL ON DATABASE squares FROM PUBLIC;
REVOKE ALL ON DATABASE identity_db FROM PUBLIC;
SQL
for db in squares identity_db; do
    role=squares
    if [[ "$db" == identity_db ]]; then role=identity_app; fi
    docker exec -i "$container" pg_restore -U postgres -d "$db" --no-owner \
        --role="$role" --exit-on-error --single-transaction < "$tmp/$db.dump"
done
docker exec -i "$container" psql -X -U postgres -d squares -v ON_ERROR_STOP=1 <<'SQL'
BEGIN;
SET LOCAL ROLE squares;
SET LOCAL TIME ZONE 'UTC';
DO $check$
DECLARE
    history text[];
    test_account uuid := gen_random_uuid();
    test_block uuid := gen_random_uuid();
    start_time constant timestamptz := '2026-01-03 15:00Z';
    planned constant timestamptz := '2026-01-03 18:00Z';
    early_end constant timestamptz := '2026-01-03 17:40Z';
    period tstzrange;
    probe record;
    failed_constraint text;
    v3 constant text[] := ARRAY[
        '1:V1__create_identities.sql:978026197',
        '2:V2__create_games.sql:-475367721',
        '3:V3__create_casual_leaderboard.sql:-2099425115'
    ];
BEGIN
    SELECT array_agg(CASE WHEN success AND type = 'SQL' THEN
        version || ':' || script || ':' || checksum END ORDER BY installed_rank)
    INTO history FROM flyway_schema_history;

    PERFORM account_id, status FROM accounts LIMIT 0;
    PERFORM issuer, subject FROM account_identities LIMIT 0;
    PERFORM player_id FROM player_identities LIMIT 0;
    PERFORM player_id FROM players LIMIT 0;
    PERFORM installation_id FROM installations LIMIT 0;
    PERFORM game_id FROM games LIMIT 0;
    PERFORM game_id FROM game_players LIMIT 0;
    PERFORM submission_id FROM game_submissions LIMIT 0;
    PERFORM rank FROM casual_leaderboard LIMIT 0;

    IF history = v3 THEN
        IF to_regclass('account_blocks') IS NOT NULL OR to_regclass('account_block_history_start') IS NOT NULL THEN
            RAISE EXCEPTION 'Unexpected V4 objects in V3';
        END IF;
        RAISE NOTICE 'Validated historical V3 without upgrade';
    ELSIF history = array_append(v3, '4:V4__create_account_blocks.sql:1251638628') THEN
        PERFORM block_id, account_id, blocked_at, scheduled_end_at, unblocked_at,
                reason, blocked_by, unblocked_by, unblock_reason, origin, effective_period
        FROM account_blocks LIMIT 0;
        -- PostgreSQL 18: attnotnull alone also covers NOT VALID constraints.
        IF (SELECT count(*) FROM account_block_history_start) <> 1
           OR NOT EXISTS (SELECT FROM account_block_history_start WHERE singleton AND isfinite(started_at))
           OR EXISTS (
               SELECT FROM pg_constraint
               WHERE conrelid IN ('account_blocks'::regclass, 'account_block_history_start'::regclass)
                 AND (NOT conenforced OR NOT convalidated))
           OR (SELECT count(*) FROM pg_attribute a
               WHERE a.attnotnull AND NOT a.attisdropped AND (
                   (a.attrelid = 'account_blocks'::regclass AND a.attname IN
                       ('block_id','account_id','blocked_at','reason','blocked_by','origin','effective_period'))
                   OR (a.attrelid = 'account_block_history_start'::regclass
                       AND a.attname IN ('singleton','started_at')))
               AND EXISTS (SELECT FROM pg_constraint c WHERE c.conrelid = a.attrelid
                           AND c.contype = 'n' AND c.conkey = ARRAY[a.attnum])) <> 9
           OR NOT EXISTS (SELECT FROM pg_extension WHERE extname = 'btree_gist')
           OR NOT EXISTS (SELECT FROM pg_attribute WHERE attrelid = 'account_blocks'::regclass
                          AND attname = 'effective_period' AND attgenerated = 's'
                          AND atttypid = 'tstzrange'::regtype AND attnotnull)
           OR (SELECT count(*) FROM pg_constraint WHERE conrelid = 'account_blocks'::regclass
               AND convalidated AND conname IN ('account_blocks_times', 'account_blocks_source',
                   'account_blocks_reason', 'account_blocks_closure') AND contype = 'c') <> 4
           OR NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid = 'account_blocks'::regclass
                          AND contype = 'p' AND pg_get_constraintdef(oid) = 'PRIMARY KEY (block_id)')
           OR NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid = 'account_blocks'::regclass
                          AND contype = 'f' AND convalidated AND confrelid = 'accounts'::regclass
                          AND pg_get_constraintdef(oid) = 'FOREIGN KEY (account_id) REFERENCES accounts(account_id)')
           OR NOT EXISTS (SELECT FROM pg_constraint WHERE conrelid = 'account_blocks'::regclass
                          AND contype = 'x' AND convalidated AND conname = 'account_blocks_no_overlap'
                          AND pg_get_constraintdef(oid) =
                              'EXCLUDE USING gist (account_id WITH =, effective_period WITH &&)')
           OR NOT EXISTS (SELECT FROM pg_index WHERE indrelid = 'account_blocks'::regclass
                          AND indexrelid = to_regclass('account_blocks_one_open')
                          AND indisvalid AND indisunique AND indnkeyatts = 1
                          AND pg_get_indexdef(indexrelid, 1, true) = 'account_id'
                          AND pg_get_expr(indpred, indrelid) = '(unblocked_at IS NULL)') THEN
            RAISE EXCEPTION 'Incomplete V4 account block protections';
        END IF;
        -- All writes use fresh IDs inside this disposable restore. Compare whole
        -- ranges, including both bounds, rather than only testing membership.
        INSERT INTO accounts (account_id,status,created_at,updated_at)
        VALUES (test_account,'BLOCKED',start_time,start_time);
        INSERT INTO account_blocks (block_id,account_id,blocked_at,scheduled_end_at,
                                    unblocked_at,reason,blocked_by,unblocked_by,unblock_reason,origin)
        VALUES (test_block,test_account,start_time,planned,early_end,
                'probe','test','test','manual','ADMIN')
        RETURNING effective_period INTO period;
        IF period IS DISTINCT FROM tstzrange(start_time,early_end,'[)') THEN
            RAISE EXCEPTION 'V4 invalid early closure';
        END IF;
        UPDATE account_blocks SET unblocked_at = planned + interval '7 minutes',
            unblocked_by = 'system:expiry' WHERE block_id = test_block
        RETURNING effective_period INTO period;
        IF period IS DISTINCT FROM tstzrange(start_time,planned,'[)')
           OR NOT (period @> start_time) OR period @> planned THEN
            RAISE EXCEPTION 'V4 invalid scheduled boundary';
        END IF;

        -- Each subtransaction must fail for the intended CHECK, not another error.
        FOR probe IN SELECT * FROM (VALUES
            ('reason',  $$reason = ''$$),
            ('reason',  $$blocked_by = ' ' $$),
            ('source',  $$origin = 'OTHER'$$),
            ('times',   $$blocked_at = '-infinity'$$),
            ('times',   $$scheduled_end_at = 'infinity'$$),
            ('times',   $$unblocked_at = 'infinity'$$),
            ('times',   $$scheduled_end_at = blocked_at$$),
            ('times',   $$unblocked_at = blocked_at$$),
            ('closure', $$unblocked_by = NULL$$),
            ('closure', $$unblock_reason = NULL$$),
            ('closure', $$unblocked_by = ' ' $$),
            ('closure', $$unblock_reason = ''$$),
            ('closure', $$unblocked_at = NULL, unblock_reason = NULL$$),
            ('closure', $$unblocked_at = NULL, unblocked_by = NULL$$)
        ) AS cases(kind, assignment)
        LOOP
            BEGIN
                EXECUTE 'UPDATE account_blocks SET ' || probe.assignment || ' WHERE block_id = $1'
                    USING test_block;
                RAISE EXCEPTION 'V4 accepted invalid %', probe.kind;
            EXCEPTION WHEN check_violation THEN
                GET STACKED DIAGNOSTICS failed_constraint = CONSTRAINT_NAME;
                IF failed_constraint IS DISTINCT FROM 'account_blocks_' || probe.kind THEN
                    RAISE EXCEPTION 'V4 unexpected CHECK failure for %', probe.kind;
                END IF;
            END;
        END LOOP;

        -- A closed overlapping row must fail independently of the one-open index.
        BEGIN
            INSERT INTO account_blocks (block_id,account_id,blocked_at,unblocked_at,
                                        reason,blocked_by,unblocked_by,unblock_reason,origin)
            VALUES (gen_random_uuid(),test_account,early_end,planned + interval '1 hour',
                    'probe','test','test','manual','ADMIN');
            RAISE EXCEPTION 'V4 accepted overlapping intervals';
        EXCEPTION WHEN exclusion_violation THEN
            GET STACKED DIAGNOSTICS failed_constraint = CONSTRAINT_NAME;
            IF failed_constraint <> 'account_blocks_no_overlap' THEN RAISE; END IF;
        END;

        -- Adjacent intervals are valid. A planned end alone does not close the row.
        INSERT INTO account_blocks (block_id,account_id,blocked_at,scheduled_end_at,reason,blocked_by,origin)
        VALUES (gen_random_uuid(),test_account,planned,planned + interval '1 hour','probe','test','ADMIN')
        RETURNING effective_period INTO period;
        IF period IS DISTINCT FROM tstzrange(planned,planned + interval '1 hour','[)') THEN
            RAISE EXCEPTION 'V4 invalid planned period';
        END IF;
        BEGIN
            INSERT INTO account_blocks (block_id,account_id,blocked_at,reason,blocked_by,origin)
            VALUES (gen_random_uuid(),test_account,planned + interval '2 hours','probe','test','ADMIN');
            RAISE EXCEPTION 'V4 accepted a second open interval';
        EXCEPTION WHEN unique_violation THEN
            GET STACKED DIAGNOSTICS failed_constraint = CONSTRAINT_NAME;
            IF failed_constraint <> 'account_blocks_one_open' THEN RAISE; END IF;
        END;
        UPDATE account_blocks SET scheduled_end_at = NULL
        WHERE account_id = test_account AND unblocked_at IS NULL
        RETURNING effective_period INTO period;
        IF period IS DISTINCT FROM tstzrange(planned,NULL,'[)') THEN
            RAISE EXCEPTION 'V4 invalid open period';
        END IF;
        UPDATE account_blocks SET unblocked_at = planned + interval '2 hours',
            unblocked_by = 'test', unblock_reason = 'manual'
        WHERE account_id = test_account AND unblocked_at IS NULL
        RETURNING effective_period INTO period;
        IF period IS DISTINCT FROM tstzrange(planned,planned + interval '2 hours','[)') THEN
            RAISE EXCEPTION 'V4 invalid manual period';
        END IF;
        RAISE NOTICE 'Validated V4 account block history';
    ELSE
        RAISE EXCEPTION 'Unexpected Flyway history';
    END IF;
END
$check$;
ROLLBACK;
SQL
test "$(docker exec "$container" psql -U postgres -d identity_db -Atc \
    "select count(*) from realm where name='squares' and enabled")" = 1
echo "Both database restores passed."
