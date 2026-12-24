-- The server keeps reading installations.revoked_at. Revision zero means no event.
CREATE FUNCTION public.installation_audit_text(v text, lim integer)
RETURNS boolean LANGUAGE sql IMMUTABLE SECURITY INVOKER
SET search_path = pg_catalog, pg_temp
AS $valid$
    SELECT v IS NOT NULL AND length(v) BETWEEN 1 AND lim
        AND btrim(v, U&' \00a0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200a\202f\205f\3000') <> ''
        -- C0/C1, format controls (including bidi), line and paragraph separators.
        AND v COLLATE "C" !~ U&'[\0001-\001f\007f-\009f\00ad\0600-\0605\061c\06dd\070f\0890-\0891\08e2\180e\200b-\200f\2028-\202e\2060-\2064\2066-\206f\feff\fff9-\fffb\+0110bd\+0110cd\+013430-\+01343f\+01bca0-\+01bca3\+01d173-\+01d17a\+0e0001\+0e0020-\+0e007f]'
        AND (lim <> 100 OR lower(ltrim(v, U&' \00a0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200a\202f\205f\3000') COLLATE "C")
            !~ '^(system|migration):')
$valid$;
REVOKE EXECUTE ON FUNCTION public.installation_audit_text(text,integer) FROM PUBLIC;

CREATE TABLE public.installation_events (
    request_id uuid PRIMARY KEY,
    account_id uuid NOT NULL,
    installation_id uuid NOT NULL,
    revision bigint NOT NULL,
    previous_revision bigint,
    action text NOT NULL,
    occurred_at timestamptz NOT NULL,
    origin text NOT NULL,
    actor text,
    reason text,
    db_role name NOT NULL,
    CONSTRAINT installation_events_pair UNIQUE (account_id, installation_id, revision),
    CONSTRAINT installation_events_owner FOREIGN KEY (account_id, installation_id)
        REFERENCES public.installations(account_id, installation_id),
    CONSTRAINT installation_events_link FOREIGN KEY (account_id, installation_id, previous_revision)
        REFERENCES public.installation_events(account_id, installation_id, revision),
    CONSTRAINT installation_events_order CHECK (revision > 0
        AND previous_revision IS NOT DISTINCT FROM nullif(revision - 1, 0)
        AND action = CASE WHEN revision % 2 = 1 THEN 'REVOKE' ELSE 'ALLOW' END),
    CONSTRAINT installation_events_audit CHECK (
        (origin = 'LEGACY' AND revision = 1 AND actor IS NULL AND reason IS NULL)
        OR (origin = 'ADMIN' AND isfinite(occurred_at)
            AND public.installation_audit_text(actor,100) AND public.installation_audit_text(reason,500)))
);

CREATE FUNCTION public.protect_installation_events()
RETURNS trigger LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, pg_temp
AS $protect$
BEGIN
    RAISE EXCEPTION 'Installation history is append-only' USING ERRCODE = '55000';
END
$protect$;
REVOKE EXECUTE ON FUNCTION public.protect_installation_events() FROM PUBLIC;
CREATE TRIGGER installation_events_immutable BEFORE UPDATE OR DELETE OR TRUNCATE
    ON public.installation_events FOR EACH STATEMENT EXECUTE FUNCTION public.protect_installation_events();

LOCK TABLE public.installations IN SHARE MODE;
INSERT INTO public.installation_events
    (request_id, account_id, installation_id, revision, action, occurred_at, origin, db_role)
SELECT gen_random_uuid(), account_id, installation_id, 1, 'REVOKE', revoked_at, 'LEGACY', current_user
FROM public.installations WHERE revoked_at IS NOT NULL;

-- One command per transaction at READ COMMITTED. No user interaction while holding locks.
CREATE FUNCTION public.installation_transition(
    p_account uuid, p_installation uuid, p_action text, p_expected bigint,
    p_request uuid, p_actor text, p_reason text
) RETURNS TABLE(outcome text, applied_revision bigint, current_revision bigint, current_revoked_at timestamptz)
LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, pg_temp
AS $transition$
DECLARE
    state text;
    registered boolean;
    prior public.installation_events%ROWTYPE;
    latest public.installation_events%ROWTYPE;
    event_time timestamptz;
BEGIN
    IF p_account IS NULL OR p_installation IS NULL OR p_request IS NULL
        OR p_action IS NULL OR p_action NOT IN ('REVOKE','ALLOW')
        OR p_expected IS NULL OR p_expected < 0
        OR NOT public.installation_audit_text(p_actor,100)
        OR NOT public.installation_audit_text(p_reason,500) THEN
        outcome := 'INVALID';
        RETURN NEXT;
        RETURN;
    END IF;

    SELECT status INTO state FROM public.accounts WHERE account_id=p_account FOR UPDATE;
    SELECT revoked_at INTO current_revoked_at FROM public.installations
        WHERE account_id=p_account AND installation_id=p_installation FOR UPDATE;

    registered := FOUND;
    -- Different accounts can race for a single request UUID. Hash collisions only serialize
    -- unrelated commands. Use the two-int namespace, separate from the game's bigint lock.
    PERFORM pg_advisory_xact_lock(7, hashtext(p_request::text));
    SELECT * INTO prior FROM public.installation_events WHERE request_id=p_request;
    IF FOUND AND (prior.origin <> 'ADMIN' OR prior.account_id <> p_account
        OR prior.installation_id <> p_installation OR prior.action <> p_action
        OR prior.revision - 1 <> p_expected OR prior.actor <> p_actor OR prior.reason <> p_reason) THEN
        outcome := 'CONFLICT';
        current_revoked_at := NULL;
        RETURN NEXT;
        RETURN;
    END IF;

    IF state IS NULL OR NOT registered THEN
        outcome := 'MISSING';
        RETURN NEXT;
        RETURN;
    END IF;
    SELECT * INTO latest FROM public.installation_events
        WHERE account_id=p_account AND installation_id=p_installation ORDER BY revision DESC LIMIT 1;
    current_revision := coalesce(latest.revision, 0);
    IF current_revoked_at IS DISTINCT FROM
        (CASE WHEN latest.action='REVOKE' THEN latest.occurred_at END)
        OR current_revision <> (SELECT count(*) FROM public.installation_events
            WHERE account_id=p_account AND installation_id=p_installation) THEN
        outcome := 'INCONSISTENT';
    ELSIF prior.request_id IS NOT NULL THEN
        outcome := 'DUPLICATE';
        applied_revision := prior.revision;
    ELSIF state <> 'ACTIVE' THEN
        outcome := state;
    ELSIF EXISTS (SELECT FROM public.account_blocks WHERE account_id=p_account AND unblocked_at IS NULL) THEN
        outcome := 'INCONSISTENT';
    ELSIF p_expected <> current_revision THEN
        outcome := 'STALE';
    ELSIF (p_action='REVOKE') = (current_revoked_at IS NOT NULL) THEN
        outcome := 'UNCHANGED';
    ELSE
        event_time := clock_timestamp();
        current_revoked_at := CASE WHEN p_action='REVOKE' THEN event_time END;
        UPDATE public.installations SET revoked_at=current_revoked_at
            WHERE account_id=p_account AND installation_id=p_installation;
        applied_revision := current_revision + 1;
        INSERT INTO public.installation_events
            (request_id,account_id,installation_id,revision,previous_revision,action,occurred_at,origin,actor,reason,db_role)
        VALUES (p_request,p_account,p_installation,applied_revision,nullif(current_revision,0),
                p_action,event_time,'ADMIN',p_actor,p_reason,current_user);
        current_revision := applied_revision;
        outcome := 'APPLIED';
    END IF;
    RETURN NEXT;
END
$transition$;
REVOKE EXECUTE ON FUNCTION public.installation_transition(uuid,uuid,text,bigint,uuid,text,text) FROM PUBLIC;
