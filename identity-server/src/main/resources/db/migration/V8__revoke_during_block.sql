-- One command per transaction at READ COMMITTED. No user interaction while holding locks.
CREATE OR REPLACE FUNCTION public.installation_transition(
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
    -- V5 serializes block changes on the same account. Only V5 can expire a due block.
    event_time := clock_timestamp();
    IF current_revoked_at IS DISTINCT FROM
        (CASE WHEN latest.action='REVOKE' THEN latest.occurred_at END)
        OR current_revision <> (SELECT count(*) FROM public.installation_events
            WHERE account_id=p_account AND installation_id=p_installation) THEN
        outcome := 'INCONSISTENT';
    ELSIF prior.request_id IS NOT NULL THEN
        outcome := 'DUPLICATE';
        applied_revision := prior.revision;
    ELSIF state <> 'ACTIVE' AND NOT (state = 'BLOCKED' AND p_action = 'REVOKE') THEN
        outcome := state;
    ELSIF (SELECT count(*) FROM public.account_blocks WHERE account_id=p_account AND unblocked_at IS NULL)
            <> (CASE WHEN state = 'BLOCKED' THEN 1 ELSE 0 END)
        OR (p_action = 'REVOKE' AND EXISTS (
            SELECT FROM public.account_blocks WHERE account_id=p_account
            AND ((unblocked_at IS NULL AND blocked_at > event_time) OR unblocked_at > event_time))) THEN
        outcome := 'INCONSISTENT';
    ELSIF p_expected <> current_revision THEN
        outcome := 'STALE';
    ELSIF (p_action='REVOKE') = (current_revoked_at IS NOT NULL) THEN
        outcome := 'UNCHANGED';
    ELSE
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
