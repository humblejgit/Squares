-- Preparation only. No backfill, removal command or change to the v1 view.
CREATE TABLE public.account_removals (
    request_id uuid PRIMARY KEY,
    account_id uuid NOT NULL UNIQUE REFERENCES public.accounts,
    phase text NOT NULL DEFAULT 'REQUESTED'
        CHECK (phase IN ('REQUESTED', 'PROCESSING', 'RETRYABLE', 'COMPLETED')),
    requested_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    changed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    completion_receipt uuid UNIQUE,
    CHECK ((phase = 'COMPLETED') = (completion_receipt IS NOT NULL))
);

ALTER TABLE public.player_identities ADD CONSTRAINT removal_player_owner UNIQUE (player_id, account_id);

CREATE TABLE public.removal_aliases (
    player_id uuid PRIMARY KEY REFERENCES public.players,
    account_id uuid NOT NULL REFERENCES public.account_removals (account_id),
    FOREIGN KEY (player_id, account_id) REFERENCES public.player_identities (player_id, account_id),
    public_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    public_handle varchar(24) NOT NULL UNIQUE
        DEFAULT 'anon-' || left(replace(gen_random_uuid()::text, '-', ''), 19)
        CHECK (public_handle ~ '^anon-[0-9a-f]{19}$')
);

-- Keyed externally. All writers must check every retained key version before rollout.
CREATE TABLE public.reserved_handles (
    key_version integer NOT NULL CHECK (key_version > 0),
    handle_mac bytea NOT NULL CHECK (octet_length(handle_mac) = 32),
    PRIMARY KEY (key_version, handle_mac)
);

CREATE FUNCTION public.reject_removal_mutation() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    RAISE EXCEPTION 'Immutable removal record' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER keep_removal BEFORE DELETE OR TRUNCATE ON public.account_removals
    FOR EACH STATEMENT EXECUTE FUNCTION public.reject_removal_mutation();
CREATE TRIGGER keep_alias BEFORE UPDATE OR DELETE OR TRUNCATE ON public.removal_aliases
    FOR EACH STATEMENT EXECUTE FUNCTION public.reject_removal_mutation();
CREATE TRIGGER keep_reservation BEFORE UPDATE OR DELETE OR TRUNCATE ON public.reserved_handles
    FOR EACH STATEMENT EXECUTE FUNCTION public.reject_removal_mutation();

CREATE FUNCTION public.check_removal_phase() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.phase IS DISTINCT FROM 'REQUESTED' THEN
            RAISE EXCEPTION 'Expected a new request' USING ERRCODE = '23514';
        END IF;
        NEW.requested_at := clock_timestamp();
        NEW.changed_at := NEW.requested_at;
        RETURN NEW;
    END IF;

    IF (NEW.request_id, NEW.account_id, NEW.requested_at) IS DISTINCT FROM
       (OLD.request_id, OLD.account_id, OLD.requested_at)
       OR NOT ((OLD.phase IN ('REQUESTED', 'RETRYABLE') AND NEW.phase = 'PROCESSING')
            OR (OLD.phase = 'PROCESSING' AND NEW.phase IN ('RETRYABLE', 'COMPLETED'))) THEN
        RAISE EXCEPTION 'Invalid removal transition' USING ERRCODE = '23514';
    END IF;
    IF NEW.phase = 'COMPLETED' THEN
        PERFORM FROM public.accounts WHERE account_id = NEW.account_id AND status = 'DELETED' FOR UPDATE;
        IF NOT FOUND OR EXISTS (
            SELECT FROM public.player_identities i JOIN public.players p USING (player_id)
            LEFT JOIN public.removal_aliases a USING (player_id)
            WHERE i.account_id = NEW.account_id AND a.public_id IS NULL
        ) THEN
            RAISE EXCEPTION 'Removal prerequisites missing' USING ERRCODE = '23514';
        END IF;
    END IF;
    NEW.changed_at := greatest(OLD.changed_at, clock_timestamp());
    RETURN NEW;
END;
$$;

CREATE TRIGGER removal_phase BEFORE INSERT OR UPDATE ON public.account_removals
    FOR EACH ROW EXECUTE FUNCTION public.check_removal_phase();

-- One identity per command at READ COMMITTED, as for installation_transition.
-- Separate volatile queries after each lock see a concurrent winner's commit.
-- The two-int namespaces do not share the game's bigint or V7's request locks.
CREATE FUNCTION public.guard_alias_namespace() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF TG_TABLE_NAME = 'removal_aliases' THEN
        PERFORM FROM public.accounts WHERE account_id = NEW.account_id AND status = 'DELETED' FOR UPDATE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Expected a deleted account' USING ERRCODE = '23514';
        END IF;
        PERFORM FROM public.account_removals
            WHERE account_id = NEW.account_id AND phase = 'PROCESSING' FOR UPDATE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Expected a processing request' USING ERRCODE = '23514';
        END IF;
        PERFORM pg_advisory_xact_lock(91, hashtext(NEW.public_id::text));
        PERFORM pg_advisory_xact_lock(92, hashtext(NEW.public_handle));
        IF EXISTS (SELECT FROM public.player_identities WHERE player_id = NEW.public_id)
            OR EXISTS (SELECT FROM public.players WHERE normalized_handle = NEW.public_handle) THEN
            RAISE EXCEPTION 'Public identity unavailable' USING ERRCODE = '23505';
        END IF;
    ELSIF TG_TABLE_NAME = 'player_identities' THEN
        PERFORM pg_advisory_xact_lock(91, hashtext(NEW.player_id::text));
        IF EXISTS (SELECT FROM public.removal_aliases WHERE public_id = NEW.player_id) THEN
            RAISE EXCEPTION 'Public ID unavailable' USING ERRCODE = '23505';
        END IF;
    ELSE
        PERFORM pg_advisory_xact_lock(92, hashtext(NEW.normalized_handle));
        IF EXISTS (SELECT FROM public.removal_aliases WHERE public_handle = NEW.normalized_handle) THEN
            RAISE EXCEPTION 'Public handle unavailable' USING ERRCODE = '23505';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER check_new_alias BEFORE INSERT ON public.removal_aliases
    FOR EACH ROW EXECUTE FUNCTION public.guard_alias_namespace();
CREATE TRIGGER check_player_id BEFORE INSERT OR UPDATE OF player_id ON public.player_identities
    FOR EACH ROW EXECUTE FUNCTION public.guard_alias_namespace();
CREATE TRIGGER check_player_handle BEFORE INSERT OR UPDATE OF normalized_handle ON public.players
    FOR EACH ROW EXECUTE FUNCTION public.guard_alias_namespace();

REVOKE ALL ON public.account_removals, public.removal_aliases, public.reserved_handles FROM PUBLIC;
REVOKE EXECUTE ON FUNCTION public.guard_alias_namespace(), public.check_removal_phase(),
    public.reject_removal_mutation() FROM PUBLIC;

-- V3 alone defines eligibility and aggregates. Withhold an unresolved deleted
-- profile rather than falling back to its original fields. Never expose the join key.
CREATE VIEW public.casual_public_standings AS
WITH visible AS (
    SELECT CASE WHEN a.public_id IS NULL THEN l.player_id ELSE a.public_id END AS player_id,
           CASE WHEN a.public_id IS NULL THEN l.handle ELSE a.public_handle END AS handle,
           CASE WHEN a.public_id IS NULL THEN l.display_name ELSE a.public_handle END AS display_name,
           CASE WHEN a.public_id IS NULL THEN l.revision ELSE 1::bigint END AS revision,
           CASE WHEN a.public_id IS NULL THEN l.created_at ELSE timestamptz '2000-01-01 00:00:00Z' END AS created_at,
           l.games, l.wins, l.draws, l.losses, l.total_score
    FROM public.casual_leaderboard l
    JOIN public.player_identities i USING (player_id)
    JOIN public.accounts u USING (account_id)
    LEFT JOIN public.removal_aliases a USING (player_id, account_id)
    WHERE u.status <> 'DELETED' OR a.public_id IS NOT NULL
), positions AS (
    SELECT row_number() OVER (ORDER BY total_score DESC, wins DESC, games DESC, lower(handle), player_id) AS row_no,
           rank() OVER performance AS rank_from,
           count(*) OVER (PARTITION BY total_score, wins, games) AS group_size,
           visible.*
    FROM visible
    WINDOW performance AS (ORDER BY total_score DESC, wins DESC, games DESC)
)
SELECT row_no, rank_from, rank_from + (group_size - 1) AS rank_to,
       player_id, handle, display_name, revision, created_at, games, wins, draws, losses, total_score
FROM positions;
