#!/bin/sh
set -eu
cd "$(dirname "$0")"
umask 077
mkdir -p secrets backups
chmod 700 secrets backups
for name in db_admin api_db identity_db identity_admin; do
    file="secrets/$name"
    if [ ! -e "$file" ]; then
        openssl rand -hex 32 > "$file"
    fi
    grep -Eq '^[0-9a-f]{64}$' "$file" || { echo "Invalid $file" >&2; exit 1; }
    # Bind-mounted files must be readable by the different container UIDs.
    # The enclosing host directory is accessible only by the deploying user.
    chmod 444 "$file"
done
test -f .env || cp env.example .env
chmod 600 .env
for name in smtp_login smtp_key; do
    if [ ! -s "secrets/$name" ]; then
        echo "Missing secrets/$name. Run ./smtp.sh with dedicated Squares credentials." >&2
        exit 1
    fi
done
