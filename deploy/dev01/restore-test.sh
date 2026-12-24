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
-- Dumps omit ACLs. Secure function creation before pg_restore switches to squares.
\connect squares
ALTER DEFAULT PRIVILEGES FOR ROLE squares REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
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
    signature text;
    fn regprocedure;
    test_account uuid := gen_random_uuid();
    test_block uuid := gen_random_uuid();
    start_time constant timestamptz := '2026-01-03 15:00Z';
    planned constant timestamptz := '2026-01-03 18:00Z';
    early_end constant timestamptz := '2026-01-03 17:40Z';
    period tstzrange;
    probe record;
    previous_block uuid := gen_random_uuid();
    previous_row jsonb;
    created_at_probe timestamptz;
    probe_time timestamptz;
    failed_constraint text;
    v3 constant text[] := ARRAY[
        '1:V1__create_identities.sql:978026197',
        '2:V2__create_games.sql:-475367721',
        '3:V3__create_casual_leaderboard.sql:-2099425115'
    ];
    v4 constant text[] := array_append(v3, '4:V4__create_account_blocks.sql:1251638628');
    v5 constant text[] := array_append(v4, '5:V5__account_block_transitions.sql:1430792551');
    v6 constant text[] := array_append(v5, '6:V6__create_unscored_game_submissions.sql:1064014483');
    v7 constant text[] := array_append(v6, '7:V7__installation_events.sql:-171586797');
    v8 constant text[] := array_append(v7, '8:V8__revoke_during_block.sql:304763215');
    test_game uuid := gen_random_uuid();
    test_player uuid;
    test_device uuid;
BEGIN
    SELECT array_agg(CASE WHEN success AND type = 'SQL' AND installed_rank::text = version THEN
        version || ':' || script || ':' || checksum END ORDER BY installed_rank)
    INTO history FROM flyway_schema_history;

    IF history IS NULL OR history NOT IN (v3,v4,v5,v6,v7,v8) THEN
        RAISE EXCEPTION 'Unexpected Flyway history';
    END IF;
    IF history NOT IN (v7,v8) AND (to_regclass('public.installation_events') IS NOT NULL
       OR EXISTS (SELECT FROM pg_proc WHERE pronamespace='public'::regnamespace
          AND proname IN ('installation_transition','installation_audit_text','protect_installation_events'))) THEN
        RAISE EXCEPTION 'Unexpected V7 objects';
    END IF;
    IF history NOT IN (v6,v7,v8) AND to_regclass('public.unscored_game_submissions') IS NOT NULL THEN
        RAISE EXCEPTION 'Unexpected V6 table';
    END IF;
    IF history IN (v3,v4) AND (to_regclass('public.account_blocks_due') IS NOT NULL
        OR to_regclass('public.account_blocks_closed_at') IS NOT NULL
        OR EXISTS (SELECT FROM pg_proc WHERE pronamespace='public'::regnamespace
                   AND proname IN ('account_block_transition','block_account','unblock_account','expire_account'))) THEN
        RAISE EXCEPTION 'Unexpected V5 objects';
    END IF;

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
    ELSIF history IN (v4,v5,v6,v7,v8) THEN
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
        IF history IN (v5,v6,v7,v8) THEN
            FOREACH signature IN ARRAY ARRAY[
                'public.account_block_transition(text,uuid,uuid,text,text,bigint)',
                'public.block_account(uuid,uuid,text,text,bigint)',
                'public.unblock_account(uuid,uuid,text,text)',
                'public.expire_account(uuid)'
            ] LOOP
                fn := to_regprocedure(signature);
                IF fn IS NULL OR NOT EXISTS (
                    SELECT FROM pg_proc p WHERE p.oid = fn AND p.proowner = 'squares'::regrole
                    AND NOT p.prosecdef AND p.prorettype = 'text'::regtype
                    AND has_function_privilege('squares', p.oid, 'EXECUTE')
                    AND NOT has_function_privilege('identity_app', p.oid, 'EXECUTE')
                    AND NOT EXISTS (SELECT FROM aclexplode(coalesce(p.proacl, acldefault('f',p.proowner))) acl
                                    WHERE acl.grantee <> p.proowner AND acl.privilege_type = 'EXECUTE')
                ) THEN
                    RAISE EXCEPTION 'Invalid V5 function or permissions: %', signature;
                END IF;
            END LOOP;
            IF to_regclass('public.account_blocks_due') IS NULL THEN
                RAISE EXCEPTION 'Missing V5 expiry index';
            END IF;
            IF to_regclass('public.account_blocks_closed_at') IS NULL THEN
                RAISE EXCEPTION 'Missing V5 closure index';
            END IF;
            test_account := gen_random_uuid();
            test_block := gen_random_uuid();
            INSERT INTO accounts VALUES (test_account,'ACTIVE',now(),now());
            INSERT INTO account_blocks AS b (block_id,account_id,blocked_at,unblocked_at,
                reason,blocked_by,unblocked_by,unblock_reason,origin)
            VALUES (previous_block,test_account,now()-interval '2 days',now()-interval '1 day',
                'prior','first','second','closed','ADMIN') RETURNING to_jsonb(b) INTO previous_row;
            probe_time := clock_timestamp();
            IF block_account(test_account,test_block,'probe','test',86400) IS DISTINCT FROM 'CREATED' THEN
                RAISE EXCEPTION 'V5 block failed';
            END IF;
            SELECT blocked_at INTO created_at_probe
            FROM accounts JOIN account_blocks USING (account_id)
            WHERE account_id=test_account AND block_id=test_block AND status='BLOCKED'
                AND updated_at=blocked_at AND blocked_at BETWEEN probe_time AND clock_timestamp()
                AND origin='ADMIN' AND blocked_by='probe' AND reason='test'
                AND unblocked_at IS NULL AND unblocked_by IS NULL AND unblock_reason IS NULL
                AND scheduled_end_at=blocked_at+interval '86400 seconds'
                AND effective_period=tstzrange(blocked_at,scheduled_end_at,'[)');
            IF NOT FOUND OR (SELECT count(*) FROM account_blocks WHERE account_id=test_account) <> 2
                OR NOT EXISTS (SELECT FROM account_blocks b WHERE block_id=previous_block
                               AND to_jsonb(b)=previous_row) THEN
                RAISE EXCEPTION 'V5 inconsistent block';
            END IF;
            probe_time := clock_timestamp();
            IF unblock_account(test_account,test_block,'closer','end') IS DISTINCT FROM 'UNBLOCKED' THEN
                RAISE EXCEPTION 'V5 unblock failed';
            END IF;
            IF NOT EXISTS (
                SELECT FROM accounts JOIN account_blocks USING (account_id)
                WHERE account_id=test_account AND block_id=test_block AND status='ACTIVE'
                    AND blocked_at=created_at_probe AND scheduled_end_at=blocked_at+interval '86400 seconds'
                    AND origin='ADMIN' AND blocked_by='probe' AND reason='test'
                    AND updated_at=unblocked_at AND unblocked_at BETWEEN probe_time AND clock_timestamp()
                    AND unblocked_at<scheduled_end_at AND unblocked_by='closer' AND unblock_reason='end'
                    AND effective_period=tstzrange(blocked_at,unblocked_at,'[)')
            ) OR (SELECT count(*) FROM account_blocks WHERE account_id=test_account) <> 2
                OR NOT EXISTS (SELECT FROM account_blocks b WHERE block_id=previous_block
                               AND to_jsonb(b)=previous_row) THEN
                RAISE EXCEPTION 'V5 inconsistent unblock';
            END IF;
            test_account := gen_random_uuid();
            INSERT INTO accounts VALUES (test_account,'BLOCKED',now(),now());
            INSERT INTO account_blocks (block_id,account_id,blocked_at,scheduled_end_at,reason,blocked_by,origin)
            VALUES (gen_random_uuid(),test_account,now()-interval '2 hours',now()-interval '1 hour','probe','test','ADMIN');
            IF expire_account(test_account) IS DISTINCT FROM 'EXPIRED' THEN
                RAISE EXCEPTION 'V5 expiry failed';
            END IF;
            IF NOT EXISTS (SELECT FROM accounts JOIN account_blocks USING (account_id)
                           WHERE account_id=test_account AND status='ACTIVE' AND unblocked_by='system:expiry'
                           AND updated_at=unblocked_at AND upper(effective_period)=scheduled_end_at) THEN
                RAISE EXCEPTION 'V5 inconsistent expiry';
            END IF;
            RAISE NOTICE 'Validated V5 transitions and privileges';
        END IF;
    END IF;
    IF history IN (v6,v7,v8) THEN
        IF to_regclass('public.unscored_game_submissions') IS NULL THEN
            RAISE EXCEPTION 'Missing V6 table';
        END IF;
        IF (SELECT array_agg(attname || ':' || format_type(atttypid, atttypmod) ORDER BY attnum)
            FROM pg_attribute WHERE attrelid='unscored_game_submissions'::regclass
              AND attnum > 0 AND NOT attisdropped) IS DISTINCT FROM ARRAY[
                'game_id:uuid','submitted_by_account_id:uuid','submitted_by_player_id:uuid',
                'installation_id:uuid','submitted_by_seat:character varying(8)','network:boolean',
                'finished_at:timestamp with time zone','received_at:timestamp with time zone',
                'payload_hash:bytea','semantic_payload_hash:bytea']
           OR EXISTS (SELECT FROM pg_attribute a WHERE attrelid='unscored_game_submissions'::regclass
                      AND attnum > 0 AND NOT attisdropped AND (NOT attnotnull OR NOT EXISTS (
                          SELECT FROM pg_constraint WHERE conrelid=a.attrelid AND contype='n'
                          AND conkey=ARRAY[a.attnum])))
           OR EXISTS (SELECT FROM pg_constraint WHERE conrelid='unscored_game_submissions'::regclass
                      AND (NOT convalidated OR NOT conenforced OR condeferrable))
           OR (SELECT array_agg(pg_get_constraintdef(oid) ORDER BY pg_get_constraintdef(oid) COLLATE "C")
               FROM pg_constraint WHERE conrelid='unscored_game_submissions'::regclass
               AND contype IN ('p','f','u')) IS DISTINCT FROM ARRAY[
                   'FOREIGN KEY (submitted_by_account_id) REFERENCES accounts(account_id)',
                   'FOREIGN KEY (submitted_by_account_id, installation_id) REFERENCES installations(account_id, installation_id)',
                   'FOREIGN KEY (submitted_by_player_id) REFERENCES player_identities(player_id)',
                   'PRIMARY KEY (game_id, submitted_by_player_id)']
           OR (SELECT count(*) FROM pg_index WHERE indrelid='unscored_game_submissions'::regclass
               AND indisunique) <> 1
           OR (SELECT count(*) FROM pg_constraint WHERE conrelid='unscored_game_submissions'::regclass
               AND contype='c' AND conname IN ('unscored_seat','unscored_payload','unscored_semantic')) <> 3 THEN
            RAISE EXCEPTION 'Incomplete V6 protections';
        END IF;
        IF EXISTS (SELECT FROM unscored_game_submissions u
                   WHERE NOT EXISTS (SELECT FROM player_identities p
                       WHERE p.player_id=u.submitted_by_player_id AND p.account_id=u.submitted_by_account_id)
                      OR submitted_by_seat NOT IN ('RED','BLUE') OR octet_length(payload_hash) <> 32
                      OR octet_length(semantic_payload_hash) <> 32) THEN
            RAISE EXCEPTION 'Invalid V6 receipt or ownership';
        END IF;
        IF EXISTS (SELECT FROM unscored_game_submissions JOIN game_submissions
                   USING (game_id, submitted_by_player_id)) THEN
            RAISE EXCEPTION 'Overlapping V6 decision';
        END IF;

        CREATE TEMP TABLE scores_before ON COMMIT DROP AS TABLE casual_leaderboard;
        FOR i IN 1..2 LOOP
            test_account := gen_random_uuid();
            test_player := gen_random_uuid();
            test_device := gen_random_uuid();
            INSERT INTO accounts VALUES (test_account,'ACTIVE',now(),now());
            INSERT INTO player_identities VALUES (test_player,test_account,now(),now());
            INSERT INTO installations VALUES (test_account,test_device,'WINDOWS','test','test','cs',now(),now(),NULL);
            INSERT INTO unscored_game_submissions VALUES
                (test_game,test_account,test_player,test_device,'RED',true,start_time,planned,
                 sha256('payload'),sha256('semantic'));
        END LOOP;
        UPDATE unscored_game_submissions SET submitted_by_seat='BLUE'
            WHERE game_id=test_game AND submitted_by_player_id=test_player;
        BEGIN
            INSERT INTO unscored_game_submissions SELECT * FROM unscored_game_submissions
                WHERE game_id=test_game AND submitted_by_player_id=test_player;
            RAISE EXCEPTION 'V6 accepted duplicate';
        EXCEPTION WHEN unique_violation THEN NULL;
        END;
        FOR probe IN SELECT * FROM (VALUES
            ('seat', $$submitted_by_seat='OTHER'$$),
            ('payload', $$payload_hash=repeat('a',31)::bytea$$),
            ('payload', $$payload_hash=repeat('a',33)::bytea$$),
            ('semantic', $$semantic_payload_hash=repeat('a',31)::bytea$$),
            ('semantic', $$semantic_payload_hash=repeat('a',33)::bytea$$)
        ) AS cases(kind, assignment)
        LOOP
            BEGIN
                EXECUTE 'UPDATE unscored_game_submissions SET ' || probe.assignment ||
                    ' WHERE game_id=$1 AND submitted_by_player_id=$2' USING test_game,test_player;
                RAISE EXCEPTION 'V6 accepted invalid %', probe.kind;
            EXCEPTION WHEN check_violation THEN
                GET STACKED DIAGNOSTICS failed_constraint = CONSTRAINT_NAME;
                IF failed_constraint IS DISTINCT FROM 'unscored_' || probe.kind THEN RAISE; END IF;
            END;
        END LOOP;
        IF (SELECT count(*) FROM unscored_game_submissions WHERE game_id=test_game) <> 2
           OR EXISTS (SELECT FROM games WHERE game_id=test_game)
           OR EXISTS (SELECT FROM game_players WHERE game_id=test_game)
           OR EXISTS (SELECT FROM game_submissions WHERE game_id=test_game)
           OR EXISTS ((TABLE scores_before EXCEPT ALL TABLE casual_leaderboard)
                      UNION ALL (TABLE casual_leaderboard EXCEPT ALL TABLE scores_before)) THEN
            RAISE EXCEPTION 'V6 receipt affected games or scores';
        END IF;
        RAISE NOTICE 'Validated V6 unscored submissions';
    END IF;
    IF history IN (v7,v8) THEN
        IF to_regclass('public.installation_events') IS NULL THEN
            RAISE EXCEPTION 'Missing V7 table';
        END IF;
        FOR probe IN SELECT * FROM (VALUES
            ('public.installation_transition(uuid,uuid,text,bigint,uuid,text,text)','record'),
            ('public.installation_audit_text(text,integer)','boolean'),
            ('public.protect_installation_events()','trigger')
        ) AS signatures(name, result) LOOP
            fn := to_regprocedure(probe.name);
            IF fn IS NULL OR NOT EXISTS (
                SELECT FROM pg_proc p WHERE p.oid=fn AND p.proowner='squares'::regrole AND NOT p.prosecdef
                  AND p.prorettype=probe.result::regtype
                  AND 'search_path=pg_catalog, pg_temp'=ANY(p.proconfig)
                  AND has_function_privilege('squares',p.oid,'EXECUTE')
                  AND NOT has_function_privilege('identity_app',p.oid,'EXECUTE')
                  AND NOT EXISTS (SELECT FROM aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
                                  WHERE a.grantee<>p.proowner)) THEN
                RAISE EXCEPTION 'Invalid V7 function or permissions';
            END IF;
        END LOOP;
        IF NOT EXISTS (SELECT FROM pg_class c WHERE c.oid='installation_events'::regclass
                AND c.relowner='squares'::regrole AND c.relkind='r'
                AND NOT EXISTS (SELECT FROM aclexplode(coalesce(c.relacl,acldefault('r',c.relowner))) a
                                WHERE a.grantee<>c.relowner))
            OR (SELECT count(*) FROM pg_attribute WHERE attrelid='installation_events'::regclass
                AND NOT attisdropped AND attnotnull AND attname IN
                ('request_id','account_id','installation_id','revision','action','occurred_at','origin','db_role'))<>8
            OR (SELECT count(*) FROM pg_constraint k LEFT JOIN pg_index i ON i.indexrelid=k.conindid
                WHERE k.conrelid='installation_events'::regclass AND k.convalidated AND k.conenforced AND
                ((k.contype IN ('p','u','f') AND i.indisvalid AND i.indisready AND pg_get_constraintdef(k.oid) IN
                    ('PRIMARY KEY (request_id)','UNIQUE (account_id, installation_id, revision)',
                     'FOREIGN KEY (account_id, installation_id) REFERENCES installations(account_id, installation_id)',
                     'FOREIGN KEY (account_id, installation_id, previous_revision) REFERENCES installation_events(account_id, installation_id, revision)'))
                 OR (k.contype='c' AND k.conname IN ('installation_events_order','installation_events_audit'))))<>6
            OR NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid='installation_events'::regclass
                AND tgname='installation_events_immutable' AND tgenabled IN ('O','A') AND tgtype=58
                AND tgfoid='protect_installation_events()'::regprocedure) THEN
            RAISE EXCEPTION 'Incomplete V7 protections';
        END IF;

        IF EXISTS (SELECT FROM (
                SELECT e.*, row_number() OVER (PARTITION BY account_id,installation_id ORDER BY revision) AS seq
                FROM installation_events e
            ) h LEFT JOIN installations i USING(account_id,installation_id)
            WHERE i.account_id IS NULL OR revision<>seq
               OR previous_revision IS DISTINCT FROM nullif(seq-1,0)
               OR action<>CASE WHEN seq%2=1 THEN 'REVOKE' ELSE 'ALLOW' END
               OR NOT ((origin='LEGACY' AND seq=1 AND actor IS NULL AND reason IS NULL)
                   OR (origin='ADMIN' AND isfinite(occurred_at)
                       AND installation_audit_text(actor,100) AND installation_audit_text(reason,500)))) THEN
            RAISE EXCEPTION 'Invalid V7 event chain';
        END IF;
        IF EXISTS (SELECT FROM installations i LEFT JOIN LATERAL (
                SELECT action,occurred_at FROM installation_events e
                WHERE e.account_id=i.account_id AND e.installation_id=i.installation_id
                ORDER BY revision DESC LIMIT 1
            ) last_event ON true
            WHERE i.revoked_at IS DISTINCT FROM CASE WHEN last_event.action='REVOKE'
                THEN last_event.occurred_at END) THEN
            RAISE EXCEPTION 'V7 state mismatch';
        END IF;

        -- The V6 probe created this active pair within the enclosing rollback.
        FOR probe IN SELECT * FROM (VALUES ('order',2::bigint,'REVOKE','test'),('audit',1,'REVOKE',' '))
                AS bad(kind,rev,op,who) LOOP
            BEGIN
                INSERT INTO installation_events VALUES (gen_random_uuid(),test_account,test_device,
                    probe.rev,NULL,probe.op,now(),'ADMIN',probe.who,'test',current_user);
                RAISE EXCEPTION 'V7 accepted invalid %', probe.kind;
            EXCEPTION WHEN check_violation THEN
                GET STACKED DIAGNOSTICS failed_constraint = CONSTRAINT_NAME;
                IF failed_constraint IS DISTINCT FROM 'installation_events_' || probe.kind THEN RAISE; END IF;
            END;
        END LOOP;
        IF (SELECT outcome FROM installation_transition(test_account,test_device,'REVOKE',0,
            test_block,'test','test')) IS DISTINCT FROM 'APPLIED' THEN
            RAISE EXCEPTION 'V7 transition failed';
        END IF;
        IF NOT EXISTS (
            SELECT FROM installation_events e JOIN installations i USING(account_id,installation_id)
            WHERE request_id=test_block AND revision=1 AND action='REVOKE' AND occurred_at=i.revoked_at
              AND account_id=test_account AND installation_id=test_device AND db_role='squares') THEN
            RAISE EXCEPTION 'V7 inconsistent revoke';
        END IF;
        IF (SELECT outcome FROM installation_transition(test_account,test_device,'ALLOW',1,
            gen_random_uuid(),'test','test')) IS DISTINCT FROM 'APPLIED' THEN
            RAISE EXCEPTION 'V7 transition failed';
        END IF;
        IF NOT EXISTS (
            SELECT FROM installation_events e JOIN installations i USING(account_id,installation_id)
            WHERE revision=2 AND previous_revision=1 AND action='ALLOW' AND i.revoked_at IS NULL
              AND account_id=test_account AND installation_id=test_device) THEN
            RAISE EXCEPTION 'V7 inconsistent allow';
        END IF;
        BEGIN
            DELETE FROM installation_events WHERE request_id=test_block;
            RAISE EXCEPTION 'V7 mutable history';
        EXCEPTION WHEN SQLSTATE '55000' THEN NULL;
        END;
        -- Same signature in V7 and V8. Exercise the policy on the synthetic pair only.
        test_block := gen_random_uuid();
        IF block_account(test_account,test_block,'test','test') IS DISTINCT FROM 'CREATED' THEN
            RAISE EXCEPTION 'Cannot prepare blocked installation probe';
        END IF;
        IF (SELECT outcome FROM installation_transition(test_account,test_device,'REVOKE',2,
                gen_random_uuid(),'test','test')) IS DISTINCT FROM
                (CASE WHEN history = v8 THEN 'APPLIED' ELSE 'BLOCKED' END) THEN
            RAISE EXCEPTION 'Blocked revoke policy mismatch';
        END IF;
        IF (SELECT outcome FROM installation_transition(test_account,test_device,'ALLOW',
                CASE WHEN history = v8 THEN 3 ELSE 2 END,gen_random_uuid(),'test','test'))
                IS DISTINCT FROM 'BLOCKED' THEN
            RAISE EXCEPTION 'Blocked allow policy mismatch';
        END IF;
        IF unblock_account(test_account,test_block,'test','test') IS DISTINCT FROM 'UNBLOCKED' THEN
            RAISE EXCEPTION 'Cannot release probe block';
        END IF;
        IF (SELECT count(*) FROM installation_events WHERE account_id=test_account AND installation_id=test_device)
                <> (CASE WHEN history = v8 THEN 3 ELSE 2 END)
            OR NOT EXISTS (
                SELECT FROM installations i JOIN accounts a USING(account_id)
                WHERE account_id=test_account AND installation_id=test_device AND a.status='ACTIVE'
                AND ((history = v7 AND i.revoked_at IS NULL) OR (history = v8 AND EXISTS (
                    SELECT FROM installation_events e WHERE e.account_id=test_account
                    AND e.installation_id=test_device AND e.revision=3 AND e.action='REVOKE'
                    AND e.origin='ADMIN' AND e.occurred_at=i.revoked_at)))) THEN
            RAISE EXCEPTION 'Invalid installation after unblock';
        END IF;
        RAISE NOTICE 'Validated V7 installation history';
    END IF;
END
$check$;
ROLLBACK;
SQL
test "$(docker exec "$container" psql -U postgres -d identity_db -Atc \
    "select count(*) from realm where name='squares' and enabled")" = 1
echo "Both database restores passed."
