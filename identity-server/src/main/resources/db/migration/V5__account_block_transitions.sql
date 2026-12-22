-- The caller owns the transaction. All paths lock the account before its open period.
CREATE FUNCTION public.account_block_transition(
    p_action text, p_account uuid, p_block uuid, p_actor text, p_reason text, p_seconds bigint
) RETURNS text LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, public, pg_temp
SET timezone = 'UTC'
AS $transition$
DECLARE
    state text;
    current_block public.account_blocks%ROWTYPE;
    at_time timestamptz;
    duration interval;
    due boolean;
BEGIN
    IF p_action IS NULL OR p_action NOT IN ('block','unblock','expire') OR p_account IS NULL
       OR (p_action <> 'expire' AND (p_block IS NULL OR p_actor IS NULL OR p_reason IS NULL
           OR length(p_actor) > 100 OR length(p_reason) > 500
           OR p_actor !~ '[^[:space:]]' OR p_reason !~ '[^[:space:]]'))
       OR (p_seconds IS NOT NULL AND (p_action <> 'block' OR p_seconds NOT BETWEEN 1 AND 2147483647))
       OR (p_action = 'expire' AND (p_block IS NOT NULL OR p_actor IS NOT NULL OR p_reason IS NOT NULL)) THEN
        RAISE EXCEPTION 'Invalid account transition parameters' USING ERRCODE = '22023';
    END IF;
    duration := make_interval(secs => p_seconds::double precision);

    SELECT status INTO state FROM public.accounts WHERE account_id = p_account FOR UPDATE;
    IF NOT FOUND THEN RETURN 'MISSING'; END IF;
    SELECT * INTO current_block FROM public.account_blocks
        WHERE account_id = p_account AND unblocked_at IS NULL FOR UPDATE;
    at_time := clock_timestamp();
    IF state = 'DELETED' THEN
        IF current_block.block_id IS NOT NULL THEN
            RAISE WARNING 'Deleted account has an open block';
        END IF;
        RETURN 'DELETED';
    END IF;
    IF state NOT IN ('BLOCKED','ACTIVE')
       OR (state = 'BLOCKED') <> (current_block.block_id IS NOT NULL)
       OR current_block.blocked_at > at_time
       -- V4 requires closed periods to end after their start. This also catches
       -- future starts and future audit times hidden by an earlier scheduled end.
       OR EXISTS (SELECT FROM public.account_blocks
                  WHERE account_id = p_account AND unblocked_at > at_time) THEN
        RETURN 'INCONSISTENT';
    END IF;

    -- A stale command cannot even expire a different block.
    IF p_action = 'unblock' AND current_block.block_id IS DISTINCT FROM p_block THEN
        RETURN 'STALE';
    END IF;
    IF p_action = 'block' AND EXISTS (SELECT FROM public.account_blocks WHERE block_id = p_block) THEN
        IF current_block.block_id = p_block AND current_block.blocked_by = p_actor
           AND current_block.reason = p_reason AND current_block.origin = 'ADMIN'
           AND current_block.scheduled_end_at IS NOT DISTINCT FROM current_block.blocked_at + duration THEN
            RETURN 'UNCHANGED';
        END IF;
        RETURN 'STALE';
    END IF;

    IF state = 'BLOCKED' THEN
        due := current_block.scheduled_end_at IS NOT NULL AND current_block.scheduled_end_at <= at_time;
        IF NOT due AND p_action <> 'unblock' THEN RETURN 'BLOCKED'; END IF;
        IF at_time <= current_block.blocked_at THEN RETURN 'INCONSISTENT'; END IF;
        UPDATE public.account_blocks SET unblocked_at = at_time,
            unblocked_by = CASE WHEN due THEN 'system:expiry' ELSE p_actor END,
            unblock_reason = CASE WHEN due THEN 'Scheduled end reached' ELSE p_reason END
        WHERE block_id = current_block.block_id AND unblocked_at IS NULL;
        IF p_action <> 'block' THEN
            UPDATE public.accounts SET status = 'ACTIVE', updated_at = at_time WHERE account_id = p_account;
            RETURN CASE WHEN due THEN 'EXPIRED' ELSE 'UNBLOCKED' END;
        END IF;
    END IF;
    IF p_action <> 'block' THEN RETURN 'ACTIVE'; END IF;

    INSERT INTO public.account_blocks(block_id,account_id,blocked_at,scheduled_end_at,reason,blocked_by,origin)
    VALUES (p_block,p_account,at_time,at_time + duration,p_reason,p_actor,'ADMIN');
    UPDATE public.accounts SET status = 'BLOCKED', updated_at = at_time WHERE account_id = p_account;
    RETURN 'CREATED';
END
$transition$;

CREATE FUNCTION public.block_account(uuid,uuid,text,text,bigint DEFAULT NULL)
RETURNS text LANGUAGE sql SECURITY INVOKER
AS $$ SELECT public.account_block_transition('block',$1,$2,$3,$4,$5) $$;

CREATE FUNCTION public.unblock_account(uuid,uuid,text,text)
RETURNS text LANGUAGE sql SECURITY INVOKER
AS $$ SELECT public.account_block_transition('unblock',$1,$2,$3,$4,NULL) $$;

CREATE FUNCTION public.expire_account(uuid)
RETURNS text LANGUAGE sql SECURITY INVOKER
AS $$ SELECT public.account_block_transition('expire',$1,NULL,NULL,NULL,NULL) $$;

REVOKE EXECUTE ON FUNCTION public.account_block_transition(text,uuid,uuid,text,text,bigint),
    public.block_account(uuid,uuid,text,text,bigint), public.unblock_account(uuid,uuid,text,text),
    public.expire_account(uuid) FROM PUBLIC;

CREATE INDEX account_blocks_due ON public.account_blocks (scheduled_end_at, account_id)
    WHERE unblocked_at IS NULL AND scheduled_end_at IS NOT NULL;

CREATE INDEX account_blocks_closed_at ON public.account_blocks (account_id, unblocked_at)
    WHERE unblocked_at IS NOT NULL;
