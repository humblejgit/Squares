#!/bin/bash
# Offline regression of the packaged restore check. Only synthetic data and private containers.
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
export MSYS_NO_PATHCONV=1 COMPOSE_DISABLE_ENV_FILE=1
unset COMPOSE_FILE COMPOSE_ENV_FILES
export COMPOSE_PROJECT_NAME="squares-restore-${RANDOM}-$$"
export SQUARES_HOST=squares.test BREVO_FROM=test@squares.test TRAEFIK_TRUSTED_IP=192.0.2.17
cp restore-test.sh compose.yaml "$tmp/"
image=$(cd "$tmp" && docker compose config --images db | grep '^postgres:18\.4-alpine')
container=$(docker run --rm -d --network none --user 70:70 --cap-drop ALL \
    --security-opt no-new-privileges --memory 512m --cpus 0.5 --pids-limit 96 \
    -e POSTGRES_HOST_AUTH_METHOD=trust "$image" -c listen_addresses='')
for i in {1..90}; do
    if docker exec "$container" sh -c 'test "$(cat /proc/1/comm)" = postgres && pg_isready -q -U postgres'; then break; fi
    sleep 1
done
sql() {
    docker exec -i "$container" psql -X -qAt -U postgres -d "$1" -v ON_ERROR_STOP=1
}
sql postgres <<'SQL'
SHOW server_version;
CREATE ROLE squares;
CREATE ROLE identity_app;
CREATE DATABASE squares OWNER squares;
CREATE DATABASE identity_db OWNER identity_app;
REVOKE ALL ON DATABASE squares FROM PUBLIC;
REVOKE ALL ON DATABASE identity_db FROM PUBLIC;
SQL
sql identity_db <<'SQL'
SET ROLE identity_app;
CREATE TABLE realm(name text, enabled boolean);
INSERT INTO realm VALUES ('squares',true);
SQL
docker exec "$container" pg_dump -U postgres -Fc --no-acl identity_db > "$tmp/identity_db.dump"
identity=../../identity-server/src/main/resources/db/migration
games=../../squares-server/src/main/resources/db/migration
# The Java migration test covers Flyway itself. Here only the history fields used by the script are needed.
{
    echo 'SET ROLE squares; BEGIN;'
    cat "$identity/V1__create_identities.sql" "$games/V2__create_games.sql" "$games/V3__create_casual_leaderboard.sql"
    cat <<'SQL'
CREATE TABLE flyway_schema_history(installed_rank int, version text, type text, script text, checksum int, success boolean);
INSERT INTO flyway_schema_history VALUES
    (1,'1','SQL','V1__create_identities.sql',978026197,true),
    (2,'2','SQL','V2__create_games.sql',-475367721,true),
    (3,'3','SQL','V3__create_casual_leaderboard.sql',-2099425115,true);
INSERT INTO accounts VALUES (gen_random_uuid(),'BLOCKED',now(),now());
COMMIT;
SQL
} | sql squares

failures=0
check_archive() {
    docker exec "$container" pg_dump -U postgres -Fc --no-acl squares > "$tmp/squares.dump"
    (cd "$tmp" && sha256sum squares.dump identity_db.dump > SHA256SUMS &&
        tar -cf pair.tar squares.dump identity_db.dump SHA256SUMS)
    check_pair "$@"
}
check_pair() {
    local name=$1 input=$2 expected=$3 result=0
    # Record only the disposable container launched by this invocation.
    export RESTORE_ID="$tmp/restore.id"
    : > "$RESTORE_ID"
    if [[ $input == stdin ]]; then
        bash "$tmp/restore-test.sh" - < "$tmp/pair.tar" > "$tmp/result" 2>&1 || result=$?
    else
        bash "$tmp/restore-test.sh" pair.tar > "$tmp/result" 2>&1 || result=$?
    fi
    echo "$name ($input) exit $result"
    if [[ -s $RESTORE_ID ]]; then
        local id
        read -r id < "$RESTORE_ID"
        [[ $id =~ ^[0-9a-f]{64}$ ]]
        for attempt in {1..20}; do
            [[ -z $(docker ps -aq --filter "id=$id") ]] && break
            sleep 1
        done
        [[ -z $(docker ps -aq --filter "id=$id") ]] || { echo "Restore container remains" >&2; exit 1; }
    elif [[ $expected != manifest ]]; then
        echo "Restore did not start" >&2; exit 1
    fi
    if [[ $expected == pass ]]; then
        if [[ $result == 0 ]] && grep -q 'Both database restores passed' "$tmp/result" &&
            grep -q '^Probe rollback verified' "$tmp/result" && grep -q '^ROLLBACK' "$tmp/result"; then return; fi
    elif [[ $expected == manifest && $result == 1 && ! -s $RESTORE_ID ]]; then
        return
    elif [[ $result == 3 ]] && grep -Fq "$expected" "$tmp/result"; then
        return
    fi
    cat "$tmp/result" >&2
    failures=$((failures+1))
}

docker() {
    if [[ $1 == run ]]; then
        command docker "$@" | tee "$RESTORE_ID"
    else
        command docker "$@"
    fi
}
export -f docker
check_archive V3 file pass
(cd "$tmp" && sha256sum squares.dump > SHA256SUMS && tar -cf pair.tar squares.dump identity_db.dump SHA256SUMS)
check_pair partialManifest file manifest
(cd "$tmp" && sha256sum squares.dump identity_db.dump > SHA256SUMS &&
    printf x >> identity_db.dump && tar -cf pair.tar squares.dump identity_db.dump SHA256SUMS)
check_pair badIdentity stdin manifest
docker exec "$container" pg_dump -U postgres -Fc --no-acl identity_db > "$tmp/identity_db.dump"
{
    echo 'SET ROLE squares; BEGIN;'
    cat "$identity/V4__create_account_blocks.sql"
    echo "INSERT INTO flyway_schema_history VALUES (4,'4','SQL','V4__create_account_blocks.sql',1251638628,true); COMMIT;"
} | sql squares
check_archive V4 stdin pass

# Each fault starts from the same valid V4 and leaves the history and dump hashes consistent.
sql postgres <<< 'CREATE DATABASE pristine TEMPLATE squares OWNER squares;'
fault() {
    sql postgres <<< 'DROP DATABASE squares; CREATE DATABASE squares TEMPLATE pristine OWNER squares; REVOKE ALL ON DATABASE squares FROM PUBLIC;'
    sql squares <<< "SET ROLE squares; $2"
    check_archive "$1" file "$3"
}
fault check "ALTER TABLE account_blocks DROP CONSTRAINT account_blocks_reason,
    ADD CONSTRAINT account_blocks_reason CHECK (true);" "V4 accepted invalid reason"
fault expression "ALTER TABLE account_blocks ALTER COLUMN effective_period SET EXPRESSION AS
    (tstzrange(blocked_at,scheduled_end_at,'[)'));" "V4 invalid early closure"
fault nullable "ALTER TABLE account_blocks ALTER COLUMN account_id DROP NOT NULL;" "Incomplete V4"
sql squares <<'SQL'
SET ROLE squares;
CREATE TEMP TABLE flags(n integer, CONSTRAINT disabled CHECK(n > 0) NOT ENFORCED);
ALTER TABLE flags ADD CONSTRAINT pending CHECK(n > 0) NOT VALID;
SELECT conname,conenforced,convalidated FROM pg_constraint WHERE conrelid='flags'::regclass ORDER BY conname;
SQL
sql postgres <<< 'CREATE DATABASE v4_source TEMPLATE pristine OWNER squares;'
{
    echo 'SET ROLE squares; BEGIN;'
    cat "$identity/V5__account_block_transitions.sql"
    echo "INSERT INTO flyway_schema_history VALUES (5,'5','SQL','V5__account_block_transitions.sql',1430792551,true); COMMIT;"
} | sql v4_source
sql postgres <<< 'DROP DATABASE squares; ALTER DATABASE v4_source RENAME TO squares; REVOKE ALL ON DATABASE squares FROM PUBLIC;'
check_archive V5 file pass
sql postgres <<< 'CREATE DATABASE valid_v5 TEMPLATE squares OWNER squares;'
# Preserve signatures, ownership and ACLs. Simulate success without changing either table.
sql squares <<'SQL'
SET ROLE squares;
CREATE OR REPLACE FUNCTION unblock_account(uuid,uuid,text,text)
RETURNS text LANGUAGE sql SECURITY INVOKER AS $$ SELECT 'UNBLOCKED'::text $$;
SQL
check_archive noopUnblock stdin 'V5 inconsistent unblock'
sql squares <<'SQL'
SET ROLE squares;
CREATE OR REPLACE FUNCTION block_account(uuid,uuid,text,text,bigint DEFAULT NULL)
RETURNS text LANGUAGE sql SECURITY INVOKER AS $$ SELECT 'CREATED'::text $$;
SQL
check_archive noopBoth file 'V5 inconsistent block'
sql squares <<< 'SET ROLE squares; ALTER FUNCTION expire_account(uuid) SECURITY DEFINER;'
check_archive unsafeV5 stdin 'Invalid V5 function or permissions'
sql postgres <<< 'DROP DATABASE squares; CREATE DATABASE squares TEMPLATE valid_v5 OWNER squares; REVOKE ALL ON DATABASE squares FROM PUBLIC;'
{
    echo 'SET ROLE squares; BEGIN;'
    cat "$games/V6__create_unscored_game_submissions.sql"
    cat <<'SQL'
INSERT INTO flyway_schema_history VALUES (6,'6','SQL','V6__create_unscored_game_submissions.sql',1064014483,true);
INSERT INTO accounts VALUES (gen_random_uuid(),'ACTIVE',now(),now());
INSERT INTO player_identities SELECT gen_random_uuid(),account_id,now(),now() FROM accounts;
INSERT INTO installations SELECT account_id,gen_random_uuid(),'WINDOWS','test','test','cs',now(),now(),NULL FROM accounts;
INSERT INTO unscored_game_submissions
    SELECT gen_random_uuid(),account_id,player_id,installation_id,'BLUE',true,now(),now(),sha256('a'),sha256('b')
    FROM player_identities JOIN installations USING (account_id) LIMIT 1;
COMMIT;
SQL
} | sql squares
check_archive V6 stdin pass
sql postgres <<< 'DROP DATABASE pristine; CREATE DATABASE pristine TEMPLATE squares OWNER squares;'
fault checksum "UPDATE flyway_schema_history SET checksum=0 WHERE version='6';" 'Unexpected Flyway history'
fault missing 'DROP TABLE unscored_game_submissions;' 'Missing V6 table'
fault key 'ALTER TABLE unscored_game_submissions DROP CONSTRAINT unscored_game_submissions_pkey;' 'Incomplete V6 protections'
fault hash 'ALTER TABLE unscored_game_submissions DROP CONSTRAINT unscored_semantic,
    ADD CONSTRAINT unscored_semantic CHECK (true);' 'V6 accepted invalid semantic'
fault pending 'ALTER TABLE unscored_game_submissions DROP CONSTRAINT unscored_payload,
    ADD CONSTRAINT unscored_payload CHECK (octet_length(payload_hash)=32) NOT VALID;' 'Incomplete V6 protections'
fault owner 'UPDATE unscored_game_submissions u SET submitted_by_player_id=p.player_id
    FROM player_identities p WHERE p.account_id<>u.submitted_by_account_id;' 'Invalid V6 receipt or ownership'
fault overlap "INSERT INTO game_submissions SELECT gen_random_uuid(),game_id,submitted_by_account_id,
    submitted_by_player_id,installation_id,'{}',payload_hash,'ACCEPTED',now(),now()
    FROM unscored_game_submissions;" 'Overlapping V6 decision'
fault history "DELETE FROM flyway_schema_history WHERE version='6';" 'Unexpected V6 table'
fault gap "DELETE FROM flyway_schema_history WHERE version='4';" 'Unexpected Flyway history'
fault failed "UPDATE flyway_schema_history SET success=false WHERE version='6';" 'Unexpected Flyway history'

# Empty history and V6 with an existing revocation are separate upgrade paths.
upgrade_v7() {
    {
        echo 'SET ROLE squares; BEGIN;'
        cat "$identity/V7__installation_events.sql"
        echo "INSERT INTO flyway_schema_history VALUES (7,'7','SQL','V7__installation_events.sql',-171586797,true); COMMIT;"
    } | sql squares
}
reset_source() {
    sql postgres <<< 'DROP DATABASE squares; CREATE DATABASE squares TEMPLATE pristine OWNER squares; REVOKE ALL ON DATABASE squares FROM PUBLIC;'
}
reset_source
upgrade_v7
check_archive V7empty file pass
reset_source
sql squares <<< "UPDATE installations SET revoked_at='2025-05-04 10:11:12.123456Z';"
upgrade_v7
sql squares <<'SQL'
SET ROLE squares;
SELECT 1 / (outcome='APPLIED')::int FROM installations i JOIN accounts a USING(account_id)
CROSS JOIN LATERAL installation_transition(i.account_id,i.installation_id,'ALLOW',1,gen_random_uuid(),'test','test')
WHERE a.status='ACTIVE';
SQL
check_archive V7legacy stdin pass
sql postgres <<< 'DROP DATABASE pristine; CREATE DATABASE pristine TEMPLATE squares OWNER squares;'
fault V7checksum "UPDATE flyway_schema_history SET checksum=0 WHERE version='7';" 'Unexpected Flyway history'
fault V7onV6 "DELETE FROM flyway_schema_history WHERE version='7';" 'Unexpected V7 objects'
fault V7missing 'DROP TABLE installation_events;' 'Missing V7 table'
fault V7trigger 'DROP TRIGGER installation_events_immutable ON installation_events;' 'Incomplete V7 protections'
fault V7constraint 'ALTER TABLE installation_events DROP CONSTRAINT installation_events_order,
    ADD CONSTRAINT installation_events_order CHECK (true);' 'V7 accepted invalid order'
fault V7unsafe 'ALTER FUNCTION protect_installation_events() SECURITY DEFINER;' 'Invalid V7 function or permissions'
fault V7open 'UPDATE installations SET revoked_at=NULL;' 'V7 state mismatch'
fault V7closed 'UPDATE installations SET revoked_at=now() WHERE revoked_at IS NULL;' 'V7 state mismatch'
fault V7time "UPDATE installations SET revoked_at=revoked_at+interval '1 microsecond';" 'V7 state mismatch'
fault V7oldGuard 'ALTER TABLE unscored_game_submissions DROP CONSTRAINT unscored_payload;' 'Incomplete V6 protections'
# --no-acl discards source grants. Inject an unsafe grant only in a private copy after pg_restore.
reset_source
sed '/^BEGIN;$/i GRANT EXECUTE ON FUNCTION public.protect_installation_events() TO PUBLIC;' restore-test.sh > "$tmp/restore-test.sh"
check_archive V7acl file 'Invalid V7 function or permissions'
cp restore-test.sh "$tmp/restore-test.sh"

v8="$identity/V8__revoke_during_block.sql"
reset_source
{ echo 'SET ROLE squares;'; cat "$v8"; } | sql squares
check_archive V7withV8 file 'Blocked revoke policy mismatch'
sql squares <<'SQL'
SET ROLE squares;
INSERT INTO flyway_schema_history VALUES (8,'8','SQL','V8__revoke_during_block.sql',304763215,true);
DO $$
DECLARE
    pair installations%ROWTYPE;
BEGIN
    SELECT i.* INTO STRICT pair FROM installations i JOIN accounts USING(account_id) WHERE status='ACTIVE';
    IF block_account(pair.account_id,gen_random_uuid(),'test','test') IS DISTINCT FROM 'CREATED' THEN
        RAISE EXCEPTION 'V8 fixture block failed';
    END IF;
    IF (SELECT outcome FROM installation_transition(pair.account_id,pair.installation_id,
            'REVOKE',2,gen_random_uuid(),'test','test')) IS DISTINCT FROM 'APPLIED' THEN
        RAISE EXCEPTION 'V8 fixture revoke failed';
    END IF;
END $$;
SQL
check_archive V8blocked stdin pass
sql postgres <<< 'DROP DATABASE pristine; CREATE DATABASE pristine TEMPLATE squares OWNER squares;'
fault V8checksum "UPDATE flyway_schema_history SET checksum=0 WHERE version='8';" 'Unexpected Flyway history'
fault V8oldGuard 'DROP TRIGGER installation_events_immutable ON installation_events;' 'Incomplete V7 protections'
reset_source
{
    echo 'SET ROLE squares;'
    sed -n '/^CREATE FUNCTION public.installation_transition(/,/^\$transition\$;$/p' "$identity/V7__installation_events.sql" |
        sed 's/^CREATE FUNCTION/CREATE OR REPLACE FUNCTION/'
} | sql squares
check_archive V8withV7 file 'Blocked revoke policy mismatch'

# Continue from the valid blocked V8, never from the preceding damaged copy.
reset_source
for level in 9 10; do
    if [[ $level == 9 ]]; then
        script=V9__prepare_account_removal.sql
        checksum=-1038607319
    else
        script=V10__track_game_history_revisions.sql
        checksum=2106309695
    fi
    {
        echo 'SET ROLE squares; BEGIN;'
        cat "$games/$script"
        echo "INSERT INTO flyway_schema_history VALUES ($level,'$level','SQL','$script',$checksum,true); COMMIT;"
    } | sql squares
    sql postgres <<< 'DROP DATABASE pristine; CREATE DATABASE pristine TEMPLATE squares OWNER squares;'
    check_archive "V${level}blocked" stdin pass
    fault "V${level}checksum" "UPDATE flyway_schema_history SET checksum=0 WHERE version='$level';" 'Unexpected Flyway history'
    fault "V${level}objects" "DELETE FROM flyway_schema_history WHERE version='$level';" "Unexpected V$level"
    fault "V${level}oldGuard" 'DROP TRIGGER installation_events_immutable ON installation_events;' 'Incomplete V7 protections'
    fault "V${level}aliasTrigger" 'ALTER TABLE removal_aliases DISABLE TRIGGER keep_alias;' 'Invalid V9 trigger or function'
    reset_source
    {
        echo 'SET ROLE squares;'
        sed -n '/^CREATE FUNCTION public.installation_transition(/,/^\$transition\$;$/p' "$identity/V7__installation_events.sql" |
            sed 's/^CREATE FUNCTION/CREATE OR REPLACE FUNCTION/'
    } | sql squares
    check_archive "V${level}withV7" file 'Blocked revoke policy mismatch'
    fault "V${level}negative" 'ALTER TABLE reserved_handles DROP CONSTRAINT reserved_handles_key_version_check,
        ADD CHECK (key_version <> 0);' 'V9 accepted invalid reservation'
    for edge in wide start; do
        bounds='rank_from,rank_to+1 AS rank_to'
        if [[ $edge == start ]]; then bounds='rank_from-1 AS rank_from,rank_to'; fi
        fault "V${level}$edge" "ALTER VIEW casual_public_standings RENAME TO valid_standings;
            CREATE VIEW casual_public_standings AS SELECT row_no,$bounds,player_id,handle,display_name,
                revision,created_at,games,wins,draws,losses,total_score FROM valid_standings;" 'Invalid V9 public standings'
    done
    reset_source
    if [[ $level == 9 ]]; then
        fault V9owner 'ALTER TABLE removal_aliases DROP CONSTRAINT removal_aliases_player_id_account_id_fkey;' 'Incomplete V9 keys or ownership'
        fault V9length 'ALTER TABLE reserved_handles DROP CONSTRAINT reserved_handles_handle_mac_check;' 'V9 accepted invalid reservation'
        fault V9version 'ALTER TABLE reserved_handles DROP CONSTRAINT reserved_handles_key_version_check;' 'V9 accepted invalid reservation'
        fault V9rank "ALTER VIEW casual_public_standings RENAME TO valid_standings;
            CREATE VIEW casual_public_standings AS
            SELECT row_no,rank_from,rank_from AS rank_to,player_id,handle,display_name,
                revision,created_at,games,wins,draws,losses,total_score FROM valid_standings;" 'Invalid V9 public standings'
        reset_source
        sql squares <<'SQL'
SET ROLE squares;
INSERT INTO games SELECT gen_random_uuid(),'{}',sha256('game'),'UNVERIFIED',false,now(),now(),now(),now();
INSERT INTO games SELECT game_id,'{}',sha256('mixed'),'UNVERIFIED',false,now(),now(),now(),now()
    FROM unscored_game_submissions;
INSERT INTO unscored_game_submissions SELECT gen_random_uuid(),submitted_by_account_id,submitted_by_player_id,
    installation_id,'RED',true,now(),now(),payload_hash,semantic_payload_hash FROM unscored_game_submissions;
SQL
    fi
done
fault V10gap "DELETE FROM flyway_schema_history WHERE version='8';" 'Unexpected Flyway history'
fault V10duplicate "INSERT INTO flyway_schema_history SELECT * FROM flyway_schema_history WHERE version='9';" 'Unexpected Flyway history'
fault V10failed "UPDATE flyway_schema_history SET success=false WHERE version='9';" 'Unexpected Flyway history'
fault V11 "INSERT INTO flyway_schema_history VALUES(11,'11','SQL','V11__future.sql',1,true);" 'Unexpected Flyway history'
fault V10missing 'DROP TABLE game_history_revisions;' 'Missing V10 table'
fault V10weak 'ALTER TABLE game_history_revisions DROP CONSTRAINT game_history_revisions_revision_check,
    ADD CHECK (true);' 'Incomplete V10 protections'
# NOT VALID still marks the attribute NOT NULL, even with an older NULL row.
nullable='ALTER TABLE game_history_revisions ALTER COLUMN revision DROP NOT NULL;'
delayed='ALTER TABLE game_history_revisions ADD CONSTRAINT delayed NOT NULL revision NOT VALID;'
fault V10nullable "$nullable" 'Incomplete V10 protections'
fault V10pending "$nullable $delayed" 'Incomplete V10 protections'
fault V10null "$nullable UPDATE game_history_revisions SET revision=NULL; $delayed" 'Invalid V10 revision value'
fault V10zero 'ALTER TABLE game_history_revisions DROP CONSTRAINT game_history_revisions_revision_check;
    UPDATE game_history_revisions SET revision=0;
    ALTER TABLE game_history_revisions ADD CHECK (revision > 0) NOT VALID;' 'Invalid V10 revision value'
fault V10noPK 'ALTER TABLE game_history_revisions DROP CONSTRAINT game_history_revisions_pkey;' 'Incomplete V10 protections'
fault V10ordinary 'DELETE FROM game_history_revisions WHERE game_id NOT IN (SELECT game_id FROM unscored_game_submissions);' 'Missing V10 revision'
fault V10receipt 'DELETE FROM game_history_revisions WHERE game_id NOT IN (SELECT game_id FROM games);' 'Missing V10 revision'
fault V10extra 'INSERT INTO game_history_revisions VALUES (gen_random_uuid(),1);' 'Orphan V10 revision'
reset_source
sql squares <<< 'SELECT 1 / (count(*)=3)::int FROM game_history_revisions; UPDATE game_history_revisions SET revision=17;'
check_archive V10higher file pass

# Export directory from AccountBlocksMigrationTest.restoreArchives, or the original V6 file.
if [[ -d ${1:-} ]]; then
    for stage in 8 9 9full 10 10full; do
        cp -- "$1/restore$stage.tar" "$tmp/pair.tar"
        check_pair "Flyway$stage" file pass
        check_pair "Flyway$stage" stdin pass
    done
elif [[ -n ${1:-} ]]; then
    cp -- "$1" "$tmp/pair.tar"
    check_pair FlywayV6 file pass
    check_pair FlywayV6 stdin pass
fi
if ((failures)); then echo "$failures unexpected restore results" >&2; exit 1; fi
