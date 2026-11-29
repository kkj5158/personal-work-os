-- An overlay preserves legacy challenge, milestone, global-goal and NOTE rows.
-- Existing clients still operate on the original entities. No backfill is needed.
CREATE TABLE diet_planner_goals (
    owner_id UUID NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE,
    goal_key VARCHAR(38) NOT NULL,
    title VARCHAR(200) NOT NULL,
    start_date DATE NOT NULL,
    end_date DATE NOT NULL CHECK (end_date >= start_date),
    target_weight DOUBLE PRECISION CHECK (target_weight > 0 AND target_weight <= 1000000),
    strategy VARCHAR(6000) NOT NULL,
    color VARCHAR(7) NOT NULL CHECK (color ~ '^#[0-9a-fA-F]{6}$'),
    revision BIGINT NOT NULL CHECK (revision >= 1),
    archived BOOLEAN NOT NULL DEFAULT false,
    PRIMARY KEY (owner_id, goal_key),
    CHECK (goal_key ~ '^[ncgm]:[0-9a-f-]{36}$')
);
CREATE INDEX diet_planner_goals_dates ON diet_planner_goals (owner_id, start_date, end_date);
ALTER TABLE diet_planner_goals ENABLE ROW LEVEL SECURITY;

CREATE VIEW diet_planner_legacy_goals AS
    SELECT owner_id, 'c:' || id AS goal_key, id AS source_id, 'CHALLENGE' AS source,
        title, start_date, end_date,
        CASE WHEN target_weight > 0 AND target_weight <= 1000000 THEN target_weight END AS target_weight,
        left(concat_ws(E'\n', nullif(key_point, ''), (SELECT string_agg(note, E'\n') FROM jsonb_array_elements_text(notes) AS n(note))), 6000) AS strategy,
        color
    FROM diet_challenges
    UNION ALL
    SELECT owner_id, 'g:' || id, id, 'SHARED_GOAL',
        CASE kind WHEN 'SHORT_TERM' THEN '단기 목표' WHEN 'WEEKLY' THEN '주 목표'
            WHEN 'MONTHLY' THEN '월 목표' ELSE '최종 목표' END,
        target_date, target_date, target_weight,
        left(concat_ws(E'\n', nullif(core, ''), (SELECT string_agg(note, E'\n') FROM jsonb_array_elements_text(memo_items) AS n(note))), 6000),
        '#3676c5'
    FROM diet_global_goals
    UNION ALL
    SELECT owner_id, 'm:' || id, id, 'MILESTONE', coalesce(nullif(title, ''), '마일스톤'),
        entry_date, entry_date, value,
        left(coalesce(nullif((SELECT string_agg(note, E'\n') FROM jsonb_array_elements_text(memo_items) AS n(note)), ''), memo), 6000),
        '#9377ae'
    FROM diet_milestones;
REVOKE ALL ON diet_planner_legacy_goals FROM PUBLIC;
