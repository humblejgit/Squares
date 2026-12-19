#!/bin/bash
# Validate before touching containers. Never infer first installation from files.
set -euo pipefail
cd "$(dirname "$0")"
[[ $# -le 1 ]] || exit 2
files=(compose.yaml init.sh start.sh keycloak.sh identity-check.sh init-db.sh squares-realm.json application.jar)
case "${1:-}" in --bootstrap|--check-bootstrap) files+=(compose.bootstrap.yaml) ;; esac
for file in "${files[@]}"; do
    [[ ! -L $file && -f $file && -r $file && -s $file ]] || { echo "Invalid input: $file" >&2; exit 1; }
    case "$file" in
        init-db.sh|identity-check.sh) sh -n "$file" ;;
        *.sh) bash -n "$file" ;;
    esac
done
python3 - <<'PY'
import json
from pathlib import Path
import sys

if sys.platform.startswith("linux"):
    for name in ("application.jar", "init-db.sh", "identity-check.sh", "keycloak.sh", "squares-realm.json"):
        if Path(name).stat().st_mode & 0o444 != 0o444:
            sys.exit(f"Container must be able to read {name}")
try:
    realm = json.loads(Path("squares-realm.json").read_bytes())
except ValueError:
    sys.exit("Invalid squares-realm.json")
if not isinstance(realm, dict) or realm.get("realm") != "squares":
    sys.exit("Expected squares realm")
PY

compose=(docker compose -f compose.yaml)
case "${1:-}" in
    ""|--check) bash ./init.sh ;;
    --bootstrap|--check-bootstrap)
        bash ./init.sh --check-bootstrap
        compose+=(-f compose.bootstrap.yaml)
        ;;
    *) exit 2 ;;
esac
model=$("${compose[@]}" config --format json)
ip=$(python3 -c 'import json,sys
ip = json.load(sys.stdin)["services"]["squares-id"]["environment"]["KC_PROXY_TRUSTED_ADDRESSES"]
if not ip.isascii() or any(c.isspace() for c in ip): sys.exit(1)
sys.stdout.write(ip)' <<< "$model")
KC_PROXY_TRUSTED_ADDRESSES="$ip" bash ./keycloak.sh --check-ip
case "${1:-}" in --check|--check-bootstrap) exit 0 ;; esac

if [[ ${1:-} != --bootstrap ]]; then
    volume=$(python3 -c 'import json,sys
model = json.load(sys.stdin)
mount, = [v for v in model["services"]["db"]["volumes"] if v["target"] == "/var/lib/postgresql"]
if mount["type"] != "volume" or mount["source"] != "pgdata": sys.exit("Unexpected db volume")
sys.stdout.write(model["volumes"]["pgdata"]["name"])' <<< "$model")
    docker volume inspect "$volume" >/dev/null
    db=$("${compose[@]}" ps -aq db)
    if [[ -n $db ]]; then
        docker inspect "$db" | python3 -c 'import json,sys
container, = json.load(sys.stdin)
mount, = [m for m in container["Mounts"] if m["Destination"] == "/var/lib/postgresql"]
if mount["Type"] != "volume" or mount.get("Name") != sys.argv[1]:
    sys.exit("Wrong PostgreSQL volume. Check project and restore configuration.")' "$volume"
    fi
fi

# Check before recreation, even when upgrading from a running older Compose.
"${compose[@]}" up -d --wait --wait-timeout 180 db
"${compose[@]}" run --rm -T --no-deps identity-check
for service in squares-id squares-api; do
    "${compose[@]}" up -d --no-deps --force-recreate "$service"
    id=$("${compose[@]}" ps -q "$service")
    deadline=$((SECONDS + 420))
    # A slow first import can exceed the healthcheck start period. Do not retry bootstrap.
    until [[ $(docker inspect --format '{{.State.Health.Status}}' "$id") == healthy ]]; do
        [[ $SECONDS -lt $deadline && $(docker inspect --format '{{.State.Status}}' "$id") == running ]] || {
            echo "$service not ready. Inspect the existing container before retrying." >&2
            exit 1
        }
        sleep 5
    done
done
