CREATE INDEX money_integrity_cash_preserving_revisions
    ON money_integrity_change(user_id,transaction_id)
    WHERE undone_at IS NULL AND action IN ('CATEGORY','ESTIMATE');

-- Every revision after a cash-pair decision must be backed by a cash-invariant automatic command.
-- A direct edit, undo, clock change, merge or other financial edit breaks the bridge.
CREATE FUNCTION money_integrity_cash_revision(owner_id uuid, subject uuid, paired bigint, current_revision bigint)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT CASE WHEN paired=current_revision THEN true WHEN paired>current_revision THEN false ELSE
      (SELECT count(DISTINCT (r.after_value->>'version')::bigint)
       FROM money_integrity_change r
       WHERE r.user_id=owner_id AND r.transaction_id=subject AND r.undone_at IS NULL
         AND r.action IN ('CATEGORY','ESTIMATE')
         AND (r.after_value->>'version')::bigint>paired AND (r.after_value->>'version')::bigint<=current_revision
         AND (r.before_value->>'version')::bigint+1=(r.after_value->>'version')::bigint
         AND r.before_value->>'type'=r.after_value->>'type'
         AND r.before_value->>'meaning'='CONFIRMED' AND r.after_value->>'meaning'='CONFIRMED')=current_revision-paired
    END
$$;

CREATE FUNCTION money_integrity_cash_pair(owner_id uuid, subject uuid, current_revision bigint)
RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS (
      SELECT 1 FROM money_meaning_audit a
      JOIN money_integrity_change pair ON pair.user_id=a.user_id AND pair.id=(a.next_value->>'changeId')::uuid
        AND pair.action='CASH_PAIR' AND pair.undone_at IS NULL
      JOIN money_transactions peer ON peer.user_id=a.user_id AND peer.id=(a.next_value->>'peerId')::uuid
        AND NOT peer.excluded AND peer.merged_into IS NULL AND peer.meaning_state='CONFIRMED'
      WHERE a.user_id=owner_id AND a.subject_id=subject AND a.action='INTEGRITY_CASH_PAIR'
        AND money_integrity_cash_revision(owner_id,subject,(a.next_value->>'version')::bigint,current_revision)
        AND money_integrity_cash_revision(owner_id,peer.id,(a.next_value->>'peerVersion')::bigint,peer.version)
    )
$$;
REVOKE ALL ON FUNCTION money_integrity_cash_revision(uuid,uuid,bigint,bigint),
    money_integrity_cash_pair(uuid,uuid,bigint) FROM PUBLIC,anon,authenticated;
