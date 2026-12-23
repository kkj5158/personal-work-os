-- Owner-bound, opt-in server policy. Existing ledgers and manual command receipts are preserved.
CREATE TABLE money_integrity_policy (
    user_id uuid PRIMARY KEY REFERENCES auth.users(id),
    enabled boolean NOT NULL,
    confirm_ordinary boolean NOT NULL,
    link_transfers boolean NOT NULL,
    publish_direction boolean NOT NULL,
    from_date date NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    updated_at timestamptz NOT NULL DEFAULT now(),
    last_success_at timestamptz
);

CREATE TABLE money_integrity_work (
    user_id uuid NOT NULL REFERENCES money_integrity_policy(user_id),
    transaction_id uuid NOT NULL,
    status varchar(12) NOT NULL DEFAULT 'READY'
        CHECK (status IN ('READY','NO_CHANGE','REVIEW','APPLIED','FAILED','UNDONE')),
    due_at timestamptz NOT NULL DEFAULT now(),
    attempts integer NOT NULL DEFAULT 0,
    reason text,
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, transaction_id),
    FOREIGN KEY (transaction_id,user_id) REFERENCES money_transactions(id,user_id)
);
CREATE INDEX money_integrity_work_due ON money_integrity_work(user_id,due_at,transaction_id) WHERE status='READY';

CREATE TABLE money_integrity_run (
    user_id uuid NOT NULL REFERENCES money_integrity_policy(user_id),
    id uuid NOT NULL,
    policy_version bigint NOT NULL,
    trigger text NOT NULL,
    started_at timestamptz NOT NULL DEFAULT now(),
    completed_at timestamptz,
    scanned integer NOT NULL DEFAULT 0,
    applied integer NOT NULL DEFAULT 0,
    review integer NOT NULL DEFAULT 0,
    failed integer NOT NULL DEFAULT 0,
    confirmed_amount numeric(19,2) NOT NULL DEFAULT 0,
    cash_delta numeric(19,2) NOT NULL DEFAULT 0,
    PRIMARY KEY(user_id,id)
);
CREATE INDEX money_integrity_recent_runs ON money_integrity_run(user_id,started_at DESC,id);

CREATE TABLE money_integrity_change (
    user_id uuid NOT NULL,
    id uuid NOT NULL,
    run_id uuid NOT NULL,
    transaction_id uuid NOT NULL,
    related_transaction_id uuid,
    action varchar(24) NOT NULL CHECK (action IN ('OBSERVE','CONFIRM','LINK')),
    proof_ref uuid NOT NULL,
    proof_fingerprint varchar(64) NOT NULL,
    before_value jsonb NOT NULL,
    after_value jsonb NOT NULL,
    undone_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY(user_id,id),
    FOREIGN KEY(user_id,run_id) REFERENCES money_integrity_run(user_id,id),
    FOREIGN KEY(transaction_id,user_id) REFERENCES money_transactions(id,user_id)
);
CREATE INDEX money_integrity_change_run ON money_integrity_change(user_id,run_id);
CREATE INDEX money_integrity_retired_proof ON money_integrity_change(user_id,transaction_id,proof_fingerprint)
    WHERE undone_at IS NOT NULL;

-- Enqueue with the cash fact or its evidence. A transaction rollback also rolls back its work.
CREATE FUNCTION money_integrity_enqueue() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE target_id uuid;
BEGIN
    IF TG_TABLE_NAME='money_transactions' THEN
        target_id := NEW.id;
    ELSE
        target_id := NEW.transaction_id;
    END IF;
    INSERT INTO money_integrity_work(user_id, transaction_id)
    SELECT p.user_id, t.id
    FROM money_integrity_policy p JOIN money_transactions t ON t.user_id=p.user_id AND t.id=target_id
    WHERE p.user_id=NEW.user_id AND t.meaning_state='UNRESOLVED'
        AND NOT t.excluded AND t.merged_into IS NULL
        AND t.occurred_at >= (p.from_date::timestamp AT TIME ZONE 'Asia/Seoul')
    ON CONFLICT(user_id,transaction_id) DO UPDATE SET status='READY', due_at=now(),
        attempts=0, reason=NULL, updated_at=now();
    RETURN NEW;
END $$;

CREATE TRIGGER money_integrity_fact AFTER INSERT OR UPDATE OF version,meaning_state ON money_transactions
FOR EACH ROW EXECUTE FUNCTION money_integrity_enqueue();
CREATE TRIGGER money_integrity_raw_link AFTER INSERT OR UPDATE OF transaction_id,parse_attempt_id ON money_transaction_sources
FOR EACH ROW EXECUTE FUNCTION money_integrity_enqueue();
CREATE TRIGGER money_integrity_bank_link AFTER INSERT OR UPDATE OF transaction_id ON money_statement_effects
FOR EACH ROW EXECUTE FUNCTION money_integrity_enqueue();

ALTER TABLE money_integrity_policy ENABLE ROW LEVEL SECURITY;
ALTER TABLE money_integrity_work ENABLE ROW LEVEL SECURITY;
ALTER TABLE money_integrity_run ENABLE ROW LEVEL SECURITY;
ALTER TABLE money_integrity_change ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON money_integrity_policy,money_integrity_work,money_integrity_run,money_integrity_change FROM anon,authenticated;
