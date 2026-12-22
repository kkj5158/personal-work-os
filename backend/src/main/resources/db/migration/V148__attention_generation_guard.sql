-- Once an owner switches, legacy senders cannot resurrect delayed cards,
-- including after an application rollback. Unswitched owners keep their current contract.
CREATE FUNCTION attention_generation_guard() RETURNS trigger LANGUAGE plpgsql AS $guard$
DECLARE
    cutoff timestamptz;
BEGIN
    SELECT boundary INTO cutoff FROM attention_cutovers WHERE user_id=NEW.user_id;
    IF NOT FOUND THEN RETURN NEW; END IF;
    IF TG_TABLE_NAME='attention_items' THEN
        IF EXISTS (SELECT 1 FROM attention_retired_keys WHERE user_id=NEW.user_id AND fingerprint='source:'||NEW.source_key)
           OR (NEW.source::jsonb->>'kind' IN ('CHATGPT','CODEX_DESKTOP','CODEX_WEB') AND
              (NEW.generation NOT LIKE 'goal-%' OR coalesce((NEW.source::jsonb->>'authoredAt')::timestamptz,'-infinity') <= cutoff))
        THEN RAISE EXCEPTION 'RETIRED_QUEUE_INPUT'; END IF;
    ELSIF TG_TABLE_NAME='attention_operations' THEN
        IF EXISTS (SELECT 1 FROM attention_retired_keys WHERE user_id=NEW.user_id AND fingerprint='operation:'||NEW.operation_id)
        THEN RAISE EXCEPTION 'RETIRED_QUEUE_OPERATION'; END IF;
    ELSE
        IF EXISTS (SELECT 1 FROM attention_retired_keys WHERE user_id=NEW.user_id AND fingerprint='request:'||NEW.request_id)
        THEN RAISE EXCEPTION 'RETIRED_QUEUE_REQUEST'; END IF;
    END IF;
    RETURN NEW;
END
$guard$;
CREATE TRIGGER attention_guard_item BEFORE INSERT ON attention_items FOR EACH ROW EXECUTE FUNCTION attention_generation_guard();
CREATE TRIGGER attention_guard_op BEFORE INSERT ON attention_operations FOR EACH ROW EXECUTE FUNCTION attention_generation_guard();
CREATE TRIGGER attention_guard_command BEFORE INSERT ON attention_management_operations FOR EACH ROW EXECUTE FUNCTION attention_generation_guard();
