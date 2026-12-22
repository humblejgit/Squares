"""Offline acceptance checks. Requires Python 3, Bash, OpenSSL and local Docker Compose."""
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile
import sys
import tarfile
import zipfile
import uuid


SOURCE = Path(__file__).resolve().parent
PROJECT = 'squares-r2-' + uuid.uuid4().hex
ENV = {k: v for k, v in os.environ.items()
       if not k.startswith(('COMPOSE_', 'SQUARES_', 'BREVO_', 'PROXY_NETWORK', 'TRAEFIK_'))}
ENV.update(COMPOSE_PROJECT_NAME=PROJECT, MSYS_NO_PATHCONV='1')
BASH = shutil.which('bash')
if os.name == 'nt':
    BASH = str(Path(shutil.which('git')).parents[1] / 'bin/bash.exe')


def run(*cmd, reject=False, env=ENV):
    result = subprocess.run(cmd, env=env, stdin=subprocess.DEVNULL, capture_output=True)
    if bool(result.returncode) != reject:
        raise RuntimeError(f"Unexpected exit {result.returncode} for {cmd[0]} {cmd[1]}")
    return result.stdout.decode()


def model(bootstrap=False):
    args = ['docker', 'compose', '-f', 'compose.yaml']
    if bootstrap:
        args += ['-f', 'compose.bootstrap.yaml']
    run(*args, 'config', '--quiet')
    return json.loads(run(*args, 'config', '--format', 'json'))


def preflight(normal, boot):
    """Simulated Docker CLI only. Never invoke up/run against the actual daemon."""
    Path('normal.json').write_text(json.dumps(normal))
    Path('bootstrap.json').write_text(json.dumps(boot))
    mock = r'''
docker() {
    echo "$*" >> calls
    case "$*" in
        *'bootstrap.yaml config --format json') cat bootstrap.json ;;
        *'compose.yaml config --format json') cat normal.json ;;
        'volume inspect '*) [[ $SCENARIO != missing ]] ;;
        *'ps -aq db') [[ $SCENARIO != unavailable ]] || return 1; echo db-id ;;
        'inspect db-id') echo '[{"Mounts":[{"Destination":"/var/lib/postgresql","Type":"volume","Name":"wrong"}]}]' ;;
        *) echo MUTATION >> calls; return 90 ;;
    esac
}
export -f docker
bash start.sh "$@"
'''
    def probe(*args, reject=True, scenario='mismatch'):
        Path('calls').write_text('')
        run(BASH, '-c', mock, 'probe', *args, reject=reject, env=dict(ENV, SCENARIO=scenario))
        calls = Path('calls').read_text()
        assert 'MUTATION' not in calls
        return calls

    for flag in ('--check', '--check-bootstrap'):
        assert 'inspect' not in probe(flag, reject=False)
    for scenario in ('missing', 'unavailable', 'mismatch'):
        calls = probe(scenario=scenario)
        assert 'volume inspect ' + normal['volumes']['pgdata']['name'] in calls
        assert ('inspect db-id' in calls) == (scenario == 'mismatch')

    for name in ('init-db.sh', 'identity-check.sh', 'keycloak.sh', 'squares-realm.json',
                 'application.jar', 'compose.yaml', 'compose.bootstrap.yaml'):
        path = Path(name)
        data = path.read_bytes()
        path.unlink()
        if name != 'compose.bootstrap.yaml':
            probe()
        probe('--bootstrap')
        path.touch()
        probe('--check-bootstrap')
        if name.endswith(('.sh', '.json')):
            path.write_bytes(b'if (\n')
            probe('--check')
        if os.name != 'nt':
            path.unlink()
            path.symlink_to('normal.json')
            probe('--check-bootstrap')
            path.unlink()
        path.write_bytes(data)
        path.chmod(0o644)

    password = Path('secrets/identity_db')
    original = password.read_bytes()
    for suffix in (b'', b'\n', b'\n\n', b'\r\n', b'\0', b' ', b'X'):
        password.chmod(0o600)
        password.write_bytes(original + suffix)
        password.chmod(0o444)
        probe('--check', reject=suffix not in (b'', b'\n'))
        assert password.read_bytes() == original + suffix
    password.chmod(0o600)
    password.write_bytes(original)
    password.chmod(0o444)
    if os.name != 'nt':
        for name, mode in (('.env', 0o644), ('secrets', 0o755), ('secrets/api_db', 0o600),
                           ('secrets/smtp_key', 0o600), ('application.jar', 0o600),
                           ('secrets/identity_admin', 0o600)):
            path = Path(name)
            old = path.stat().st_mode
            path.chmod(mode)
            probe('--bootstrap')
            if name.endswith('identity_admin'):
                probe('--check', reject=False)
            else:
                probe()
            assert path.stat().st_mode & 0o777 == mode
            path.chmod(old)
    print('Simulated Docker CLI: preflight failures blocked before up/run.')


def check():
    for path in SOURCE.glob('*.sh'):
        shell = 'sh' if path.read_bytes().startswith(b'#!/bin/sh') else 'bash'
        run(BASH, '-c', f'{shell} -n "$1"', 'check', path.as_posix())
    for name in ('compose.yaml', 'compose.bootstrap.yaml', 'init.sh', 'start.sh',
                 'keycloak.sh', 'identity-check.sh', 'init-db.sh', 'squares-realm.json'):
        Path(name).write_bytes((SOURCE / name).read_bytes().replace(b'\r\n', b'\n'))
        Path(name).chmod(0o644)
    Path('application.jar').write_bytes(b'test')
    Path('application.jar').chmod(0o644)
    folder = Path('secrets')
    folder.mkdir(mode=0o700)
    for name in ('smtp_login', 'smtp_key'):
        (folder / name).write_text(secrets.token_hex(16))
        (folder / name).chmod(0o444)
    admin = folder / 'identity_admin'
    envfile = Path('.env')
    base = f'SQUARES_HOST=squares.test\nBREVO_FROM=test@squares.test\nPROXY_NETWORK={PROJECT}\n'
    good = '192.0.2.17'
    for suffix in ('', 'TRAEFIK_TRUSTED_IP=\n'):
        envfile.write_text(base + suffix)
        run('docker', 'compose', 'config', '--quiet', reject=True)
    envfile.write_text(base + 'TRAEFIK_TRUSTED_IP=' + good)
    normal = model()
    assert normal['name'] == PROJECT
    assert normal['networks']['private']['internal']
    assert normal['networks']['proxy']['name'] == PROJECT
    assert normal['volumes']['pgdata']['name'] == PROJECT + '_pgdata'
    assert not any(s.get('ports') for s in normal['services'].values())
    assert 'identity_admin' not in json.dumps(normal)
    assert 'KC_BOOTSTRAP_ADMIN_' not in json.dumps(normal)
    assert normal['services']['identity-check']['command'] == ['existing']
    assert run('docker', 'compose', 'config', '--images', 'db').strip() == normal['services']['db']['image']
    run(BASH, 'init.sh', reject=True)
    assert not (folder / 'api_db').exists()
    run(BASH, 'init.sh', '--new')
    original = {p: p.read_bytes() for p in folder.iterdir()}
    assert len(original[admin]) == 64
    assert model() == normal
    run(BASH, 'init.sh', '--new', reject=True)
    run(BASH, 'start.sh', '--check-bootstrap')
    boot = model(True)
    assert boot['services']['identity-check']['command'] == ['empty']
    for config, mode in ((normal, 'start'), (boot, 'bootstrap')):
        kc = config['services']['squares-id']
        assert kc['user'] == '1000:0' and kc['command'] == [mode]
        assert kc['entrypoint'] == ['/bin/bash', '/keycloak.sh']
        names = {x['source'] for x in kc['secrets']}
        assert names == {'identity_db', 'smtp_login', 'smtp_key'} | ({'identity_admin'} if mode == 'bootstrap' else set())
        assert kc['environment']['KC_PROXY_TRUSTED_ADDRESSES'] == good
        assert kc['environment']['KC_HOSTNAME'] == 'https://squares.test/auth'
        assert kc['depends_on']['identity-check']['condition'] == 'service_completed_successfully'
        assert all(m['read_only'] for m in kc['volumes'])
    assert boot['services']['squares-id']['environment']['KC_BOOTSTRAP_ADMIN_USERNAME'] == 'bootstrap'
    for invalid in ('172.19.0.0/16', '1.2.3.4,1.2.3.5', '256.0.0.1', '1.2.3', '010.1.1.1',
                    '127.0.0.1', '0.0.0.0', '224.1.1.1', 'proxy', '::1'):
        run(BASH, 'start.sh', '--check', env=dict(ENV, TRAEFIK_TRUSTED_IP=invalid), reject=True)
        run(BASH, 'keycloak.sh', '--check-ip', env=dict(ENV, KC_PROXY_TRUSTED_ADDRESSES=invalid), reject=True)
    preflight(normal, boot)
    assert original == {p: p.read_bytes() for p in folder.iterdir()}
    admin.chmod(0o600)
    admin.unlink()
    run(BASH, 'start.sh', '--check')
    run(BASH, 'start.sh', '--check-bootstrap', reject=True)
    assert not admin.exists()
    admin.touch()
    run(BASH, 'init.sh', '--check-bootstrap', reject=True)
    admin.unlink()
    if os.name != 'nt':
        admin.symlink_to('absent')
        run(BASH, 'init.sh', '--new', reject=True)
        run(BASH, 'init.sh', '--check-bootstrap', reject=True)
        admin.unlink()
    missing = folder / 'identity_db'
    missing.chmod(0o600)
    missing.unlink()
    run(BASH, 'init.sh', reject=True)
    run(BASH, 'init.sh', '--new', reject=True)
    assert not missing.exists()


def check_archives():
    root = SOURCE.parents[1]
    target = root / 'target'
    with zipfile.ZipFile(target / 'squares.jar') as jar:
        version = jar.read('squares-version.txt').decode().strip()
    expected = set("""application.jar compose.yaml compose.bootstrap.yaml squares-realm.json env.example
        squares@.service squares-backup.timer squares-check.timer squares-restore-test.timer README.md
        init-db.sh init.sh start.sh keycloak.sh identity-check.sh smtp.sh job.sh backup.sh check.sh
        restore-test.sh account-admin.sh account-admin.py""".split())
    with tarfile.open(target / f'squares-dev01-{version}.tar.gz') as server:
        assert len(server.getmembers()) == len(expected) and set(server.getnames()) == expected
        for member in server:
            name = member.name
            mode = {'account-admin.sh': 0o700, 'account-admin.py': 0o600}.get(
                name, 0o755 if name.endswith('.sh') else 0o644)
            assert member.isfile() and member.mode == mode and member.size, name
            original = (root / f'squares-server/target/squares-server-{version}.jar'
                        if name == 'application.jar' else SOURCE / name)
            data = server.extractfile(member).read()
            if name.endswith(('.py', '.sh')):
                assert data == original.read_bytes().replace(b'\r\n', b'\n'), name
                assert b'\r' not in data and data.endswith(b'\n'), name
            else:
                assert data == original.read_bytes(), name
    with zipfile.ZipFile(target / f'squares-dev01-client-{version}.zip') as client:
        assert sorted(client.namelist()) == ['LICENSE.txt', 'squares.jar', 'start-dev01.bat']
        assert client.testzip() is None
    print('Server and client package inventories and server file modes passed.')


if __name__ == '__main__':
    if os.name == 'nt':
        print('Windows: POSIX mode checks require a separate Linux run.')
    if not __debug__:
        raise RuntimeError('Run without -O')
    if sys.argv[1:] == ['--archives']:
        check_archives()
        sys.exit(0)
    original_dir = Path.cwd()
    with tempfile.TemporaryDirectory(prefix=PROJECT) as tmp:
        try:
            os.chdir(tmp)
            check()
        finally:
            os.chdir(original_dir)
    print('Compose models, scripts, proxy input and credential checks passed.')
