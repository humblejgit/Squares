"""Local account administration through the existing Compose database."""
import getpass
import json
import re
import subprocess
import sys
import unicodedata
import uuid
import warnings

HELP = """Správa účtů Squares (časy UTC)
  ./account-admin.sh help
  ./account-admin.sh find <handle>
  ./account-admin.sh status <account_id>
  ./account-admin.sh history <account_id> [--before <block_id>]
  ./account-admin.sh block <account_id> [--duration 30m|2h|7d]
  ./account-admin.sh unblock <account_id> <block_id>
Bez délky platí blokace na neurčito. Den má 86400 sekund.
Změna vyžaduje jméno operátora, důvod a potvrzení BLOCK nebo UNBLOCK.
Jméno operátora nesmí začínat system: ani migration: (bez ohledu na velikost
písmen a okolní mezery). Pro důvod toto omezení neplatí.
Block uspěje při CREATED nebo UNCHANGED, unblock při UNBLOCKED nebo EXPIRED.
Při nejistém výsledku ověřte status a history před dalším pokusem.
Kódy: 0 hotovo, 2 vstup, 3 nenalezeno, 4 odmítnuto, 5 zrušeno, 6 chyba/neznámý výsledek."""

# ACTIVE belongs to expire_account only. A stale manual close returns STALE.
COMMON_REFUSALS = {'STALE', 'MISSING', 'DELETED', 'INCONSISTENT'}
ALLOWED_RESULTS = {
    'block': COMMON_REFUSALS | {'CREATED', 'UNCHANGED', 'BLOCKED'},
    'unblock': COMMON_REFUSALS | {'UNBLOCKED', 'EXPIRED'},
}

RESULTS = {
    'CREATED': (0, 'Blokace vytvořena.'),
    'UNCHANGED': (0, 'Stejná blokace již existuje.'),
    'BLOCKED': (4, 'Účet už má účinnou blokaci.'),
    'UNBLOCKED': (0, 'Blokace ručně ukončena.'),
    'EXPIRED': (0, 'Blokace skončila podle plánu. Evidována expirace.'),
    'STALE': (4, 'Neaktuální stav nebo nesprávné block_id. Znovu ověřte stav.'),
    'MISSING': (3, 'Účet nenalezen.'),
    'DELETED': (4, 'Odstraněný účet nelze měnit.'),
    'INCONSISTENT': (4, 'Nesoulad historie účtu. Vyžaduje ruční prověření.'),
}

# All queries return at most one JSON value. Tokens in \bind are restricted
# to UUIDs, numbers and hex, never psql syntax or SQL literals from the user.
def bind(sql, *values, capture=False):
    if not all(re.fullmatch(r'[0-9a-f-]+', v) for v in values):
        raise ValueError()
    end = '\\gset' if capture else '\\g'
    return sql + '\n\\bind ' + ' '.join(values) + '\n' + end + '\n'


SESSION = r"""
SET search_path = pg_catalog, public, pg_temp;
SET timezone = 'UTC';
SET statement_timeout = '10s';
SET lock_timeout = '4s';
DO $guard$
BEGIN
    IF current_user <> 'squares' OR session_user <> 'squares' OR current_database() <> 'squares'
       OR current_setting('is_superuser') <> 'off' THEN
        RAISE EXCEPTION 'Unexpected database or role';
    END IF;
END
$guard$;
"""

# Refuse to send a mutation when standard PostgreSQL logging could record bind values.
LOCK = """
BEGIN ISOLATION LEVEL READ COMMITTED;
DO $guard$
BEGIN
    IF current_setting('log_parameter_max_length_on_error') <> '0' OR
       (current_setting('log_parameter_max_length') <> '0' AND
        (current_setting('log_statement') <> 'none' OR current_setting('log_min_duration_statement') <> '-1'
         OR current_setting('log_min_duration_sample') <> '-1'
         OR current_setting('log_transaction_sample_rate')::float <> 0)) THEN
        RAISE EXCEPTION 'Unsafe parameter logging';
    END IF;
END
$guard$;
"""


def database(query, change=False):
    script = SESSION + (LOCK if change else 'BEGIN READ ONLY;\n') + query + 'COMMIT;\n'
    result = subprocess.run(
        ['docker', 'compose', '-f', 'compose.yaml', 'exec', '-T', 'db',
         'psql', '-XqAtw', '-v', 'ON_ERROR_STOP=1', '-U', 'squares', '-d', 'squares'],
        input=script.encode(), stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        timeout=35, check=True)
    return json.loads(result.stdout) if result.stdout.strip() else None


PROFILE = """
FROM public.accounts a
LEFT JOIN public.player_identities i USING (account_id)
LEFT JOIN public.players p USING (player_id)
"""
# Compare the displayed row versions after acquiring the account lock in a
# separate statement (fresh READ COMMITTED snapshot after a concurrent writer).
VERSION = "jsonb_build_array(a.xmin, a.updated_at, i.player_id, p.xmin, b.block_id, b.xmin)"
TARGET = PROFILE + """
LEFT JOIN public.account_blocks b ON b.account_id=a.account_id AND b.unblocked_at IS NULL
WHERE a.account_id=$1::uuid
"""
SUMMARY = """
SELECT json_build_object('account_id',a.account_id,'status',a.status,'player_id',i.player_id,
    'handle',p.handle,'display_name',p.display_name,'block_id',b.block_id,
    'blocked_at',b.blocked_at,'scheduled_end_at',b.scheduled_end_at,
    'state',CASE
        WHEN (a.status='BLOCKED') <> (b.block_id IS NOT NULL)
             OR b.blocked_at>statement_timestamp()
             OR EXISTS (SELECT FROM public.account_blocks h WHERE h.account_id=a.account_id
                        AND h.unblocked_at>statement_timestamp()) THEN 'INCONSISTENT'
        WHEN b.block_id IS NULL THEN 'NONE'
        WHEN b.scheduled_end_at<=statement_timestamp() THEN 'EXPIRED_PENDING'
        ELSE 'EFFECTIVE' END,
    'version',""" + VERSION + ')' + TARGET

HISTORY = """
SELECT json_build_object('valid', $2::text='0' OR EXISTS
    (SELECT FROM public.account_blocks WHERE account_id=a.account_id AND block_id=nullif($2::text,'0')::uuid),
    'rows', (SELECT json_agg(h ORDER BY h.blocked_at DESC,h.block_id DESC) FROM (
        SELECT block_id,origin,blocked_at,scheduled_end_at,unblocked_at,effective_period,
               blocked_by,reason,unblocked_by,unblock_reason
        FROM public.account_blocks WHERE account_id=a.account_id AND
            ($2::text='0' OR (blocked_at,block_id) <
             (SELECT blocked_at,block_id FROM public.account_blocks WHERE account_id=a.account_id AND block_id=nullif($2::text,'0')::uuid))
        ORDER BY blocked_at DESC,block_id DESC LIMIT 21
    ) h)) FROM public.accounts a WHERE a.account_id=$1::uuid
"""

def fail(code, message):
    print(message, file=sys.stderr)
    raise SystemExit(code)


def identifier(value):
    if not re.fullmatch('[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}', value):
        fail(2, 'Očekáváno UUID ve tvaru 8-4-4-4-12.')
    return str(uuid.UUID(value))


def seconds(value):
    match = re.fullmatch(r'([1-9][0-9]{0,7})([mhd])', value)
    if not match:
        fail(2, 'Neplatná délka. Příklad 30m, 2h nebo 7d.')
    unit = {'m': 60, 'h': 3600, 'd': 86400}[match[2]]
    n = int(match[1])
    if n > 2147483647 // unit:
        fail(2, 'Překročen limit 2147483647 sekund.')
    return str(n * unit)


def unsafe(c):
    return unicodedata.category(c) in ('Cc', 'Cf', 'Cs', 'Zl', 'Zp')


def show(row):
    # Escape control characters even in imported legacy data.
    for key, value in row.items():
        text = json.dumps(value, ensure_ascii=False)
        print(key + ' = ' + ''.join('?' if unsafe(c) else c for c in text))


def prompt(label, limit, secret=False):
    if secret and sys.stdin.isatty():
        warnings.simplefilter('error', getpass.GetPassWarning)
        value = getpass.getpass(label)
    else:
        print(label, end='', file=sys.stderr, flush=True)
        line = sys.stdin.buffer.readline(limit * 4 + 2)
        if not line.endswith(b'\n'):
            fail(5, 'Vstup nedokončen, zrušeno.')
        value = line[:-1].decode('utf-8')
    if not value.strip() or len(value) > limit or any(map(unsafe, value)):
        fail(2, 'Neplatný vstup, limit znaků ' + str(limit))
    return value


def change(action, account, block, duration, version):
    actor = prompt('Operátor (deklarované jméno, neověřeno SSH): ', 100).strip()
    if actor.casefold().startswith(('system:', 'migration:')):
        fail(2, 'Prefixy system: a migration: jsou rezervované pro interní operace.')
    reason = prompt('Důvod (neuvádějte hesla ani tokeny): ', 500, True)
    if prompt('Potvrďte zadáním ' + action.upper() + ': ', 20) != action.upper():
        fail(5, 'Zrušeno.')
    values = [account, block, actor.encode().hex(), reason.encode().hex(),
              json.dumps(version).encode().hex()]
    args = "$1::uuid,$2::uuid,convert_from(decode($3,'hex'),'UTF8'),convert_from(decode($4,'hex'),'UTF8')"
    if action == 'block':
        call = 'public.block_account(' + args + ',nullif($6::bigint,0))'
        values.append(duration)
    else:
        call = 'public.unblock_account(' + args + ')'
    lock = bind('SELECT EXISTS (SELECT FROM public.accounts WHERE account_id=$1::uuid FOR UPDATE) AS locked',
                account, capture=True)
    sql = """SELECT to_json(coalesce((SELECT CASE WHEN """ + VERSION + """ =
             convert_from(decode($5,'hex'),'UTF8')::jsonb THEN """ + call + " ELSE 'STALE' END " + TARGET + "), 'MISSING'))"
    try:
        answer = database(lock + bind(sql, *values), True)
        if answer not in ALLOWED_RESULTS[action]:
            raise ValueError()
    except (OSError, ValueError, TypeError, subprocess.SubprocessError, KeyboardInterrupt):
        fail(6, 'Neznámý výsledek. Neopakujte změnu. Ověřte status a history podle account_id a block_id výše.')
    code, message = RESULTS[answer]
    print(answer, message)
    return code


def main(args):
    if not args or args == ['help']:
        print(HELP)
        return 0
    action, *params = args
    if action == 'find' and len(params) == 1:
        if not re.fullmatch('[a-zA-Z0-9][a-zA-Z0-9_-]{2,23}', params[0]):
            fail(2, 'Neplatný handle.')
        row = database(bind("""
            SELECT json_build_object('account_id',a.account_id,'player_id',i.player_id,
                'handle',p.handle,'display_name',p.display_name,'status',a.status)
            """ + PROFILE + " WHERE p.normalized_handle=convert_from(decode($1,'hex'),'UTF8')",
                            params[0].lower().encode().hex()))
        if not row:
            fail(3, 'Profil nenalezen.')
        show(row)
        return 0
    if not params:
        fail(2, HELP)
    account = identifier(params[0])
    extra = params[1:]
    if action == 'history' and (not extra or len(extra) == 2 and extra[0] == '--before'):
        page = database(bind(HISTORY, account, identifier(extra[1]) if extra else '0'))
        if not page or not page['valid']:
            fail(3, 'Účet nebo zadaný interval nenalezen.')
        rows = page['rows'] or []
        print('account_id =', account, '| UTC | záznamů na stránce:', min(20, len(rows)))
        for row in rows[:20]:
            print('---')
            show(row)
        if len(rows) > 20:
            print('./account-admin.sh history', account, '--before', rows[19]['block_id'])
        return 0
    duration = '0'
    if action == 'block' and (not extra or len(extra) == 2 and extra[0] == '--duration'):
        duration = seconds(extra[1]) if extra else '0'
        block = str(uuid.uuid4())
    elif action == 'unblock' and len(extra) == 1:
        block = identifier(extra[0])
    elif action != 'status' or extra:
        fail(2, HELP)

    row = database(bind(SUMMARY, account))
    if not row:
        fail(3, 'MISSING Účet nenalezen.')
    version = row.pop('version')
    show(row)
    print({'INCONSISTENT': 'Nesoulad historie účtu.', 'NONE': 'Bez otevřené blokace.',
           'EXPIRED_PENDING': 'Vypršela, čeká na administrativní uzavření.',
           'EFFECTIVE': 'Účinná blokace.'}[row['state']])
    if action == 'status':
        return 0
    if row['status'] == 'DELETED':
        fail(4, 'DELETED Odstraněný účet nelze měnit.')
    if row['state'] == 'INCONSISTENT':
        fail(4, 'INCONSISTENT Prověřte historii.')
    if action == 'block' and row['state'] == 'EFFECTIVE':
        fail(4, 'BLOCKED Účet už má účinnou blokaci.')
    if action == 'unblock' and block != row['block_id']:
        fail(4, 'STALE Nesprávné nebo již uzavřené block_id.')
    print(action.upper(), 'account_id =', account, 'block_id =', block)
    if action == 'block':
        print('Délka:', duration + ' s' if extra else 'na neurčito')
    sys.stdout.flush()
    return change(action, account, block, duration, version)


if __name__ == '__main__':
    try:
        sys.exit(main(sys.argv[1:]))
    except (EOFError, KeyboardInterrupt, getpass.GetPassWarning):
        fail(5, 'Zrušeno.')
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError):
        fail(6, 'Neplatná odpověď nebo nedostupná databáze.')
