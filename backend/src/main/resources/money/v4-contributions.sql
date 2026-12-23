WITH facts AS MATERIALIZED (
    SELECT t.id, t.currency, CASE WHEN t.type='REFUND' THEN -t.amount ELSE t.amount END AS amount, t.occurred_at, t.version,
           t.type AS source_type, CASE WHEN :previewAdmission THEN 'CONFIRMED' ELSE t.meaning_state END AS meaning_state, t.from_account_id, t.to_account_id,
           t.title, t.memo, t.counterparty_text, t.occurrence_precision, src.display_name AS from_name, dest.display_name AS to_name,
           t.loan_id, t.principal, t.interest, t.fee, t.refund_of,
           original.from_account_id AS refund_tracking_account,
           CASE WHEN original.id IS NOT NULL THEN
                CASE WHEN jsonb_exists(ob.overrides, 'categoryId') THEN (ob.overrides->>'categoryId')::uuid
                     ELSE coalesce((op.defaults->>'categoryId')::uuid,original.category_id) END
                WHEN jsonb_exists(b.overrides, 'categoryId') THEN (b.overrides->>'categoryId')::uuid
                ELSE coalesce((rp.defaults->>'categoryId')::uuid, t.category_id) END AS assigned_category,
           (:previewAdmission OR EXISTS (SELECT 1 FROM money_meaning_audit a WHERE a.user_id=t.user_id AND a.subject_id=t.id
                   AND a.action IN ('FINANCIAL_ENGINE_AUTO_CONFIRM','FINANCIAL_ENGINE_OWNER_CONFIRM')
                   AND a.next_value->>'type'='INCOME')) AS admitted_income,
           t.observed_direction, d.declared_type, d.relation_status, d.semantic_category_id,
           (d.transaction_id IS NULL AND EXISTS (SELECT 1 FROM money_meaning_audit a
               WHERE a.user_id=t.user_id AND a.subject_id=t.id AND a.action='INTEGRITY_ESTIMATE'
                 AND a.next_value->>'type'=t.type
                 AND NOT EXISTS(SELECT 1 FROM money_meaning_audit u WHERE u.user_id=a.user_id AND u.subject_id=a.subject_id
                   AND u.action='INTEGRITY_UNDO' AND u.next_value->>'changeId'=a.next_value->>'changeId'))) AS estimated_type,
           (t.type='REFUND' AND t.refund_of IS NULL AND EXISTS (SELECT 1 FROM money_meaning_audit a
               WHERE a.user_id=t.user_id AND a.subject_id=t.id AND a.action='INTEGRITY_REFUND_ESTIMATE'
                 AND NOT EXISTS(SELECT 1 FROM money_meaning_audit u WHERE u.user_id=a.user_id AND u.subject_id=a.subject_id
                   AND u.action='INTEGRITY_UNDO' AND u.next_value->>'changeId'=a.next_value->>'changeId'))) AS estimated_refund,
           EXISTS (SELECT 1 FROM money_meaning_audit a
               WHERE a.user_id=t.user_id AND a.subject_id=t.id AND a.action='INTEGRITY_CATEGORY_ESTIMATE'
                 AND a.next_value->>'version'=t.version::text) AS estimated_category,
           (EXISTS (SELECT 1 FROM money_meaning_audit a WHERE a.user_id=t.user_id AND a.subject_id=t.id
                AND a.action='INTEGRITY_RELATION_ESTIMATE' AND a.next_value->>'reason'=d.declared_type
                AND NOT EXISTS(SELECT 1 FROM money_meaning_audit u WHERE u.user_id=a.user_id AND u.subject_id=a.subject_id
                  AND u.action='INTEGRITY_UNDO' AND u.next_value->>'changeId'=a.next_value->>'changeId'))) AS estimated_relation,
           EXISTS(SELECT 1 FROM money_meaning_audit a
               JOIN money_transactions peer ON peer.user_id=a.user_id AND peer.id=(a.next_value->>'peerId')::uuid
               WHERE a.user_id=t.user_id AND a.subject_id=t.id AND a.action='INTEGRITY_CASH_PAIR'
                 AND a.next_value->>'version'=t.version::text AND a.next_value->>'peerVersion'=peer.version::text
                 AND NOT peer.excluded AND peer.merged_into IS NULL) AS cash_pair,
           fh.fund_group AS from_group, th.fund_group AS to_group,
           money_tracked_at(t.user_id,t.to_account_id,'INCOME',t.occurred_at) AS income_tracked,
           money_tracked_at(t.user_id,t.from_account_id,'EXPENSE',t.occurred_at) AS expense_tracked,
           money_tracked_at(t.user_id,t.to_account_id,'EXPENSE',t.occurred_at) AS refund_account_tracked,
           NOT EXISTS (SELECT 1 FROM money_tracking_selections s WHERE s.user_id=t.user_id
                        AND s.kind='INCOME' AND s.effective_at<=t.occurred_at)
             AND NOT EXISTS (SELECT 1 FROM money_tracking_interval_corrections c WHERE c.user_id=t.user_id
                        AND c.account_id=t.to_account_id AND c.kind='INCOME'
                        AND c.valid_from<=t.occurred_at AND t.occurred_at<c.valid_until) AS missing_income_history,
           NOT EXISTS (SELECT 1 FROM money_tracking_selections s WHERE s.user_id=t.user_id
                        AND s.kind='EXPENSE' AND s.effective_at<=t.occurred_at)
             AND NOT EXISTS (SELECT 1 FROM money_tracking_interval_corrections c WHERE c.user_id=t.user_id
                        AND c.account_id=t.from_account_id AND c.kind='EXPENSE'
                        AND c.valid_from<=t.occurred_at AND t.occurred_at<c.valid_until) AS missing_expense_history,
           NOT EXISTS (SELECT 1 FROM money_tracking_selections s WHERE s.user_id=t.user_id
                        AND s.kind='EXPENSE' AND s.effective_at<=original.occurred_at)
             AND NOT EXISTS (SELECT 1 FROM money_tracking_interval_corrections c WHERE c.user_id=t.user_id
                        AND c.account_id=original.from_account_id AND c.kind='EXPENSE'
                        AND c.valid_from<=original.occurred_at AND original.occurred_at<c.valid_until) AS missing_original_history,
           money_tracked_at(t.user_id,original.from_account_id,'EXPENSE',original.occurred_at)
             AND NOT coalesce((ob.overrides->>'excluded')::boolean,false) AS original_tracked,
           coalesce(src.include_in_statistics,true) AND coalesce(dest.include_in_statistics,true) AS statistics_accounts
    FROM money_transactions t
    LEFT JOIN money_transactions original ON t.type='REFUND' AND original.user_id=t.user_id AND original.id=t.refund_of
      AND original.type='EXPENSE' AND original.meaning_state='CONFIRMED' AND original.currency=t.currency
      AND original.occurred_at<=t.occurred_at AND original.merged_into IS NULL AND NOT original.excluded
    LEFT JOIN money_bookkeeping_overrides ob ON ob.user_id=t.user_id AND ob.transaction_id=original.id AND ob.slot=0
    LEFT JOIN money_rule_projections op ON op.user_id=t.user_id AND op.transaction_id=original.id
    LEFT JOIN money_accounts src ON src.user_id=t.user_id AND src.id=t.from_account_id
    LEFT JOIN money_accounts dest ON dest.user_id=t.user_id AND dest.id=t.to_account_id
    LEFT JOIN money_bookkeeping_overrides b ON b.user_id=t.user_id AND b.transaction_id=t.id AND b.slot=0
    LEFT JOIN money_rule_projections rp ON rp.user_id=t.user_id AND rp.transaction_id=t.id
    LEFT JOIN money_read_financial_decisions d ON d.user_id=t.user_id AND d.transaction_id=t.id
    LEFT JOIN LATERAL (SELECT h.fund_group FROM money_account_fund_group_history h
        WHERE h.user_id=t.user_id AND h.account_id=t.from_account_id AND h.effective_at<=t.occurred_at
        ORDER BY h.effective_at DESC LIMIT 1) fh ON t.type='TRANSFER'
    LEFT JOIN LATERAL (SELECT h.fund_group FROM money_account_fund_group_history h
        WHERE h.user_id=t.user_id AND h.account_id=t.to_account_id AND h.effective_at<=t.occurred_at
        ORDER BY h.effective_at DESC LIMIT 1) th ON t.type='TRANSFER'
    WHERE t.user_id=:owner AND t.occurred_at>=:start AND t.occurred_at<:end
      AND t.currency=:currency AND t.merged_into IS NULL AND NOT t.excluded
      AND NOT coalesce((b.overrides->>'excluded')::boolean,false)
      AND t.type NOT IN ('INITIAL_BALANCE','BALANCE_ADJUSTMENT')
), classified AS (
    SELECT f.*, coalesce(cp.basis, pp.basis) AS income_basis,
           CASE WHEN f.declared_type='LOAN_RECEIPT' THEN 'LOAN_RECEIPT'
                WHEN f.estimated_relation AND f.declared_type in ('SAVINGS','SAVINGS_WITHDRAWAL') THEN f.declared_type
                WHEN f.declared_type='LOAN_PAYMENT' AND f.relation_status='LOAN_SPLIT_PENDING'
                     AND f.source_type='EXPENSE' AND (f.meaning_state='UNRESOLVED' OR f.estimated_relation)
                     AND f.from_account_id IS NOT NULL AND f.to_account_id IS NULL THEN 'LOAN_PAYMENT'
                WHEN f.meaning_state='CONFIRMED' THEN f.source_type END AS applied_type
    FROM facts f
    LEFT JOIN money_categories c ON c.user_id=:owner AND c.id=f.assigned_category AND c.kind='INCOME'
    LEFT JOIN money_v4_income_categories cp ON cp.user_id=c.user_id AND cp.category_id=c.id
    LEFT JOIN money_v4_income_categories pp ON pp.user_id=c.user_id AND pp.category_id=c.parent_id
), contributions AS (
    SELECT classified.*, CASE
      WHEN cash_pair THEN NULL
      WHEN meaning_state='UNRESOLVED' AND declared_type IS NULL AND observed_direction=source_type AND source_type='INCOME' AND income_tracked THEN 'PROVISIONAL_IN'
      WHEN meaning_state='UNRESOLVED' AND declared_type IS NULL AND observed_direction=source_type AND source_type='EXPENSE' AND expense_tracked THEN 'PROVISIONAL_OUT'
      WHEN applied_type='INCOME' AND declared_type IS DISTINCT FROM 'REFUND' AND income_tracked
        AND (income_basis='QUALIFIED' OR (estimated_type AND income_basis IS DISTINCT FROM 'FAMILY_SUPPORT')
             OR ((declared_type='INCOME' OR (declared_type IS NULL AND admitted_income)) AND assigned_category IS NULL)) THEN 'I'
      WHEN applied_type='INCOME' AND declared_type IS DISTINCT FROM 'REFUND'
        AND declared_type IS DISTINCT FROM 'LOAN_RECEIPT' AND declared_type IS DISTINCT FROM 'TRANSFER'
        AND from_account_id IS NULL AND to_account_id IS NOT NULL AND income_tracked
        AND income_basis='FAMILY_SUPPORT' THEN 'FAMILY_SUPPORT'
      WHEN applied_type='INCOME' AND declared_type IS DISTINCT FROM 'REFUND' AND income_tracked AND income_basis IS NULL THEN 'UNKNOWN_INCOME'
      WHEN (applied_type='EXPENSE' OR applied_type='LOAN_PAYMENT') AND expense_tracked IS NULL THEN 'UNKNOWN_TRACKING'
      WHEN applied_type='INCOME' AND declared_type IS DISTINCT FROM 'REFUND' AND income_tracked IS NULL THEN 'UNKNOWN_TRACKING'
      WHEN applied_type='REFUND' AND refund_tracking_account IS NOT NULL AND original_tracked IS NULL THEN 'UNKNOWN_TRACKING'
      WHEN applied_type='REFUND' AND original_tracked THEN 'E'
      WHEN applied_type='REFUND' AND estimated_refund AND refund_account_tracked THEN 'E'
      WHEN applied_type='EXPENSE' AND expense_tracked THEN 'E'
      WHEN applied_type='LOAN_PAYMENT' AND expense_tracked THEN 'L'
      WHEN applied_type='SAVINGS' AND estimated_relation AND statistics_accounts THEN 'SI'
      WHEN applied_type='SAVINGS_WITHDRAWAL' AND estimated_relation AND statistics_accounts THEN 'SO'
      WHEN applied_type='TRANSFER' AND statistics_accounts AND (from_group IS NULL OR to_group IS NULL) THEN 'UNKNOWN_SAVINGS'
      WHEN applied_type='TRANSFER' AND statistics_accounts AND from_group<>'SAVINGS' AND to_group='SAVINGS' THEN 'SI'
      WHEN applied_type='TRANSFER' AND statistics_accounts AND from_group='SAVINGS' AND to_group<>'SAVINGS' THEN 'SO'
    END AS bucket
    FROM classified
)
