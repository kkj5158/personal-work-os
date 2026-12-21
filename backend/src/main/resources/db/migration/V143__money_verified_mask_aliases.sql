-- Keep only a reference to the immutable parse. Do not combine partially
-- visible account numbers into a new identifier or copy notification text.
CREATE TABLE money_account_mask_aliases (
    id uuid PRIMARY KEY,
    user_id uuid NOT NULL,
    account_id uuid NOT NULL,
    parse_attempt_id uuid NOT NULL,
    raw_event_id uuid NOT NULL,
    verified_at timestamptz NOT NULL DEFAULT now(),
    revoked_at timestamptz,
    FOREIGN KEY (account_id,user_id) REFERENCES money_accounts(id,user_id) ON DELETE CASCADE,
    FOREIGN KEY (parse_attempt_id,raw_event_id,user_id)
        REFERENCES money_parse_attempts(id,raw_event_id,user_id)
);
CREATE UNIQUE INDEX money_mask_alias_active_attempt
    ON money_account_mask_aliases(user_id,parse_attempt_id) WHERE revoked_at IS NULL;
CREATE INDEX money_mask_alias_account
    ON money_account_mask_aliases(user_id,account_id) WHERE revoked_at IS NULL;
ALTER TABLE money_account_mask_aliases ENABLE ROW LEVEL SECURITY;
