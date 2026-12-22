"""Run the packaged CLI against a disposable, offline Compose project."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile
import time
import uuid

SOURCE = Path(__file__).resolve().parent
ROOT = SOURCE.parents[1]
BASH = (str(Path(shutil.which('git')).parents[1] / 'bin/bash.exe')
        if os.name == 'nt' else 'bash')
ENV = {k: v for k, v in os.environ.items() if not k.startswith(('COMPOSE_', 'PG'))}
ENV.update(COMPOSE_PROJECT_NAME='squares-admin-' + uuid.uuid4().hex,
           COMPOSE_DISABLE_ENV_FILE='1', MSYS_NO_PATHCONV='1')
CLI = [BASH, 'account-admin.sh']
A, P, EMPTY, GONE, BAD, DUE = [str(uuid.uuid4()) for _ in range(6)]
ACTOR = "Žofie O'Connor"
REASON = r"""Příliš žluťoučký ' ; SELECT 1; -- $(touch injected) \! :var " %"""
BLOCK = f'{ACTOR}\n{REASON}\nBLOCK\n'
UNBLOCK = 'Petr\nKonec.\nUNBLOCK\n'


def compose(*args, data='', check=True):
    return subprocess.run(['docker', 'compose', '-f', 'compose.yaml', *args],
                          input=data.encode(), capture_output=True, check=check, env=ENV, timeout=100)


def sql(statement, admin=False):
    role = 'postgres' if admin else 'squares'
    return compose('exec', '-T', 'db', 'psql', '-XqAtw', '-v', 'ON_ERROR_STOP=1', '-U', role,
                   '-d', 'postgres' if admin else 'squares', data=statement).stdout.decode().strip()


def cli(*args, data='', code=0):
    r = subprocess.run([*CLI, *args], input=data.encode(), capture_output=True, env=ENV, timeout=90)
    assert r.returncode == code, (args[0], r.returncode, code, r.stderr.decode()[-180:])
    assert REASON.encode() not in r.stderr
    if args[0] != 'history':
        assert REASON.encode() not in r.stdout
    return r.stdout.decode()


def setup():
    image = re.search(r'image: &postgres (\S+)', (SOURCE / 'compose.yaml').read_text()).group(1)
    assert image.startswith('postgres:18.4-alpine@sha256:')
    Path('compose.yaml').write_text(f"""services:
  db:
    image: {image}
    user: "70:70"
    network_mode: none
    cap_drop: [ALL]
    security_opt: ["no-new-privileges:true"]
    pids_limit: 96
    mem_limit: 512m
    cpus: 0.5
    environment:
      POSTGRES_HOST_AUTH_METHOD: trust
    command: ["-c", "listen_addresses="]
""")
    compose('up', '-d', 'db')
    for _ in range(90):
        if not compose('exec', '-T', 'db', 'sh', '-c',
                       'test "$(cat /proc/1/comm)" = postgres && pg_isready -q -U postgres', check=False).returncode:
            break
        time.sleep(1)
    sql('CREATE ROLE squares LOGIN; CREATE DATABASE squares OWNER squares;', True)
    assert sql('SHOW server_version_num;') == '180004'
    migrations = sorted(ROOT.glob('*-server/src/main/resources/db/migration/V[1-5]__*.sql'),
                        key=lambda file: file.name)
    assert len(migrations) == 5
    sql('BEGIN;\n' + '\n'.join(path.read_text(encoding='utf8') for path in migrations) + '\nCOMMIT;')
    sql(f"""
        INSERT INTO accounts VALUES ('{A}','ACTIVE',now(),now()), ('{EMPTY}','ACTIVE',now(),now()),
            ('{GONE}','DELETED',now(),now()), ('{BAD}','ACTIVE',now(),now()), ('{DUE}','BLOCKED',now(),now());
        INSERT INTO player_identities VALUES ('{P}','{A}',now(),now());
        INSERT INTO players VALUES ('{P}','hra_42','hra_42','Žluťoučký',1,now(),now());
        INSERT INTO account_blocks(block_id,account_id,blocked_at,scheduled_end_at,reason,blocked_by,origin)
        VALUES (gen_random_uuid(),'{DUE}',now()-interval '2 hours',now()-interval '1 hour','due','test','ADMIN');
        INSERT INTO account_blocks(block_id,account_id,blocked_at,unblocked_at,reason,blocked_by,
            unblocked_by,unblock_reason,origin)
        VALUES (gen_random_uuid(),'{BAD}',now()-interval '1 hour',now()+interval '1 hour',
            'bad','test','test','bad','ADMIN');
    """)


def snapshot():
    return sql("""SELECT to_jsonb(a), a.xmin, to_jsonb(b), b.xmin
        FROM accounts a LEFT JOIN account_blocks b USING(account_id) ORDER BY account_id,block_id;""")


def transport_checks():
    """Inspect the exact Compose invocation and simulate a lost or invalid reply."""
    import contextlib
    import io
    import runpy
    from unittest.mock import patch

    module = runpy.run_path('account-admin.py')
    for reply in (b'"UNRECOGNIZED"\n', b'', subprocess.TimeoutExpired('docker', 35)):
        def inspect(argv, **kwargs):
            assert argv[:7] == ['docker', 'compose', '-f', 'compose.yaml', 'exec', '-T', 'db']
            assert argv[-4:] == ['-U', 'squares', '-d', 'squares']
            assert not kwargs.get('shell')
            for token in (REASON, ACTOR, REASON.encode().hex(), ACTOR.encode().hex()):
                assert token not in ' '.join(argv)
                assert all(token not in value for value in kwargs.get('env', os.environ).values())
            assert REASON.encode().hex().encode() in kwargs['input']
            if isinstance(reply, Exception):
                raise reply
            return subprocess.CompletedProcess(argv, 0, stdout=reply)

        messages = io.StringIO()
        with patch.object(subprocess, 'run', side_effect=inspect) as invoke, \
                patch.dict(module['change'].__globals__, prompt=lambda *args: next(inputs)), \
                contextlib.redirect_stderr(messages):
            inputs = iter([ACTOR, REASON, 'BLOCK'])
            try:
                module['change']('block', A, str(uuid.uuid4()), '3600', [])
            except SystemExit as error:
                assert error.code == 6 and invoke.call_count == 1
                assert 'history' in messages.getvalue() and REASON not in messages.getvalue()
            else:
                raise AssertionError('Unknown response accepted')
    for length, expected in [('30m', '1800'), ('2h', '7200'), ('30d', '2592000'), ('35791394m', '2147483640')]:
        assert module['seconds'](length) == expected
    print('Argument, environment, duration and unknown result checks passed.')


def transition_checks():
    """Drive real prompts, serialization and response parsing, replacing only Docker."""
    import contextlib
    import io
    import json
    import runpy
    import sys
    from unittest.mock import patch

    change = runpy.run_path('account-admin.py')['change']
    # Each pair gives the expected exit code for block and unblock, respectively.
    cases = {
        'CREATED': (0, 6), 'UNCHANGED': (0, 6), 'BLOCKED': (4, 6),
        'UNBLOCKED': (6, 0), 'EXPIRED': (6, 0), 'ACTIVE': (6, 6),
        'STALE': (4, 4), 'MISSING': (3, 3), 'DELETED': (4, 4), 'INCONSISTENT': (4, 4),
    }
    faults = {'unknown': b'"OTHER"', 'empty': b'', 'malformed': b'{"missing":',
              'timeout': subprocess.TimeoutExpired('docker', 35)}
    failures = []

    def attempt(actor, reply, expected, calls, label):
        stream = io.TextIOWrapper(io.BytesIO(f'{actor}\nsystem:expiry migration:V4\n{action.upper()}\n'.encode()))
        messages = io.StringIO()
        with patch.object(sys, 'stdin', stream), patch.object(subprocess, 'run') as invoke, \
                contextlib.redirect_stderr(messages), contextlib.redirect_stdout(messages):
            if isinstance(reply, Exception):
                invoke.side_effect = reply
            else:
                invoke.return_value = subprocess.CompletedProcess([], 0, stdout=reply)
            try:
                code = change(action, A, str(uuid.uuid4()), '3600', [])
            except SystemExit as error:
                code = error.code
        diagnostic = messages.getvalue().lower()
        if (code, invoke.call_count) != (expected, calls):
            failures.append((action, label, code, invoke.call_count))
        elif expected == 6:
            assert all(word in diagnostic for word in ('neznámý výsledek', 'status', 'history'))
        elif expected == 2:
            assert 'rezerv' in diagnostic

    for index, action in enumerate(('block', 'unblock')):
        for name, codes in cases.items():
            attempt(ACTOR, json.dumps(name).encode(), codes[index], 1, name)
        for label, reply in faults.items():
            attempt(ACTOR, reply, 6, 1, label)
        success = (b'"CREATED"', b'"UNBLOCKED"')[index]
        for actor in ('system:expiry', 'migration:V4', '  SyStEm:other  ', '\u2003MIGRATION:  '):
            attempt(actor, success, 2, 0, actor)
        for actor in (ACTOR, 'Ž' * 100, 'Tým system:dozor'):
            attempt(actor, success, 0, 1, actor)
    assert not failures, ('operation, case, actual exit, calls', failures)
    print('28 result and 14 operator cases passed.')


def operator_checks():
    # Separate accounts keep both probes independent even on a broken implementation.
    block = str(uuid.uuid4())
    assert sql(f"SELECT block_account('{EMPTY}','{block}','test','original')") == 'CREATED'
    failures = []
    for args, actor in [(('block', A), 'system:expiry'), (('unblock', EMPTY, block), 'migration:V4')]:
        before = snapshot()
        result = subprocess.run([*CLI, *args], env=ENV, capture_output=True, timeout=90,
                                input=f'{actor}\ntest\n{args[0].upper()}\n'.encode())
        unchanged = before == snapshot()
        if result.returncode != 2 or not unchanged or b'rezerv' not in result.stderr.lower():
            failures.append((args[0], result.returncode, unchanged))
    assert not failures, ('operation, actual exit, unchanged', failures)
    assert 'UNBLOCKED' in cli('unblock', EMPTY, block, data=f"  {ACTOR}  \nsystem:expiry\nUNBLOCK\n")
    assert sql(f"SELECT unblocked_by,unblock_reason FROM account_blocks WHERE block_id='{block}'") == f'{ACTOR}|system:expiry'
    print('Reserved operators rejected without changing account or history.')


def check():
    help_text = cli('help')
    assert all(term in help_text for term in ('system:', 'migration:', 'status', 'history', 'UNCHANGED', 'EXPIRED'))
    print(help_text.splitlines()[0], flush=True)
    found = cli('find', 'HRA_42')
    print(found, flush=True)
    assert A in found and P in found and 'Žluťoučký' in found
    assert 'CREATED' in cli('block', A, '--duration', '7d', data=BLOCK)
    block = sql(f"SELECT block_id FROM account_blocks WHERE account_id='{A}'")
    status = cli('status', A)
    print(status, flush=True)
    assert block in status and 'EFFECTIVE' in status and 'BLOCKED' in status
    assert sql(f"SELECT scheduled_end_at-blocked_at=interval '7 days' FROM account_blocks WHERE block_id='{block}'") == 't'
    assert sql(f"SELECT reason FROM account_blocks WHERE block_id='{block}'") == REASON
    assert not Path('injected').exists()
    assert 'UNBLOCKED' in cli('unblock', A, block, data=UNBLOCK)
    assert ACTOR in cli('history', A)

    before = snapshot()
    assert A in cli('find', 'hra_42')
    cli('find', 'hra', code=3)
    cli('find', '%42', code=2)
    cli('find', "'; DROP TABLE accounts;--", code=2)
    cli('status', P, code=3)
    cli('status', 'bad', code=2)
    cli('block', str(uuid.uuid4()), code=3)
    assert 'player_id = null' in cli('status', EMPTY)
    assert 'DELETED' in cli('status', GONE)
    cli('block', GONE, data=BLOCK, code=4)
    assert 'INCONSISTENT' in cli('status', BAD)
    cli('block', BAD, data=BLOCK, code=4)
    assert 'EXPIRED_PENDING' in cli('status', DUE)
    cli('history', DUE)
    assert snapshot() == before
    cli('unblock', A, block, data=UNBLOCK, code=4)
    cli('unblock', A, 'bad', code=2)
    cli('block', A, '--duration', '1d', '--duration', '2h', code=2)
    for value in ('0m', '-1h', '3.2d', '1s', '1d;', '24856d', '596524h', '35791395m', '9'*200+'m'):
        cli('block', A, '--duration', value, code=2)
    for data, code in [('', 5), ('Jana\nKonec\nNO\n', 5), ('  \n', 2), ('a\n \n', 2),
                       ('a\nx\x1by\n', 2), ('a\nx\x00y\n', 2), ('a'*101+'\n', 2), ('a\n'+'ž'*501+'\n', 2)]:
        cli('block', A, data=data, code=code)
    assert snapshot() == before
    due = sql(f"SELECT block_id FROM account_blocks WHERE account_id='{DUE}'")
    assert 'EXPIRED' in cli('unblock', DUE, due, data=UNBLOCK)

    # Both operators see the same ACTIVE row. The second commit must be refused.
    processes = [subprocess.Popen([*CLI, 'block', A], env=ENV, stdin=subprocess.PIPE,
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE) for _ in range(2)]
    try:
        for proc in processes:
            while True:
                line = proc.stdout.readline()
                assert line
                if line.startswith(b'BLOCK '):
                    break
        for proc, code, word in zip(processes, [0, 4], [b'CREATED', b'STALE']):
            out, err = proc.communicate(BLOCK.encode(), timeout=70)
            assert proc.returncode == code and word in out and REASON.encode() not in err
    finally:
        for proc in processes:
            if proc.poll() is None:
                proc.kill()
                proc.wait()
    current = sql(f"SELECT block_id FROM account_blocks WHERE account_id='{A}' AND unblocked_at IS NULL AND scheduled_end_at IS NULL")
    assert current and current != block
    print("Concurrent confirmations returned CREATED and STALE.", flush=True)
    before = snapshot()
    cli('unblock', A, block, data=UNBLOCK, code=4)
    cli('unblock', A, str(uuid.uuid4()), data=UNBLOCK, code=4)
    cli('block', A, data=BLOCK, code=4)
    assert before == snapshot()
    assert 'UNBLOCKED' in cli('unblock', A, current, data=UNBLOCK)
    sql(f"""INSERT INTO account_blocks(block_id,account_id,blocked_at,unblocked_at,blocked_by,reason,
        unblocked_by,unblock_reason,origin)
        SELECT gen_random_uuid(),'{A}',now()-n*interval '1 day',now()-n*interval '1 day'+interval '1 hour',
            'test','earlier','test','closed','ADMIN' FROM generate_series(1,21) n""")
    first = cli('history', A)
    assert first.count('block_id =') == 20
    cursor = first.split('--before ')[1].strip()
    second = cli('history', A, '--before', cursor)
    assert second.count('block_id =') == 3 and cursor not in second
    cli('history', EMPTY, '--before', cursor, code=3)
    # Logging parameters must fail closed even if the server accepts the role.
    sql("ALTER ROLE squares SET log_parameter_max_length_on_error=64;", True)
    before = snapshot()
    cli('block', EMPTY, data=BLOCK, code=6)
    assert snapshot() == before
    sql("ALTER ROLE squares RESET log_parameter_max_length_on_error;", True)
    logs = compose('logs', 'db').stdout
    assert REASON.encode() not in logs and REASON.encode().hex().encode() not in logs
    compose('stop', 'db')
    cli('status', A, code=6)
    cli('block', A, data=BLOCK, code=6)


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('Run without -O')
    original = Path.cwd()
    with tempfile.TemporaryDirectory() as work:
        os.chdir(work)
        try:
            with tarfile.open(ROOT / 'target/squares-dev01-4.7.1.tar.gz') as package:
                for name in ('account-admin.py', 'account-admin.sh'):
                    entry = package.getmember(name)
                    assert entry.isfile()
                    Path(name).write_bytes(package.extractfile(entry).read())
                    Path(name).chmod(entry.mode)
            transport_checks()
            transition_checks()
            setup()
            operator_checks()
            check()
            print('Account administration checks passed.')
        finally:
            if Path('compose.yaml').exists():
                compose('down', '-v', '--timeout', '5')
            os.chdir(original)
