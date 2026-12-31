-- Stop all old writers before migration. One baseline per known UUID, not a submission count.
-- Include orphaned identifiers conservatively without repairing or certifying their contents.
-- UNION scans the four sources and may need temporary space for deduplication.
CREATE TABLE public.game_history_revisions (
    game_id uuid PRIMARY KEY,
    revision bigint NOT NULL CHECK (revision > 0)
);

INSERT INTO public.game_history_revisions (game_id, revision)
SELECT game_id, 1 FROM (
    SELECT game_id FROM public.games
    UNION SELECT game_id FROM public.game_submissions
    UNION SELECT game_id FROM public.game_players
    UNION SELECT game_id FROM public.unscored_game_submissions
) AS history;

COMMENT ON TABLE public.game_history_revisions IS
    'Source generation under the game lock. A match does not establish completeness or integrity.';
