-- The owner decision wins over a versioned, undoable interpretation of an existing cash leg.
CREATE OR REPLACE VIEW money_read_financial_decisions WITH (security_invoker=true) AS
SELECT user_id, transaction_id, actor_id, request_id, version, declared_type, relation_status, semantic_category_id
FROM money_owner_financial_decisions
UNION ALL
SELECT t.user_id, t.id, NULL::uuid, NULL::uuid, NULL::bigint, inferred.declared_type,
       CASE inferred.declared_type WHEN 'LOAN_PAYMENT' THEN 'LOAN_SPLIT_PENDING'
            WHEN 'LOAN_RECEIPT' THEN 'LOAN_LINK_PENDING' ELSE 'SAVINGS_ROUTE_PENDING' END,
       NULL::uuid
FROM money_transactions t
JOIN LATERAL (
    SELECT a.next_value->>'reason' AS declared_type
    FROM money_meaning_audit a
    WHERE a.user_id=t.user_id AND a.subject_id=t.id AND a.action='INTEGRITY_RELATION_ESTIMATE'
      AND a.next_value->>'version'=t.version::text AND a.next_value->>'inferredRelation'='true'
      AND a.next_value->>'reason' IN ('SAVINGS','SAVINGS_WITHDRAWAL','LOAN_PAYMENT','LOAN_RECEIPT')
      AND NOT EXISTS (SELECT 1 FROM money_meaning_audit u
        WHERE u.user_id=a.user_id AND u.subject_id=a.subject_id AND u.action='INTEGRITY_UNDO'
          AND u.next_value->>'changeId'=a.next_value->>'changeId')
    ORDER BY a.created_at DESC, a.id DESC LIMIT 1
) inferred ON true
WHERE t.meaning_state='CONFIRMED' AND NOT t.excluded AND t.merged_into IS NULL
  AND NOT EXISTS (SELECT 1 FROM money_owner_financial_decisions d WHERE d.user_id=t.user_id AND d.transaction_id=t.id);
