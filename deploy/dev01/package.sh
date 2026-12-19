#!/bin/bash
# Run after mvn clean verify. Never package local deployment state.
set -euo pipefail
cd "$(dirname "$0")/../.."
version=$(unzip -p target/squares.jar squares-version.txt | tr -d '\r\n')
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
install -m 644 "squares-server/target/squares-server-$version.jar" "$tmp/application.jar"
cd deploy/dev01
install -m 644 compose.yaml compose.bootstrap.yaml squares-realm.json env.example squares@.service squares-backup.timer squares-check.timer squares-restore-test.timer README.md "$tmp"
install -m 755 init-db.sh init.sh start.sh keycloak.sh identity-check.sh smtp.sh job.sh backup.sh check.sh restore-test.sh "$tmp"
cd ../..
tar -C "$tmp" -czf "target/squares-dev01-$version.tar.gz" .
python3 - "$version" <<'PY'
from zipfile import ZipFile
import sys
with ZipFile('target/squares-dev01-client-' + sys.argv[1] + '.zip', 'w') as archive:
    archive.write('target/squares.jar','squares.jar')
    archive.write('deploy/dev01/start-dev01.bat','start-dev01.bat')
    archive.write('LICENSE.txt')
PY
cd target
sha256sum "squares-dev01-$version.tar.gz" "squares-dev01-client-$version.zip" > "squares-dev01-$version.sha256"
