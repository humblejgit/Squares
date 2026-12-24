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
    if [[ $input == stdin ]]; then
        bash "$tmp/restore-test.sh" - < "$tmp/pair.tar" > "$tmp/result" 2>&1 || result=$?
    else
        bash "$tmp/restore-test.sh" pair.tar > "$tmp/result" 2>&1 || result=$?
    fi
    echo "$name ($input) exit $result"
    if [[ $expected == pass ]]; then
        if [[ $result == 0 ]] && grep -q 'Both database restores passed' "$tmp/result" &&
            grep -q '^ROLLBACK' "$tmp/result"; then return; fi
    elif [[ $result != 0 ]] && grep -Fq "$expected" "$tmp/result"; then
        return
    fi
    cat "$tmp/result" >&2
    failures=$((failures+1))
}

check_archive V3 file pass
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

# Optional archive exported by AccountBlocksMigrationTest with real Flyway metadata.
if [[ -n ${1:-} ]]; then
    cp -- "$1" "$tmp/pair.tar"
    check_pair FlywayV6 file pass
    check_pair FlywayV6 stdin pass
fi
if ((failures)); then echo "$failures unexpected restore results" >&2; exit 1; fi
