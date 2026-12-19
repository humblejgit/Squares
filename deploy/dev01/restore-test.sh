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
(cd "$tmp" && sha256sum -c SHA256SUMS)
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
SQL
for db in squares identity_db; do
    role=squares
    if [[ "$db" == identity_db ]]; then role=identity_app; fi
    docker exec -i "$container" pg_restore -U postgres -d "$db" --no-owner \
        --role="$role" --exit-on-error --single-transaction < "$tmp/$db.dump"
done
test "$(docker exec "$container" psql -U postgres -d squares -Atc \
    "select count(*) from flyway_schema_history where success")" -ge 3
docker exec "$container" psql -U postgres -d squares -c "select count(*) from games"
test "$(docker exec "$container" psql -U postgres -d identity_db -Atc \
    "select count(*) from realm where name='squares' and enabled")" = 1
echo "Both database restores passed."
