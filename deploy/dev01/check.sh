#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
for service in db squares-id squares-api; do
    id=$(docker compose ps -q "$service")
    test -n "$id" && test "$(docker inspect --format '{{.State.Health.Status}}' "$id")" = healthy ||
        { echo "$service unavailable" >&2; exit 1; }
done
host=$(sed -n 's/^SQUARES_HOST=//p' .env)
[[ "$host" =~ ^[a-z0-9.-]+$ ]]
get() { curl --fail --silent --show-error --max-time 15 "https://$host$1"; }
get /api/v1/meta | python3 -c 'import json,sys; sys.exit(json.load(sys.stdin)["apiVersion"] != "v1")'
get /auth/realms/squares/.well-known/openid-configuration | python3 -c \
    'import json,sys; sys.exit(json.load(sys.stdin)["issuer"] != sys.argv[1])' "https://$host/auth/realms/squares"
test -s backups/current.tar
test "$(( $(date +%s) - $(stat -c %Y backups/current.tar) ))" -lt 90000
echo "Squares healthy"
