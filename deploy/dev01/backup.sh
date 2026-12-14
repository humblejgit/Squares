#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
mkdir -p backups
exec 9>backups/.lock
flock -n 9
tmp=$(mktemp -d backups/.dump.XXXXXXXX)
trap 'rm -rf -- "$tmp"' EXIT
for db in squares identity_db; do
    docker compose exec -T db pg_dump -U postgres -Fc --no-acl "$db" > "$tmp/$db.dump"
    docker compose exec -T db pg_restore --list < "$tmp/$db.dump" > /dev/null
done
(
    cd "$tmp"
    sha256sum squares.dump identity_db.dump > SHA256SUMS
    tar -cf pair.tar squares.dump identity_db.dump SHA256SUMS
)
if [[ -f backups/current.tar ]]; then
    ln backups/current.tar "$tmp/previous.tar"
    mv -f "$tmp/previous.tar" backups/previous.tar
fi
mv -f "$tmp/pair.tar" backups/current.tar
echo "Squares and Keycloak dumps ready for Restic."
