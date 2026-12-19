#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
[[ ! -L secrets ]] || exit 1
mkdir -p secrets
chmod 700 secrets
if [[ -e secrets/smtp_login || -L secrets/smtp_login || -e secrets/smtp_key || -L secrets/smtp_key ]]; then
    echo "SMTP already configured. See the runbook for rotation." >&2
    exit 1
fi
read -r -p "Squares Brevo SMTP login: " login
read -rs -p "Squares Brevo SMTP key: " key
echo
[[ -n "$login" && -n "$key" ]] || exit 1
set -C
printf '%s' "$login" > secrets/smtp_login
printf '%s' "$key" > secrets/smtp_key
chmod 444 secrets/smtp_login secrets/smtp_key
