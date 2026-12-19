#!/bin/bash
set -euo pipefail

# Also called by start.sh on the host before replacing a running service.
valid_proxy() {
    local octet
    [[ $1 =~ ^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})$ ]] || return 1
    for octet in "${BASH_REMATCH[@]:1}"; do
        [[ $octet != 0?* ]] && (( 10#$octet <= 255 )) || return 1
    done
    local first=${1%%.*}
    (( first > 0 && first != 127 && first < 224 ))
}
valid_proxy "${KC_PROXY_TRUSTED_ADDRESSES:-}" || { echo "Expected a single Traefik IPv4 address" >&2; exit 1; }
case "${1:-}" in
    --check-ip) exit 0 ;;
    start) ;;
    bootstrap)
        KC_BOOTSTRAP_ADMIN_PASSWORD=$(< /run/secrets/identity_admin)
        test -n "$KC_BOOTSTRAP_ADMIN_PASSWORD"
        export KC_BOOTSTRAP_ADMIN_PASSWORD
        ;;
    *) exit 2 ;;
esac
KC_DB_PASSWORD=$(< /run/secrets/identity_db)
BREVO_LOGIN=$(< /run/secrets/smtp_login)
BREVO_KEY=$(< /run/secrets/smtp_key)
test -n "$KC_DB_PASSWORD" && test -n "$BREVO_LOGIN" && test -n "$BREVO_KEY" || exit 1
export KC_DB_PASSWORD BREVO_LOGIN BREVO_KEY
exec /opt/keycloak/bin/kc.sh start --import-realm
