#!/bin/sh
set -eu
PGPASSWORD=$(cat /run/secrets/identity_db)
test -n "$PGPASSWORD"
export PGPASSWORD PGCONNECT_TIMEOUT=10
query() {
    psql -X -w -h db -U identity_app -d identity_db -Atq -v ON_ERROR_STOP=1 -c "$1"
}
case "$1" in
    empty)
        result=$(query "SELECT NOT EXISTS (SELECT FROM pg_class WHERE relnamespace = 'public'::regnamespace)")
        ;;
    existing)
        result=$(query "SELECT count(*) = 2 FROM public.realm WHERE name IN ('master','squares') AND enabled")
        ;;
    *) exit 2 ;;
esac
test "$result" = t || { echo "Unexpected identity_db state. Stop and verify the installation or restore." >&2; exit 1; }
