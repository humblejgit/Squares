#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
case "${1:-}" in
    backup|check|restore-test) ;;
    *) exit 2 ;;
esac
"./$1.sh"
# Optional per-job success heartbeat. No URLs in process arguments or journal.
if [[ -f "secrets/$1.curl" ]]; then
    curl -q --proto '=https' -fs --max-time 10 --retry 2 -o /dev/null --config "secrets/$1.curl"
fi
