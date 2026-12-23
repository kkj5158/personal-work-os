ALTER TABLE money_integrity_policy ADD COLUMN estimate boolean NOT NULL DEFAULT false;

ALTER TABLE money_integrity_change DROP CONSTRAINT money_integrity_change_action_check;
ALTER TABLE money_integrity_change ADD CHECK (action IN
    ('OBSERVE','CONFIRM','LINK','ESTIMATE','CATEGORY','REFUND_LINK','REFUND_ESTIMATE','RELATION_ESTIMATE','CASH_PAIR'));

CREATE INDEX money_integrity_estimate_audit ON money_meaning_audit(user_id,subject_id,created_at DESC)
    WHERE action IN ('INTEGRITY_ESTIMATE','INTEGRITY_CATEGORY_ESTIMATE','INTEGRITY_REFUND_ESTIMATE',
                     'INTEGRITY_RELATION_ESTIMATE','INTEGRITY_CASH_PAIR','INTEGRITY_UNDO');

CREATE TABLE money_integrity_tracking_estimates (
    user_id uuid NOT NULL REFERENCES money_integrity_policy(user_id),
    account_id uuid NOT NULL,
    kind varchar(16) NOT NULL CHECK(kind IN ('INCOME','EXPENSE','SAVINGS','INSTALLMENT')),
    valid_from timestamptz NOT NULL,
    valid_until timestamptz NOT NULL,
    selected boolean NOT NULL,
    basis_version bigint NOT NULL,
    policy_version bigint NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    undone_at timestamptz,
    PRIMARY KEY(user_id,account_id,kind),
    FOREIGN KEY(account_id,user_id) REFERENCES money_accounts(id,user_id),
    CHECK(valid_from<valid_until)
);
ALTER TABLE money_integrity_tracking_estimates ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON money_integrity_tracking_estimates FROM anon,authenticated;

CREATE OR REPLACE FUNCTION money_integrity_enqueue() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE target_id uuid;
BEGIN
    IF TG_TABLE_NAME='money_transactions' THEN target_id := NEW.id;
    ELSE target_id := NEW.transaction_id;
    END IF;
    INSERT INTO money_integrity_work(user_id, transaction_id)
    SELECT p.user_id, t.id
    FROM money_integrity_policy p JOIN money_transactions t ON t.user_id=p.user_id AND t.id=target_id
    WHERE p.user_id=NEW.user_id AND NOT t.excluded AND t.merged_into IS NULL
      AND t.occurred_at >= (p.from_date::timestamp AT TIME ZONE 'Asia/Seoul')
      AND (t.meaning_state='UNRESOLVED' OR p.estimate AND t.meaning_state='CONFIRMED'
           AND (t.type IN ('INCOME','EXPENSE') AND t.category_id IS NULL OR t.type='REFUND' AND t.refund_of IS NULL))
    ON CONFLICT(user_id,transaction_id) DO UPDATE SET status='READY', due_at=now(),
        attempts=0, reason=NULL, updated_at=now();
    RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION money_tracked_at(owner_id uuid, account uuid, tracking_kind text, at_time timestamptz)
RETURNS boolean LANGUAGE sql STABLE AS $$
 SELECT coalesce(
   (SELECT c.selected FROM money_tracking_interval_corrections c WHERE c.user_id=owner_id AND c.account_id=account
    AND c.kind=tracking_kind AND c.valid_from<=at_time AND at_time<c.valid_until ORDER BY c.version DESC LIMIT 1),
   (SELECT account=ANY(s.accounts) FROM money_tracking_selections s WHERE s.user_id=owner_id
    AND s.kind=tracking_kind AND s.effective_at<=at_time ORDER BY s.effective_at DESC,s.version DESC LIMIT 1),
   (SELECT e.selected FROM money_integrity_tracking_estimates e WHERE e.user_id=owner_id AND e.account_id=account
    AND e.kind=tracking_kind AND e.undone_at IS NULL AND e.valid_from<=at_time AND at_time<e.valid_until))
$$;
