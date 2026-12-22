#!/bin/bash
# Run after mvn clean verify. Never package local deployment state.
set -euo pipefail
cd "$(dirname "$0")/../.."
version=$(unzip -p target/squares.jar squares-version.txt | tr -d '\r\n')
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
python3 - "$version" <<'PY'
from pathlib import Path
import tarfile
from io import BytesIO
import sys
from zipfile import ZipFile

version = sys.argv[1]
source = Path('deploy/dev01')
files = '''compose.yaml compose.bootstrap.yaml squares-realm.json env.example squares@.service
squares-backup.timer squares-check.timer squares-restore-test.timer README.md init-db.sh init.sh
start.sh keycloak.sh identity-check.sh smtp.sh job.sh backup.sh check.sh restore-test.sh
account-admin.sh account-admin.py'''.split()
with tarfile.open(f'target/squares-dev01-{version}.tar.gz', 'w:gz') as archive:
    for name in ['application.jar', *files]:
        path = (Path(f'squares-server/target/squares-server-{version}.jar')
                if name == 'application.jar' else source / name)
        if path.is_symlink() or not path.is_file() or not path.stat().st_size:
            sys.exit('Invalid package input: ' + name)
        info = archive.gettarinfo(str(path), arcname=name)
        info.mode = 0o755 if name.endswith('.sh') else 0o644
        if name.startswith('account-admin.'):
            info.mode = 0o700 if name.endswith('.sh') else 0o600
        if name.endswith(('.sh', '.py')):
            data = path.read_bytes().replace(b'\r\n', b'\n')
            if b'\r' in data or not data.endswith(b'\n'):
                sys.exit('Invalid script line endings: ' + name)
            info.size = len(data)
            archive.addfile(info, BytesIO(data))
        else:
            with path.open('rb') as stream:
                archive.addfile(info, stream)
with ZipFile('target/squares-dev01-client-' + sys.argv[1] + '.zip', 'w') as archive:
    archive.write('target/squares.jar','squares.jar')
    archive.write('deploy/dev01/start-dev01.bat','start-dev01.bat')
    archive.write('LICENSE.txt')
PY
cd target
sha256sum "squares-dev01-$version.tar.gz" "squares-dev01-client-$version.zip" > "squares-dev01-$version.sha256"
