#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
# Keep the operator's stdin separate from the psql stream.
if [[ ${OSTYPE:-} == msys* ]]; then
    exec python -I -X utf8 ./account-admin.py "$@"
fi
exec python3 -I -X utf8 ./account-admin.py "$@"
