-- Run manually inside one owner-verified transaction with SET LOCAL values.
-- No API, startup task or migration invokes this file. Lock first; re-read before commit.
-- Inspect the boundary and remaining counts before committing. Keep new delivery paused.
DO $cutover$
DECLARE
    target uuid := current_setting('wq.owner')::uuid;
    expected jsonb := current_setting('wq.counts')::jsonb;
    expected_revision bigint := current_setting('wq.revision')::bigint;
    seen jsonb;
    removed_count integer;
    boundary_at timestamptz;
BEGIN
    IF current_database() IS DISTINCT FROM current_setting('wq.database')
       OR current_schema() IS DISTINCT FROM current_setting('wq.schema')
       OR current_setting('wq.mode') IS DISTINCT FROM 'verified-cutover-v2' THEN
        RAISE EXCEPTION 'Unverified queue boundary';
    END IF;
    PERFORM 1 FROM attention_queues WHERE user_id=target FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Missing owner queue'; END IF;
    IF EXISTS (SELECT 1 FROM attention_cutovers WHERE user_id=target) THEN RETURN; END IF;
    IF (SELECT revision FROM attention_queues WHERE user_id=target) IS DISTINCT FROM expected_revision
        OR EXISTS (SELECT 1 FROM attention_goal_events WHERE user_id=target) THEN
        RAISE EXCEPTION 'Queue changed or new generation already started';
    END IF;
    SELECT jsonb_build_object('OPEN',count(*) FILTER(WHERE status='OPEN'),
        'DISMISSED',count(*) FILTER(WHERE status='DISMISSED'),
        'COMPLETED',count(*) FILTER(WHERE status='COMPLETED'))
        INTO seen FROM attention_items WHERE user_id=target;
    IF seen IS DISTINCT FROM expected THEN RAISE EXCEPTION 'Counts changed'; END IF;
    boundary_at := clock_timestamp();
    INSERT INTO attention_retired_keys(user_id,fingerprint)
        SELECT user_id,'source:'||source_key FROM attention_items WHERE user_id=target
        UNION SELECT user_id,'operation:'||operation_id FROM attention_operations WHERE user_id=target
        UNION SELECT user_id,'request:'||request_id FROM attention_management_operations WHERE user_id=target;
    DELETE FROM attention_content_verifications v USING attention_content_targets t
        WHERE t.user_id=target AND v.item_id=t.item_id;
    DELETE FROM attention_content_heads h USING attention_content_targets t
        WHERE t.user_id=target AND h.item_id=t.item_id;
    DELETE FROM attention_content_reports WHERE user_id=target;
    DELETE FROM attention_content_targets WHERE user_id=target;
    DELETE FROM attention_hidden_states WHERE user_id=target;
    DELETE FROM attention_management_previews WHERE user_id=target;
    DELETE FROM attention_management_operations WHERE user_id=target;
    DELETE FROM attention_operations WHERE user_id=target;
    DELETE FROM attention_items WHERE user_id=target;
    GET DIAGNOSTICS removed_count = ROW_COUNT;
    IF removed_count <> (SELECT sum(value::integer) FROM jsonb_each_text(expected))
       OR EXISTS (SELECT 1 FROM attention_items WHERE user_id=target) THEN
        RAISE EXCEPTION 'Queue boundary mismatch';
    END IF;
    INSERT INTO attention_cutovers VALUES(target,boundary_at,removed_count);
    UPDATE attention_queues SET revision=revision+1 WHERE user_id=target;
END
$cutover$;
