CREATE TABLE money_integrity_bank_annotations (
    user_id uuid NOT NULL REFERENCES money_integrity_policy(user_id),
    row_id uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('LOAN_RECEIPT','SAVINGS_WITHDRAWAL','PAYROLL')),
    request_id uuid NOT NULL,
    policy_version bigint NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(user_id,row_id),
    FOREIGN KEY(user_id,row_id) REFERENCES money_statement_rows(user_id,id)
);
ALTER TABLE money_integrity_bank_annotations ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON money_integrity_bank_annotations FROM anon,authenticated;

CREATE TABLE money_integrity_membership_estimates (
    user_id uuid NOT NULL REFERENCES money_integrity_policy(user_id),
    account_id uuid NOT NULL,
    valid_from timestamptz NOT NULL,
    valid_until timestamptz NOT NULL,
    archived boolean NOT NULL,
    include_in_statistics boolean NOT NULL,
    policy_version bigint NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    undone_at timestamptz,
    PRIMARY KEY(user_id,account_id),
    FOREIGN KEY(account_id,user_id) REFERENCES money_accounts(id,user_id),
    CHECK(valid_from<valid_until)
);
ALTER TABLE money_integrity_membership_estimates ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON money_integrity_membership_estimates FROM anon,authenticated;
