#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
fail() { echo "$1" >&2; exit 1; }
case "${1:-}" in
    ""|--new|--check-bootstrap) ;;
    *) exit 2 ;;
esac
[[ $# -le 1 ]] || exit 2
for path in secrets backups .env; do
    [[ ! -L "$path" ]] || fail "Refusing symlink: $path"
done
[[ -s .env && -f .env ]] || fail "Prepare .env first. Restore it for an existing installation."
[[ -d secrets ]] || fail "Missing secrets. Restore them or prepare SMTP for a new installation."
if [[ ${1:-} == --new ]]; then
    mkdir -p backups
    chmod 700 secrets backups
    chmod 600 .env
fi
for name in smtp_login smtp_key; do
    file=secrets/$name
    [[ ! -L $file && -f $file && -s $file ]] && grep -q '[^[:space:]]' "$file" || fail "Missing or invalid $file"
done
names=(db_admin api_db identity_db)
if [[ ${1:-} != "" ]]; then names+=(identity_admin); fi
if [[ ${1:-} == --new ]]; then
    # Never fill gaps in a partially provisioned or existing installation.
    for name in "${names[@]}"; do
        [[ ! -e secrets/$name && ! -L secrets/$name ]] || fail "Existing secrets/$name. Stop and verify or restore."
    done
    volume=$(docker compose -f compose.yaml config --format json | python3 -c 'import json,sys; sys.stdout.write(json.load(sys.stdin)["volumes"]["pgdata"]["name"])')
    volumes=$(docker volume ls --format '{{.Name}}')
    if grep -Fxq "$volume" <<< "$volumes"; then fail "Existing pgdata. Restore credentials."; fi
    set -C
    for name in "${names[@]}"; do
        openssl rand -hex 32 | tr -d '\r\n' > "secrets/$name"
    done
fi
if [[ ${1:-} == --new ]]; then chmod 444 "${names[@]/#/secrets/}"; fi

# Read bytes without shell command substitution (which strips trailing newlines).
python3 - "${names[@]}" <<'PY'
import os
from pathlib import Path
import re
import stat
import sys

def check_mode(path, mode):
    if sys.platform.startswith("linux") and stat.S_IMODE(path.stat().st_mode) != mode:
        sys.exit(f"Invalid permissions for {path}, expected {mode:04o}")

check_mode(Path(".env"), 0o600)
check_mode(Path("secrets"), 0o700)
for name in [*sys.argv[1:], "smtp_login", "smtp_key"]:
    path = Path("secrets") / name
    if path.is_symlink() or not path.is_file() or not os.access(path, os.R_OK):
        sys.exit(f"Invalid {path}. Restore the original credential.")
    check_mode(path, 0o444)
    if name in sys.argv[1:] and not re.fullmatch(rb"[0-9a-f]{64}\n?", path.read_bytes()):
        sys.exit(f"Invalid {path}. Restore the original credential.")
PY
