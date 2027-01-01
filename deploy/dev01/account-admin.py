"""Local account administration through the existing Compose database."""
from datetime import datetime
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
  ./account-admin.sh installations A [--after X]
  ./account-admin.sh installation A X
  ./account-admin.sh installation-history A X [--before N | --request R]
  ./account-admin.sh revoke-installation A X
  ./account-admin.sh allow-installation A X
A = account_id, X = installation_id, R = request_id (celá UUID), N = kladná revize.
Seznam a historie po 20, hranice výlučné. Historie obsahuje citlivé údaje.
REVOKE platí i při blokaci, ALLOW jen u ACTIVE. DELETED nelze měnit.
Odvolání nemá automatický konec a neukončuje relace Keycloaku.
Zadejte operátora a skrytý důvod. DUPLICATE dokládá jen původní úspěch.
Potvrďte přesně REVOKE nebo ALLOW. Při nejistotě ověřte --request R.
Bez délky platí blokace na neurčito. Den má 86400 sekund.
Blokace účtu vyžaduje operátora, důvod a potvrzení BLOCK nebo UNBLOCK.
Jméno operátora nesmí začínat system: ani migration: (bez ohledu na velikost
písmen a okolní mezery). Pro důvod toto omezení neplatí.
Block uspěje při CREATED nebo UNCHANGED, unblock při UNBLOCKED nebo EXPIRED.
U blokací účtu při nejistotě ověřte status a history před dalším pokusem.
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


def unique_fields(items):
    result = dict(items)
    if len(result) != len(items):
        raise ValueError()
    return result


def database(query, change=False):
    begin = LOCK if change else 'BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\n'
    script = SESSION + begin + query + 'COMMIT;\n'
    result = subprocess.run(
        ['docker', 'compose', '-f', 'compose.yaml', 'exec', '-T', 'db',
         'psql', '-XqAtw', '-v', 'ON_ERROR_STOP=1', '-U', 'squares', '-d', 'squares'],
        input=script.encode(), stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        timeout=35, check=True)
    return json.loads(result.stdout, object_pairs_hook=unique_fields) if result.stdout.strip() else None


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
        print(''.join('?' if unsafe(c) else c for c in key) + ' = ' + ''.join('?' if unsafe(c) else c for c in text))


def prompt(label, limit, secret=False):
    if secret and sys.stdin.isatty():
        warnings.simplefilter('error', getpass.GetPassWarning)
        value = getpass.getpass(label)
    else:
        print(label, end='', file=sys.stderr, flush=True)
        line = sys.stdin.buffer.readline(limit * 4 + 2)
        if not line.endswith(b'\n'):
            if len(line) > limit * 4:
                fail(2, 'Překročen limit znaků.')
            fail(5, 'Vstup nedokončen, zrušeno.')
        try:
            value = line[:-1].decode('utf-8')
        except UnicodeDecodeError:
            fail(2, 'Neplatný vstup UTF-8.')
    if not value.strip() or len(value) > limit or any(map(unsafe, value)):
        fail(2, 'Neplatný vstup, limit znaků ' + str(limit))
    return value


def account_lock(account):
    return bind('SELECT EXISTS (SELECT FROM public.accounts WHERE account_id=$1::uuid FOR UPDATE) AS locked',
                account, capture=True)


def confirmation(action):
    actor = prompt('Operátor (deklarované jméno, neověřeno SSH): ', 100).strip()
    if actor.casefold().startswith(('system:', 'migration:')):
        fail(2, 'Prefixy system: a migration: jsou rezervované pro interní operace.')
    reason = prompt('Důvod (neuvádějte hesla ani tokeny): ', 500, True)
    try:
        confirmed = prompt('Potvrďte zadáním ' + action.upper() + ': ', 20)
    except SystemExit as error:
        if action in ('ALLOW', 'REVOKE') and error.code == 2:
            fail(5, 'Zrušeno.')
        raise
    if confirmed != action.upper():
        fail(5, 'Zrušeno.')
    return actor, reason


def change(action, account, block, duration, version):
    actor, reason = confirmation(action)
    values = [account, block, actor.encode().hex(), reason.encode().hex(),
              json.dumps(version).encode().hex()]
    args = "$1::uuid,$2::uuid,convert_from(decode($3,'hex'),'UTF8'),convert_from(decode($4,'hex'),'UTF8')"
    if action == 'block':
        call = 'public.block_account(' + args + ',nullif($6::bigint,0))'
        values.append(duration)
    else:
        call = 'public.unblock_account(' + args + ')'
    lock = account_lock(account)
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


MAX_REVISION = 9223372036854775807
ACTIONS = {'revoke-installation': 'REVOKE', 'allow-installation': 'ALLOW'}

# A matching signature alone also accepts V7. Check the complete supported history
# in the same session, including again after human confirmation.
INSTALLATION_SCHEMA = """
DO $schema$
DECLARE
    supported constant text[] := ARRAY[
        '1:V1__create_identities.sql:978026197', '2:V2__create_games.sql:-475367721',
        '3:V3__create_casual_leaderboard.sql:-2099425115', '4:V4__create_account_blocks.sql:1251638628',
        '5:V5__account_block_transitions.sql:1430792551', '6:V6__create_unscored_game_submissions.sql:1064014483',
        '7:V7__installation_events.sql:-171586797', '8:V8__revoke_during_block.sql:304763215',
        '9:V9__prepare_account_removal.sql:-1038607319', '10:V10__track_game_history_revisions.sql:2106309695'];
    history text[];
BEGIN
    SELECT array_agg(CASE WHEN success AND type='SQL' AND installed_rank::text=version
             THEN version || ':' || script || ':' || checksum END ORDER BY installed_rank)
    INTO history FROM public.flyway_schema_history;
    IF history IS NULL OR history NOT IN (supported[1:8], supported[1:9], supported)
       OR NOT EXISTS (SELECT FROM pg_proc WHERE oid=to_regprocedure(
           'public.installation_transition(uuid,uuid,text,bigint,uuid,text,text)')
           AND proargnames[1:7]=ARRAY['p_account','p_installation','p_action','p_expected',
                                       'p_request','p_actor','p_reason']
           AND prokind='f' AND NOT prosecdef AND proowner='squares'::regrole
           AND pg_get_function_result(oid) =
               'TABLE(outcome text, applied_revision bigint, current_revision bigint, current_revoked_at timestamp with time zone)')
    THEN RAISE EXCEPTION 'Unsupported schema'; END IF;
END
$schema$;
"""

# V7 numbers events consecutively, starting with REVOKE. Check every link,
# not just the visible history page, and compare timestamps in PostgreSQL.
CHAIN = """
SELECT count(*) AS total, count(DISTINCT revision) AS distinct_count,
       bool_and(revision>0 AND previous_revision IS NOT DISTINCT FROM nullif(revision-1,0)
           AND action=CASE WHEN revision%2=1 THEN 'REVOKE' ELSE 'ALLOW' END) AS linked
FROM public.installation_events WHERE account_id=d.account_id AND installation_id=d.installation_id
"""
PAIRS = """
SELECT d.installation_id,d.platform,d.app_version,d.core_version,d.locale,d.created_at,
       d.last_seen_at,d.revoked_at,e.revision,e.action,e.occurred_at,e.origin,e.request_id,
       h.total=h.distinct_count AND h.total=coalesce(e.revision,0) AND coalesce(h.linked,true)
         AND d.revoked_at IS NOT DISTINCT FROM
             (CASE WHEN e.action='REVOKE' THEN e.occurred_at END) AS consistent
FROM public.installations d
LEFT JOIN LATERAL (
    SELECT revision,action,occurred_at,origin,request_id FROM public.installation_events
    WHERE account_id=d.account_id AND installation_id=d.installation_id
    ORDER BY revision DESC LIMIT 1
) e ON true
CROSS JOIN LATERAL (""" + CHAIN + """) h
WHERE d.account_id=$1::uuid AND """
EVENTS = """
SELECT json_agg(ev ORDER BY revision DESC) FROM (
    SELECT revision,previous_revision,action,occurred_at,request_id,origin,actor,reason,db_role
    FROM public.installation_events WHERE account_id=$1::uuid AND installation_id=$2::uuid
      AND ($3::bigint=0 OR revision<$3::bigint)
      AND ($4::text='0' OR request_id=nullif($4::text,'0')::uuid)
    ORDER BY revision DESC LIMIT 21
) ev
"""


def installation_query(account, device, after, before, request, history):
    if device:
        pairs = PAIRS + "d.installation_id=$2::uuid"
        values = [account, device]
    else:
        pairs = PAIRS + """($2::text='0' OR d.installation_id>nullif($2::text,'0')::uuid)
                           ORDER BY d.installation_id LIMIT 21"""
        values = [account, after]
    events = 'NULL'
    if history:
        events = '(' + EVENTS + ')'
        values.extend([before, request])
    query = "SELECT json_build_object('account',(" + SUMMARY + """),
        'pairs',(SELECT json_agg(pair ORDER BY installation_id) FROM (""" + pairs + """) pair),
        'events',""" + events + ")"
    return INSTALLATION_SCHEMA + bind(query, *values)


def installation_commands(command, account, extra):
    history = command == 'installation-history'
    device = None
    after = before = request = '0'
    if command != 'installations':
        if not extra:
            fail(2, HELP)
        device = identifier(extra[0])
        extra = extra[1:]
    if extra:
        if len(extra) != 2:
            fail(2, HELP)
        option, value = extra
        if not device and option == '--after':
            after = identifier(value)
        elif history and option == '--request':
            request = identifier(value)
        elif history and option == '--before':
            if not re.fullmatch('[1-9][0-9]{0,18}', value) or int(value) > MAX_REVISION:
                fail(2, 'Očekávána kladná revize bigint.')
            before = value
        else:
            fail(2, HELP)
    try:
        page = database(installation_query(account, device, after, before, request, history))
    except (OSError, ValueError, subprocess.SubprocessError):
        fail(6, 'Nelze ověřit schéma V8–V10 nebo načíst data. Prověřte Flyway, funkci a připojení.')
    if request != '0':
        # json_agg returns null for no match. The latest decision may have a different UUID.
        events = page['events']
        if events is not None:
            if not isinstance(events, list) or len(events) > 1:
                fail(6, 'Neověřitelná odpověď při dohledání požadavku.')
            if events and (not isinstance(events[0], dict) or events[0].get('request_id') != request):
                fail(6, 'Neověřitelná odpověď při dohledání požadavku.')
    row = page['account']
    if not row:
        fail(3, 'MISSING Účet nenalezen.')
    version = row.pop('version')
    if (row['account_id'] != account or row['status'] not in ('ACTIVE', 'BLOCKED', 'DELETED')
            or row['state'] not in ('EFFECTIVE', 'NONE', 'EXPIRED_PENDING', 'INCONSISTENT')
            or not isinstance(version, list) or len(version) != 6):
        raise ValueError()
    show(row)
    bad = row['state'] == 'INCONSISTENT'
    if row['state'] == 'EXPIRED_PENDING':
        print('Splatná blokace dosud nebyla uzavřena.')
    if row['status'] != 'ACTIVE':
        print('Stav účtu brání přístupu i z povolené instalace.')
    pairs = page['pairs'] or []
    if device and not pairs:
        fail(3, 'MISSING Dvojice účtu a instalace nenalezena.')
    if not pairs:
        print('Účet nemá instalace.' if after == '0' else 'Žádné další instalace.')
    for pair in pairs[:20]:
        if device and (len(pairs) != 1 or pair['installation_id'] != device):
            raise ValueError()
        if pair.pop('consistent') is not True:
            bad = True
            pair['installation_state'] = 'INCONSISTENT'
        else:
            if pair['revision'] is None:
                pair['revision'] = 0
            if (not valid_revision(pair['revision'])
                    or (pair['revision'] % 2 == 1) != (pair['revoked_at'] is not None)):
                raise ValueError()
            pair['installation_state'] = 'REVOKED' if pair['revoked_at'] is not None else 'ALLOWED'
        print('---')
        show(pair)
    if len(pairs) > 20:
        print('./account-admin.sh installations', account, '--after', identifier(pairs[19]['installation_id']))
    if history:
        events = page['events'] or []
        for event in events[:20]:
            print('---')
            if event['origin'] == 'LEGACY':
                print('Import LEGACY, operátor a důvod nejsou známi.')
            show(event)
        if len(events) > 20:
            cursor = events[19]['revision']
            if type(cursor) is not int or not 0 < cursor <= MAX_REVISION:
                raise ValueError()
            print('./account-admin.sh installation-history', account, device, '--before', cursor)
        if not events and request != '0':
            fail(4 if bad else 3, ('INCONSISTENT. ' if bad else '') +
                 'V tomto snímku není potvrzená událost. Příkaz může dobíhat. Po skončení procesu '
                 'znovu ověřte požadavek, načtěte detail a před novým zásahem znovu rozhodněte.')
        if not events:
            print('Na této stránce nejsou události.')
    if bad:
        fail(4, 'INCONSISTENT Prověřte historii účtu a instalace. Změna odmítnuta.')
    if command not in ACTIONS:
        return 0
    if row['status'] == 'DELETED':
        fail(4, 'DELETED Odstraněný účet nelze měnit.')
    action = ACTIONS[command]
    if action == 'ALLOW' and row['status'] == 'BLOCKED':
        fail(4, 'BLOCKED Instalaci během blokace nelze povolit.')
    return installation_change(account, device, action, pairs[0]['revision'], version)


WRITE_PAIR = """
SELECT CASE
 WHEN pair.installation_id IS NULL THEN json_build_object('outcome','MISSING',
       'applied_revision',NULL,'current_revision',NULL,'current_revoked_at',NULL)
 WHEN NOT pair.consistent OR (""" + VERSION + """) IS DISTINCT FROM
       convert_from(decode($7,'hex'),'UTF8')::jsonb
 THEN json_build_object('outcome',CASE WHEN pair.consistent THEN 'STALE' ELSE 'INCONSISTENT' END,
       'applied_revision',NULL,'current_revision',coalesce(pair.revision,0),'current_revoked_at',pair.revoked_at)
 ELSE (SELECT row_to_json(result) FROM public.installation_transition(
       $1::uuid,$2::uuid,convert_from(decode($3,'hex'),'UTF8'),$4::bigint,$5::uuid,
       convert_from(decode($6,'hex'),'UTF8'),convert_from(decode($8,'hex'),'UTF8')) result)
 END """ + PROFILE + """
 LEFT JOIN public.account_blocks b ON b.account_id=a.account_id AND b.unblocked_at IS NULL
 LEFT JOIN (""" + PAIRS + """d.installation_id=$2::uuid) pair ON true
 WHERE a.account_id=$1::uuid"""

REFUSALS = {
    'STALE': (4, 'Stav se změnil. Načtěte detail a vyžádejte nové potvrzení.'),
    'INCONSISTENT': (4, 'Zastavte a prověřte stav a historii.'),
    'CONFLICT': (4, 'Zastavte a prověřte původ UUID požadavku.'),
    'BLOCKED': (4, 'Účet je blokovaný, povolení odmítnuto.'),
    'DELETED': (4, 'Účet byl odstraněn.'),
    'MISSING': (3, 'Účet nebo instalace nenalezena.'),
    'INVALID': (2, 'Databáze odmítla neplatný vstup.'),
}


def valid_revision(value):
    return type(value) is int and 0 <= value <= MAX_REVISION


def installation_result(reply, action, expected):
    if not isinstance(reply, dict) or set(reply) != {
            'outcome', 'applied_revision', 'current_revision', 'current_revoked_at'}:
        raise ValueError()
    outcome = reply['outcome']
    applied, current = reply['applied_revision'], reply['current_revision']
    stamp = reply['current_revoked_at']
    if applied is not None and (not valid_revision(applied) or applied != expected + 1):
        raise ValueError()
    if stamp is not None:
        if not isinstance(stamp, str) or not re.fullmatch(
                r'[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{1,6})?\+00:00', stamp):
            raise ValueError()
        datetime.fromisoformat(stamp)
    if outcome in ('MISSING', 'CONFLICT', 'INVALID'):
        if current is not None or stamp is not None:
            raise ValueError()
    elif not valid_revision(current):
        raise ValueError()
    elif outcome != 'INCONSISTENT' and (current % 2 == 1) != (stamp is not None):
        raise ValueError()
    goal = (action == 'REVOKE') == (stamp is not None)
    if outcome in ('APPLIED', 'DUPLICATE'):
        if applied is None or applied > current or (applied % 2 == 1) != (action == 'REVOKE'):
            raise ValueError()
        if outcome == 'DUPLICATE':
            return (0 if goal else 4), (f'DUPLICATE Dřívější úspěch v revizi {applied}, '
                                       f'nyní revize {current}. ' +
                                       ('Cíl stále platí.' if goal else 'Cíl nyní neplatí.'))
        if current == applied and goal:
            return 0, f'APPLIED Potvrzena revize {current}.'
    elif applied is None:
        if outcome == 'UNCHANGED' and current == expected and goal:
            return 0, 'UNCHANGED Stav již odpovídá, bez nové události.'
        if outcome == 'BLOCKED' and action != 'ALLOW':
            raise ValueError()
        if outcome in REFUSALS:
            code, message = REFUSALS[outcome]
            return code, outcome + ' ' + message
    raise ValueError()


def installation_change(account, device, action, expected, version):
    if not valid_revision(expected):
        raise ValueError()
    print(action, 'account_id =', account, 'installation_id =', device, 'expected_revision =', expected)
    print('Jen tato dvojice včetně kopií stejného ID.')
    print('Odvolání neukončuje relace Keycloaku ani neblokuje fyzický počítač.' if action == 'REVOKE'
          else 'Povolení nemění stav účtu ani nezaručuje okamžité obnovení místní synchronizace.')
    request = str(uuid.uuid4())
    lookup = f'./account-admin.sh installation-history {account} {device} --request {request}'
    print('request_id =', request)
    print(lookup, flush=True)
    actor, reason = confirmation(action)
    values = [account, device, action.encode().hex(), str(expected), request, actor.encode().hex(),
              json.dumps(version).encode().hex(), reason.encode().hex()]
    query = INSTALLATION_SCHEMA + account_lock(account) + bind(WRITE_PAIR, *values)
    try:
        answer = database(query, True)
        code, message = installation_result(answer, action, expected)
        print(message, flush=True)
    except (OSError, ValueError, TypeError, RecursionError, subprocess.SubprocessError, KeyboardInterrupt):
        fail(6, 'Neznámý výsledek. Neopakujte změnu. Ověřte po skončení původního procesu:\n' + lookup)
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
    if action in ACTIONS or action in ('installations', 'installation', 'installation-history'):
        return installation_commands(action, account, extra)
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
    except (OSError, ValueError, KeyError, TypeError, AttributeError, RecursionError, subprocess.SubprocessError):
        fail(6, 'Neplatná odpověď nebo nedostupná databáze.')
