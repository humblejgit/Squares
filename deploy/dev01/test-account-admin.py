"""Run the packaged CLI against a disposable, offline Compose project."""
import contextlib
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import hashlib
import io
import json
import os
import runpy
import sys
from unittest.mock import patch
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
EXPORTS = Path(sys.argv[1]).resolve() if len(sys.argv) == 2 else None
CLI = [BASH, 'account-admin.sh']
CLI_RESULTS = Counter()
A, P, EMPTY, GONE, BAD, DUE = [str(uuid.uuid4()) for _ in range(6)]
ACTOR = "Žofie O'Connor"
REASON = r"""Příliš žluťoučký ' ; SELECT 1; -- $(touch injected) \! :var " %"""
BLOCK = f'{ACTOR}\n{REASON}\nBLOCK\n'
UNBLOCK = 'Petr\nKonec.\nUNBLOCK\n'


def compose(*args, data='', check=True):
    return subprocess.run(['docker', 'compose', '-f', 'compose.yaml', *args],
                          input=data if isinstance(data, bytes) else data.encode(), capture_output=True, check=check, env=ENV, timeout=100)


def sql(statement, admin=False):
    role = 'postgres' if admin else 'squares'
    return compose('exec', '-T', 'db', 'psql', '-XqAtw', '-v', 'ON_ERROR_STOP=1', '-U', role,
                   '-d', 'postgres' if admin else 'squares', data=statement).stdout.decode().strip()


def cli(*args, data='', code=0, diagnostic=None):
    r = subprocess.run([*CLI, *args], input=data.encode(), capture_output=True, env=ENV, timeout=90)
    assert r.returncode == code, (args[0], r.returncode, code, r.stderr.decode()[-180:])
    assert REASON.encode() not in r.stderr and b'Traceback' not in r.stderr
    if diagnostic:
        assert diagnostic in r.stderr.decode()
    if args[0] == HIST and code == 4:
        assert b'INCONSISTENT' in r.stderr
    if args[0] not in ('history', 'installation-history'):
        assert REASON.encode() not in r.stdout
    CLI_RESULTS[code] += 1
    return r.stdout.decode().replace('\r\n', '\n')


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
    migrations = MIGRATIONS[:5]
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
    processes = []
    try:
        for _ in range(2):
            processes.append(paused_command(('block', A), b'BLOCK '))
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
    upgrade()
    sql('CREATE DATABASE pristine_admin TEMPLATE squares OWNER squares;', True)
    for level in (8, 9, 10):
        supported(level)
    for _ in range(2):
        races()
    uncertain()
    broken_data()
    logs = compose('logs', 'db').stdout
    assert REASON.encode() not in logs and REASON.encode().hex().encode() not in logs
    compose('stop', 'db')
    cli('status', A, code=6)
    cli('block', A, data=BLOCK, code=6)


X, Y, B, OLD = [str(uuid.uuid4()) for _ in range(4)]
REVOKE = f'{ACTOR}\n{REASON}\nREVOKE\n'
ALLOW = f'{ACTOR}\n{REASON}\nALLOW\n'
REVOKE_CMD = ('revoke-installation', A, X)
ALLOW_CMD = ('allow-installation', A, X)
HIST = 'installation-history'


MIGRATIONS = sorted(ROOT.glob('*-server/src/main/resources/db/migration/V*__*.sql'),
                    key=lambda path: int(path.name[1:].split('__')[0]))
CHECKSUMS = [978026197, -475367721, -2099425115, 1251638628, 1430792551,
             1064014483, -171586797, 304763215, -1038607319, 2106309695]


def migrate(n):
    migration = MIGRATIONS[n-1]
    script = migration.read_text(encoding='utf8') if n > 5 else ''
    sql(f"""BEGIN;
        {script}
        INSERT INTO flyway_schema_history VALUES
            ({n},'{n}','SQL','{migration.name}',{CHECKSUMS[n-1]},true);
        COMMIT;""")


def upgrade():
    assert len(MIGRATIONS) == len(CHECKSUMS) == 10
    assert all(path.name.startswith(f'V{n}__') for n, path in enumerate(MIGRATIONS, 1))
    sql(f"""
        CREATE TABLE flyway_schema_history(installed_rank int PRIMARY KEY, version text,
            type text, script text, checksum int, success boolean);
        INSERT INTO accounts VALUES ('{B}','ACTIVE',now(),now());
        INSERT INTO installations
            SELECT a,x,'WINDOWS','4.7.1','4.7.1','cs',now(),now(),NULL
            FROM (VALUES ('{A}'::uuid,'{X}'::uuid),('{A}','{Y}'),('{B}','{X}'),
                         ('{GONE}','{X}'),('{BAD}','{X}'),('{DUE}','{X}')) t(a,x);
        INSERT INTO installations SELECT '{A}',gen_random_uuid(),'ANDROID','test','test','cs',now(),now(),NULL
            FROM generate_series(1,19);
        INSERT INTO installations VALUES ('{B}','{OLD}','WINDOWS',E'bad\\033[31m','test','cs',now(),now(),
                                          '2025-01-02T03:04:05.123456Z');
        INSERT INTO games VALUES (gen_random_uuid(),'{{}}',sha256('game'),'UNVERIFIED',false,
            '2025-01-01','2025-01-02',now(),now());
    """)
    for n in range(1, 9):
        migrate(n)
        if n == 7:
            denied_preview('V7')
            assert A in cli('status', A)
    sql("UPDATE flyway_schema_history SET checksum=0 WHERE version='8'")
    denied_preview("invalid V8")
    sql("UPDATE flyway_schema_history SET checksum=304763215 WHERE version='8'")
    assert revision() == 0
    print('V7 and invalid V8 rejected.', flush=True)


def denied_preview(reason):
    before = protected(True)
    out = cli(*REVOKE_CMD, data=REVOKE, code=6, diagnostic='schéma V8–V10')
    assert 'request_id =' not in out and before == protected(True), reason
    print('Rejected before confirmation:', reason, flush=True)


def invalid_schema(level):
    # A deliberately unconstrained copy allows even impossible duplicate installed_rank values.
    sql('ALTER TABLE flyway_schema_history RENAME TO valid_history')
    denied_preview('missing table')
    sql('CREATE TABLE flyway_schema_history AS TABLE valid_history WITH NO DATA')
    denied_preview('empty history')
    cases = {
        'gap': "DELETE FROM flyway_schema_history WHERE installed_rank=3",
        'duplicate': "INSERT INTO flyway_schema_history SELECT * FROM valid_history WHERE installed_rank=2",
        'order': "UPDATE flyway_schema_history SET installed_rank=3-installed_rank WHERE installed_rank IN (1,2)",
        'type': "UPDATE flyway_schema_history SET type='JDBC' WHERE installed_rank=1",
        'failure': "UPDATE flyway_schema_history SET success=false WHERE installed_rank=5",
        'future': """INSERT INTO flyway_schema_history (installed_rank,version,type,script,checksum,success)
                     VALUES (11,'11','SQL','V11__future.sql',42,true)""",
    }
    for n in range(8, level+1):
        for col, value in [('script', "'wrong.sql'"), ('checksum', '0')]:
            cases[f'V{n} {col}'] = f'UPDATE flyway_schema_history SET {col}={value} WHERE installed_rank={n}'
    for reason, fault in cases.items():
        sql('TRUNCATE flyway_schema_history; INSERT INTO flyway_schema_history SELECT * FROM valid_history; ' + fault)
        denied_preview(reason)
    sql('DROP TABLE flyway_schema_history; ALTER TABLE valid_history RENAME TO flyway_schema_history')
    fn = 'installation_transition(uuid,uuid,text,bigint,uuid,text,text)'
    sql(f'ALTER FUNCTION {fn} SECURITY DEFINER')
    denied_preview('SECURITY DEFINER')
    sql(f'ALTER FUNCTION {fn} SECURITY INVOKER')


def confirmation_guard():
    before = protected(True)
    cli(*REVOKE_CMD, data='Tester\nTest\nNO\n', code=5)
    assert before == protected(True)
    proc = paused_command()
    try:
        sql("SET lock_timeout='2s'; UPDATE flyway_schema_history SET checksum=0 WHERE version='8'")
        out, err = proc.communicate(REVOKE.encode(), timeout=70)
        assert proc.returncode == 6 and 'Neznámý výsledek' in err.decode() and b'--request' in err
        assert REASON.encode() not in out + err and protected(True) == before
        assert sql("SELECT checksum FROM flyway_schema_history WHERE version='8'") == '0'
    finally:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)
        sql("UPDATE flyway_schema_history SET checksum=304763215 WHERE version='8'")
    assert 'revision = 0' in cli('installation', A, X)
    print('Cancellation and changed history after preview: no write.', flush=True)


def history_snapshot(level):
    tables = ['games', 'game_players', 'game_submissions', 'unscored_game_submissions']
    if level >= 9:
        tables += ['account_removals', 'removal_aliases', 'reserved_handles']
    if level >= 10:
        tables.append('game_history_revisions')
    return sql(''.join(f"SELECT '{name}',to_jsonb(t),xmin FROM {name} t ORDER BY 2;" for name in tables))


def load_export(level):
    # Only the new synthetic restoreArchives exports are accepted as test inputs.
    with tarfile.open(EXPORTS / f'restore{level}full.tar') as archive:
        dump = archive.extractfile('squares.dump').read()
        manifest = archive.extractfile('SHA256SUMS').read().decode()
        assert hashlib.sha256(dump).hexdigest() + '  squares.dump' in manifest
    sql('ALTER TABLE flyway_schema_history RENAME TO expected_history')
    compose('exec', '-T', 'db', 'pg_restore', '-U', 'squares', '-d', 'squares', '--no-owner',
            '--no-acl', '--exit-on-error', '--single-transaction', '-t', 'flyway_schema_history', data=dump)
    columns = 'installed_rank,version,type,script,checksum,success'
    assert sql(f'SELECT {columns} FROM flyway_schema_history ORDER BY installed_rank') == sql(
        f'SELECT {columns} FROM expected_history ORDER BY installed_rank')
    print(f'V{level}: real Flyway metadata matched and loaded.', flush=True)


def supported(level):
    if level > 8:
        sql(f'ALTER DATABASE squares RENAME TO completed_{level-1}; '
            'CREATE DATABASE squares TEMPLATE pristine_admin OWNER squares;', True)
        for n in range(9, level+1):
            migrate(n)
        if EXPORTS:
            load_export(level)
        sql(f"""
            INSERT INTO account_removals(request_id,account_id) VALUES (gen_random_uuid(),'{GONE}');
            UPDATE account_removals SET phase='PROCESSING' WHERE account_id='{GONE}';
            INSERT INTO player_identities VALUES ('{GONE}','{GONE}',now(),now());
            INSERT INTO players VALUES ('{GONE}','fixture','fixture','fixture',1,now(),now());
            INSERT INTO removal_aliases(player_id,account_id) VALUES ('{GONE}','{GONE}');
            INSERT INTO reserved_handles VALUES (1,sha256('fixture'));
        """)
        sql(f"""
            INSERT INTO game_players SELECT game_id,'RED','{P}','PROFILE','test',1,1,'DRAW' FROM games;
            INSERT INTO game_submissions SELECT gen_random_uuid(),game_id,'{A}','{P}','{X}',
                '{{}}',sha256('fixture'),'PENDING_PEER',now(),now() FROM games;
            INSERT INTO unscored_game_submissions SELECT game_id,'{GONE}','{GONE}','{X}',
                'BLUE',true,now(),now(),sha256('payload'),sha256('semantic') FROM games;
        """)
    before = history_snapshot(level)
    if level == 10:
        invalid_schema(level)
        confirmation_guard()
    installation_checks()
    lost_device()
    assert sql(f"""SELECT count(*),bool_and(revision=n AND previous_revision IS NOT DISTINCT FROM nullif(n-1,0)
        AND action=CASE WHEN n%2=1 THEN 'REVOKE' ELSE 'ALLOW' END AND origin='ADMIN')
        FROM (SELECT *,row_number() OVER (ORDER BY revision) n FROM installation_events
              WHERE account_id='{A}' AND installation_id='{X}') e""") == '24|t'
    final = cli('installation', A, X)
    assert revision(GONE, X) == 0 and 'revision = 24' in final and 'ALLOWED' in final
    assert before == history_snapshot(level)
    print(f'V{level}: exact 24 events, deleted account and unrelated data verified.', flush=True)


def revision(account=A, device=X):
    return int(sql(f"SELECT count(*) FROM installation_events WHERE account_id='{account}' AND installation_id='{device}'"))


def protected(all_rows=False):
    include = 'true' if all_rows else f"(account_id,installation_id)<>('{A}','{X}')"
    return sql(f"""SELECT to_jsonb(i),xmin FROM installations i WHERE {include} ORDER BY account_id,installation_id;
        SELECT to_jsonb(e),xmin FROM installation_events e WHERE {include} ORDER BY request_id;
        SELECT to_jsonb(g),xmin FROM games g ORDER BY game_id;
        TABLE casual_leaderboard;""")


def request_id(output):
    request = re.search(r'^request_id = ([a-f0-9-]+)$', output, re.M)[1]
    assert uuid.UUID(request).version == 4 and f'--request {request}' in output
    return request


def installation_checks():
    before = snapshot(), protected(True)
    cli('installations', P, code=3)
    assert 'nemá instalace' in cli('installations', EMPTY)
    cli('installation', B, Y, code=3)
    cli('revoke-installation', B, Y, data=REVOKE, code=3)
    assert 'player_id = null' in cli('installation', B, X)
    detail = cli('installation', A, X)
    assert 'revision = 0' in detail and 'hra_42' in detail and '+00:00' in detail
    legacy = cli(HIST, B, OLD)
    assert 'Import LEGACY' in legacy and '05.123456+00:00' in legacy and '\x1b' not in legacy
    first = cli('installations', A)
    after = first.split('--after ')[1].strip()
    second = cli('installations', A, '--after', after)
    ids = re.findall(r'^installation_id = "([^"]+)"', first + second, re.M)
    assert len(ids) == len(set(ids)) == 21 and ids[19] == after and sorted(ids) == ids
    assert X in ids and Y in ids and before == (snapshot(), protected(True))
    others = protected()
    out = cli(*REVOKE_CMD, data=REVOKE)
    request = request_id(out)
    assert 'APPLIED' in out and sql(f"""
        SELECT actor,reason FROM installation_events JOIN installations USING(account_id,installation_id)
        WHERE account_id='{A}' AND installation_id='{X}' AND revision=1 AND request_id='{request}'
        AND occurred_at=revoked_at AND db_role='squares' AND origin='ADMIN'""") == ACTOR+'|'+REASON
    assert 'UNCHANGED' in cli(*REVOKE_CMD, data=REVOKE) and revision() == 1
    assert 'APPLIED' in cli(*ALLOW_CMD, data=ALLOW)
    assert 'UNCHANGED' in cli(*ALLOW_CMD, data=ALLOW) and revision() == 2
    assert others == protected() and not Path('injected').exists()
    # Equal timestamps exercise ordering by revision alone.
    sql(f"""INSERT INTO installation_events
        SELECT gen_random_uuid(),'{A}','{X}',n,n-1,CASE WHEN n%2=1 THEN 'REVOKE' ELSE 'ALLOW' END,
               now(),'ADMIN','test','synthetic',current_user FROM generate_series(3,22) n""")
    before = snapshot(), protected(True)
    first = cli(HIST, A, X)
    assert '--before 3' in first
    second = cli(HIST, A, X, '--before', '3')
    assert [int(n) for n in re.findall(r'^revision = (\d+)$', first + second, re.M)] == [
        22, *range(22, 2, -1), 22, 2, 1]
    assert request in cli(HIST, A, X, '--request', request)
    assert request not in cli(HIST, B, X, '--request', request, code=3)
    assert before == (snapshot(), protected(True))
    print('Reads, paging, audit, active transitions and isolation passed.', flush=True)


def lost_device():
    assert 'CREATED' in cli('block', A, data=BLOCK)
    block = sql(f"SELECT block_id FROM account_blocks WHERE account_id='{A}' AND unblocked_at IS NULL")
    before = snapshot(), protected()
    assert 'APPLIED' in cli(*REVOKE_CMD, data=REVOKE)
    cli(*ALLOW_CMD, data=ALLOW, code=4, diagnostic='BLOCKED')
    cli('allow-installation', A, Y, data=ALLOW, code=4, diagnostic='BLOCKED')
    assert before == (snapshot(), protected())
    assert 'UNBLOCKED' in cli('unblock', A, block, data=UNBLOCK)
    assert 'REVOKED' in cli('installation', A, X)
    assert 'APPLIED' in cli(*ALLOW_CMD, data=ALLOW)
    frozen = protected(True), snapshot()
    for command in ('revoke-installation', 'allow-installation'):
        cli(command, GONE, X, data=REVOKE, code=4, diagnostic='DELETED')
    assert frozen == (protected(True), snapshot())
    assert sql(f"SELECT block_account('{DUE}',gen_random_uuid(),'test','test',1)") == 'CREATED'
    sql(f"""UPDATE account_blocks SET blocked_at=now()-interval '10 minutes',
        scheduled_end_at=now()-interval '1 minute' WHERE account_id='{DUE}' AND unblocked_at IS NULL""")
    before = snapshot()
    assert 'EXPIRED_PENDING' in cli('revoke-installation', DUE, X, data=REVOKE)
    cli('allow-installation', DUE, X, data=ALLOW, code=4)
    assert snapshot() == before and sql(f"SELECT expire_account('{DUE}')") == 'EXPIRED'
    assert 'REVOKED' in cli('installation', DUE, X)
    print('Blocked, deleted and due accounts passed.', flush=True)


def paused_command(args=REVOKE_CMD, marker=b'./account-admin.sh installation-history '):
    proc = subprocess.Popen([*CLI, *args], env=ENV, stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        # A blocking pipe read also needs a deadline if the preview fails.
        with ThreadPoolExecutor(1) as reader:
            try:
                while True:
                    line = reader.submit(proc.stdout.readline).result(timeout=60)
                    assert line, 'Missing confirmation preview'
                    if line.startswith(marker):
                        break
            except BaseException:
                proc.kill()
                proc.wait(timeout=10)
                raise
        return proc
    except BaseException:
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=10)
        raise


def finish(proc):
    out, err = proc.communicate(REVOKE.encode(), timeout=70)
    assert REASON.encode() not in out + err
    assert (proc.returncode, out.split()[0]) in ((0, b'APPLIED'), (4, b'STALE'))
    return proc.returncode


def races():
    # An idle preview must not retain an account or installation lock.
    for case in ('aba', 'account', 'block', 'metadata', 'two'):
        if case == 'block':
            sql(f"SELECT block_account('{A}',gen_random_uuid(),'test','test')")
        n = revision()
        assert n % 2 == 0
        processes = []
        try:
            processes.append(paused_command())
            guard = "SET lock_timeout='2s'; SET statement_timeout='5s';"
            if case == 'two':
                processes.append(paused_command())
                with ThreadPoolExecutor(2) as workers:
                    assert sorted(workers.map(finish, processes)) == [0, 4]
            else:
                if case == 'aba':
                    for action, rev in [('REVOKE', n), ('ALLOW', n+1)]:
                        assert sql(guard + f"""SELECT outcome FROM installation_transition(
                            '{A}','{X}','{action}',{rev},gen_random_uuid(),'test','test')""") == 'APPLIED'
                elif case == 'account':
                    assert sql(guard + f"SELECT block_account('{A}',gen_random_uuid(),'test','test')") == 'CREATED'
                elif case == 'block':
                    sql(guard + f"""UPDATE account_blocks SET reason='updated'
                        WHERE account_id='{A}' AND unblocked_at IS NULL""")
                else:
                    sql(guard + f"""UPDATE installations SET last_seen_at=now(),app_version='4.7.2'
                        WHERE account_id='{A}' AND installation_id='{X}'""")
                assert finish(processes[0]) == (0 if case == 'metadata' else 4)
        finally:
            for proc in processes:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait(timeout=10)
        assert revision() == n + {'aba': 2, 'two': 1, 'metadata': 1}.get(case, 0)
        if case in ('account', 'block'):
            assert sql(f"""SELECT unblock_account('{A}',block_id,'test','test') FROM account_blocks
                WHERE account_id='{A}' AND unblocked_at IS NULL""") == 'UNBLOCKED'
        if case in ('metadata', 'two'):
            assert 'APPLIED' in cli(*ALLOW_CMD, data=ALLOW)
    print('ABA, account, block, metadata and concurrent confirmations passed.', flush=True)


def attempt(function, data):
    messages = io.StringIO()
    stream = io.TextIOWrapper(io.BytesIO(data))
    with patch.object(sys, 'stdin', stream), contextlib.redirect_stderr(messages), contextlib.redirect_stdout(messages):
        try:
            code = function()
        except SystemExit as error:
            code = error.code
    output = messages.getvalue()
    assert REASON not in output and REASON.encode().hex() not in output and 'Traceback' not in output
    return code, output


def uncertain():
    # Only intercept the client transport. Run both SQL transactions against PostgreSQL.
    main = runpy.run_path('account-admin.py')['main']
    run = subprocess.run
    for commit in (False, True):
        writes = []
        n = revision()

        def transport(argv, **kwargs):
            kwargs['env'] = ENV
            if b'public.installation_transition(' not in kwargs['input'].split(b'$schema$;')[-1]:
                return run(argv, **kwargs)
            writes.append(1)
            if not commit:
                kwargs['input'] = kwargs['input'].replace(b'COMMIT;', b'SELECT 1/0;\nCOMMIT;')
            result = run(argv, **kwargs)
            assert commit and b'APPLIED' in result.stdout
            raise subprocess.TimeoutExpired(argv, 35)

        with patch.object(subprocess, 'run', side_effect=transport):
            code, output = attempt(lambda: main(REVOKE_CMD), REVOKE.encode())
        request = request_id(output)
        assert code == 6 and writes == [1] and output.count('--request ' + request) == 2
        assert revision() == n + int(commit)
        if commit:
            assert 'APPLIED' in cli(*ALLOW_CMD, data=ALLOW)
            found = cli(HIST, A, X, '--request', request)
            assert request in found and 'ALLOWED' in found and 'REVOKE' in found
            assert f'revision = {n+2}\n' in found and f'revision = {n+1}\n' in found
        else:
            assert request not in cli(HIST, A, X, '--request', request, code=3)
    print('Pre-commit error and lost response after real COMMIT passed.', flush=True)


def broken_data():
    sql("ALTER ROLE squares SET log_parameter_max_length_on_error=64", True)
    before = protected(True)
    cli(*REVOKE_CMD, data=REVOKE, code=6)
    assert before == protected(True)
    sql("ALTER ROLE squares RESET log_parameter_max_length_on_error", True)
    # Destructive fixtures only in this temporary Compose database, after all normal tests.
    sql(f"""UPDATE installations SET revoked_at=revoked_at+interval '1 microsecond'
               WHERE account_id='{B}' AND installation_id='{OLD}';
            ALTER TABLE installation_events DISABLE TRIGGER installation_events_immutable;
            ALTER TABLE installation_events DROP CONSTRAINT installation_events_link;
            DELETE FROM installation_events WHERE account_id='{A}' AND installation_id='{X}' AND revision=5;
            ALTER TABLE installation_events DROP CONSTRAINT installation_events_order;
            UPDATE installation_events SET previous_revision=1 WHERE account_id='{DUE}' AND revision=1;
            ALTER TABLE installation_events ENABLE TRIGGER installation_events_immutable;""")
    before = snapshot(), protected(True)
    for account, device in [(B, OLD), (A, X), (DUE, X), (BAD, X)]:
        out = cli(HIST, account, device, code=4)
        if account != BAD:
            assert 'db_role' in out
        cli('revoke-installation', account, device, data=REVOKE, code=4)
    assert before == (snapshot(), protected(True))
    print('Logging guard and diagnostic reads of inconsistent data passed.', flush=True)


def installation_protocol():
    module = runpy.run_path('account-admin.py')
    with patch.object(subprocess, 'run') as invoke:
        for args in [('installations', A, '--after', 'broken'), ('installation', A),
                     ('installation', A, X, '--request', P), ('installations', A, '--after', X, '--after', Y),
                     (*REVOKE_CMD, '--reason', 'x'), ('allow-installation', A, X[:8]),
                     (HIST, A, X, '--request', P, '--before', '2'), (HIST, A, X, '--request', 'x'),
                     (HIST, A, X, '--before', '1', '--before', '2'),
                     *((HIST, A, X, '--before', v) for v in ('0', '-1', '01', '1.0', '9223372036854775808', '9'*200))]:
            assert attempt(lambda: module['main'](args), b'')[0] == 2
        invoke.assert_not_called()
    change = module['installation_change']

    def submit(action='REVOKE', expected=0):
        return change(A, X, action, expected, [])

    for data, code in [(b'', 5), (b'a\n', 5), (b'a\nb\n', 5), (b'a\nb\nALLOW\n', 5),
                       (b'a\nb\n REVOKE\n', 5), (b'\xff\n', 2), (b'a\nb\x00\n', 2),
                       (b'a\n\x1b\n', 2), (b' \n', 2), (b'a\n \n', 2),
                       ('\u2003SySTem:a\n'.encode(), 2), (b' MIGRATION:x\n', 2),
                       ('a\nb\u202ec\n'.encode(), 2), (b'a'*101+b'\n', 2), (b'a\n'+b'x'*501+b'\n', 2)]:
        with patch.object(subprocess, 'run') as invoke:
            assert attempt(submit, data)[0] == code
            invoke.assert_not_called()
    stamp = '2026-01-01T12:00:00.123456+00:00'

    def reply(outcome, applied=None, current=None, when=None):
        return json.dumps(dict(outcome=outcome, applied_revision=applied, current_revision=current,
                               current_revoked_at=when)).encode()

    def simulate(payload, code, action='REVOKE', expected=0, data=None):
        def inspect(argv, **kwargs):
            for token in (REASON, REASON.encode().hex(), ACTOR, ACTOR.encode().hex()):
                assert token not in ' '.join(argv) and all(token not in value for value in os.environ.values())
            assert kwargs['stderr'] == subprocess.DEVNULL and kwargs['check']
            assert kwargs['input'].count(b'FROM public.installation_transition(') == 1
            if data is None:
                assert REASON.encode().hex().encode() in kwargs['input']
            if isinstance(payload, BaseException):
                raise payload
            return subprocess.CompletedProcess(argv, 0, stdout=payload)

        with patch.object(subprocess, 'run', side_effect=inspect) as invoke:
            actual, out = attempt(lambda: submit(action, expected),
                                  data or f'{ACTOR}\n{REASON}\n{action}\n'.encode())
        assert (actual, invoke.call_count) == (code, 1), (code, actual)
        if code == 6:
            assert out.count('--request ' + request_id(out)) == 2 and 'APPLIED' not in out
        return out

    simulate(reply('APPLIED', 1, 1, stamp), 0, data=('Ž'*100+'\n'+'ě'*500+'\nREVOKE\n').encode())
    simulate(reply('APPLIED', 2, 2), 0, 'ALLOW', 1)
    simulate(reply('UNCHANGED', None, 1, stamp), 0, expected=1)
    simulate(reply('UNCHANGED', None, 0), 0, 'ALLOW')
    simulate(reply('DUPLICATE', 1, 3, stamp), 0)
    assert 'nyní neplatí' in simulate(reply('DUPLICATE', 1, 2), 4)
    simulate(reply('DUPLICATE', 2, 3, stamp), 4, 'ALLOW', 1)
    for result, code in [('CONFLICT', 4), ('INVALID', 2), ('MISSING', 3)]:
        simulate(reply(result), code)
    for result in ('STALE', 'DELETED', 'INCONSISTENT'):
        simulate(reply(result, None, 2), 4)
    simulate(reply('BLOCKED', None, 0), 4, 'ALLOW')
    valid = reply('APPLIED', 1, 1, stamp)
    for fault in [b'', b'{}', b'{', b'"STALE"', valid+valid, valid[:-1]+b',"outcome":"APPLIED"}',
                  valid[:-1]+b',"extra":1}', reply('OTHER'), reply('BLOCKED', None, 0),
                  reply('APPLIED', True, 1, stamp), reply('APPLIED', 1, True, stamp),
                  reply('APPLIED', 1, 1), reply('APPLIED', 1, 1, 'bad'),
                  reply('APPLIED', 1, 3, stamp), reply('APPLIED', 2, 2), reply('DUPLICATE', 1, 0),
                  reply('UNCHANGED', None, 0), reply('CONFLICT', 1), reply('INVALID', None, 0),
                  subprocess.TimeoutExpired('docker', 35), KeyboardInterrupt(),
                  subprocess.CalledProcessError(1, 'docker', output=valid)]:
        simulate(fault, 6)
    print('Installation inputs, sensitive transport and result protocol passed.', flush=True)


def request_lookup_checks():
    """Exercise the packaged entry point, including its exception and exit-code handling."""
    r, s, t = (str(uuid.uuid4()) for _ in range(3))
    start = '2026-01-01T10:00:00+00:00'
    end = '2026-01-01T11:00:00+00:00'
    actor, reason = 'lookup-actor-marker', 'lookup-reason-marker'
    account = dict(account_id=A, status='ACTIVE', player_id=P, handle='hra_42', display_name='Test',
                   block_id=None, blocked_at=None, scheduled_end_at=None, state='NONE',
                   version=['10', start, P, '11', None, None])
    pair = dict(installation_id=X, platform='WINDOWS', app_version='4.7.1', core_version='4.7.1',
                locale='cs', created_at=start, last_seen_at=end, revoked_at=None, revision=2,
                action='ALLOW', occurred_at=end, origin='ADMIN', request_id=t, consistent=True)
    old = dict(revision=1, previous_revision=None, action='REVOKE', occurred_at=start,
               origin='ADMIN', actor=actor, reason=reason, db_role='squares')
    wanted = dict(old, request_id=r)
    foreign = dict(old, request_id=s)
    current = dict(old, request_id=t, revision=2, previous_revision=1, action='ALLOW', occurred_at=end)
    failures = []

    def check(label, events, expected, request=r, consistent=True):
        page = dict(account=account, pairs=[dict(pair, consistent=consistent)], events=events)
        reply = subprocess.CompletedProcess([], 0, stdout=json.dumps(page).encode())
        stdout, stderr = io.StringIO(), io.StringIO()
        saved = sys.argv
        sys.argv = ['account-admin.py', HIST, A, X]
        if request:
            sys.argv.extend(['--request', request])
        try:
            with patch.object(subprocess, 'run', return_value=reply) as invoke, \
                    contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                try:
                    runpy.run_path('account-admin.py', run_name='__main__')
                except SystemExit as error:
                    code = error.code
                else:
                    raise AssertionError('CLI did not exit')
        finally:
            sys.argv = saved
        invoke.assert_called_once()
        script = invoke.call_args.kwargs['input'].decode()
        assert 'READ ONLY;' in script and 'FROM public.installation_events' in script
        assert 'FOR UPDATE' not in script and 'FROM public.installation_transition(' not in script
        assert not re.search(r'\b(INSERT|UPDATE|DELETE|CALL)\b', script, re.I)
        if request:
            assert f'\\bind {A} {X} 0 {request}\n' in script
        out, err = stdout.getvalue(), stderr.getvalue()
        ok = code == expected and all(token not in out + err for token in (s, 'Traceback', '"events":'))
        if expected == 6:
            ok &= bool(err.strip()) and 'dobíhat' not in err
            ok &= all(token not in out + err for token in (actor, reason, r, 'db_role ='))
        elif expected == 3:
            ok &= 'dobíhat' in err and actor not in out + err and reason not in out + err
        else:
            ok &= actor not in err and reason not in err and out.count(reason) == len(events or [])
            ok &= all(event['request_id'] in out for event in events or [])
            ok &= 'ALLOWED' in out if consistent else 'INCONSISTENT' in err
        if not ok:
            failures.append((label, expected, code, s in out, actor in out, reason in out, bool(err)))

    check('foreign', [foreign], 6)
    check('mixed', [wanted, foreign], 6)
    check('duplicate', [wanted, wanted], 6)
    check('missing id', [old], 6)
    for value in (None, False, 0, '', 'not-uuid', {}, []):
        check('bad id ' + repr(value), [dict(old, request_id=value)], 6)
    for value in (False, 0, '', 'text', {}, wanted, 1):
        check('bad events ' + type(value).__name__, value, 6)
    for value in (None, False, 0, 'text', []):
        check('bad item ' + repr(value), [value], 6)
    check('current', [current], 0, t)
    check('historical', [wanted], 0)
    check('null', None, 3)
    check('empty', [], 3)
    check('inconsistent', [wanted], 4, consistent=False)
    check('inconsistent empty', None, 4, consistent=False)
    check('ordinary history', [current, wanted], 0, request=None)
    assert not failures, ('case, expected, actual, foreign UUID, actor, reason, stderr', failures)
    print('Request lookup validation and ordinary history passed.', flush=True)


def cleanup():
    project = ENV['COMPOSE_PROJECT_NAME']
    assert re.fullmatch(r'squares-admin-[0-9a-f]{32}', project)
    assert Path.cwd().resolve() == Path(work).resolve()
    assert json.loads(compose('config', '--format', 'json').stdout)['name'] == project
    for cid in compose('ps', '-aq').stdout.decode().split():
        labels = json.loads(subprocess.check_output(
            ['docker', 'inspect', '--format', '{{json .Config.Labels}}', cid], env=ENV, timeout=30))
        assert labels['com.docker.compose.project'] == project
        assert labels['com.docker.compose.service'] == 'db'
    compose('down', '-v', '--timeout', '5')
    assert not compose('ps', '-aq').stdout.strip()


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('Run without -O')
    if len(sys.argv) > 2:
        raise SystemExit('Expected at most one synthetic export directory')
    original = Path.cwd()
    with tempfile.TemporaryDirectory() as work:
        os.chdir(work)
        try:
            with tarfile.open(ROOT / 'target/squares-dev01-4.7.1.tar.gz') as package:
                for name in ('account-admin.py', 'account-admin.sh'):
                    entry = package.getmember(name)
                    assert entry.isfile() and entry.mode == (0o700 if name.endswith('.sh') else 0o600)
                    assert package.extractfile(entry).read() == (SOURCE / name).read_bytes()
                    Path(name).write_bytes(package.extractfile(entry).read())
                    Path(name).chmod(entry.mode)
            transport_checks()
            transition_checks()
            installation_protocol()
            request_lookup_checks()
            setup()
            operator_checks()
            check()
            print('Completed cli() calls by expected exit code:', sorted(CLI_RESULTS.items()))
            print('Account administration checks passed.')
        finally:
            if Path('compose.yaml').exists():
                cleanup()
            os.chdir(original)
