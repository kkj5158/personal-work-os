package com.kafka.backend.money;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.kafka.backend.money.MoneyTypes.*;

final class MoneyIntegrityEstimation {
    private static final Pattern RESERVED = Pattern.compile(
            "환불|취소|환입|대출|상환|저축|적금|예금|세이프박스|마이너스통장|한도복원");
    private static final Pattern REFUND = Pattern.compile("환불|취소|환입|환급|반환");
    private static final Pattern LOAN_DEBIT = Pattern.compile("대출\\s*(상환|이자)|대출원리금");
    private static final Pattern SAVINGS_MOVEMENT = Pattern.compile("적금|세이프박스");
    private static final Pattern SAVINGS_RETURN = Pattern.compile("긴급출금|적금\\s*해지|세이프박스\\s*출금");

    private final JdbcTemplate db;
    private final UUID owner;

    MoneyIntegrityEstimation(JdbcTemplate db, UUID owner) {
        this.db=db;
        this.owner=owner;
    }

    boolean reserved(MoneyTransaction fact) {
        return RESERVED.matcher(Objects.toString(fact.counterpartyText(),"")).find()
                || Objects.toString(fact.counterpartyText(),"").matches("[0-9][0-9 -]{8,}")
                || Boolean.TRUE.equals(db.queryForObject("""
                   select exists(select 1 from money_transactions where user_id=? and id=? and loan_id is not null)
                       or exists(select 1 from money_statement_effects e join money_statement_rows s on s.user_id=e.user_id and s.id=e.row_id
                          where e.user_id=? and e.transaction_id=? and s.description ~ '대출금|대출실행|상환|적금|환불|환입')
                   """,Boolean.class,owner,fact.id(),owner,fact.id()));
    }

    boolean refundHint(MoneyTransaction fact) {
        return REFUND.matcher(Objects.toString(fact.counterpartyText(),"")).find();
    }

    boolean declaredRefund(UUID id) {
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from money_owner_financial_decisions
              where user_id=? and transaction_id=? and declared_type='REFUND')
            """,Boolean.class,owner,id));
    }

    String ownerRelation(UUID id,Direction direction) {
        if(direction==null)return null;
        return db.queryForList("""
            select declared_type from money_owner_financial_decisions where user_id=? and transaction_id=?
              and (declared_type in ('SAVINGS','LOAN_PAYMENT') and ?='OUT'
                 or declared_type in ('SAVINGS_WITHDRAWAL','LOAN_RECEIPT') and ?='IN')
            """,String.class,owner,id,direction.name(),direction.name()).stream().findFirst().orElse(null);
    }

    String inferredRelation(MoneyTransaction fact, Direction direction, MoneyAccount account, boolean cashObserved) {
        String label=Objects.toString(fact.counterpartyText(),"");
        if(direction==Direction.OUT&&LOAN_DEBIT.matcher(label).find()
                && (cashObserved||linkedNativeClock(fact)))return "LOAN_PAYMENT";
        if(cashObserved&&"SAVINGS_GATEWAY".equals(account.role().name())&&SAVINGS_MOVEMENT.matcher(label).find()
                && MoneyObservedDirectionService.statementVerified(db,owner,fact,direction))
            return direction==Direction.OUT?"SAVINGS":"SAVINGS_WITHDRAWAL";
        return null;
    }

    record CreditRelation(UUID row,String kind) {}

    CreditRelation statementCreditRelation(MoneyTransaction fact, MoneyAccount account) {
        if(fact.type()!=TransactionType.INCOME||fact.fromAccountId()!=null||fact.toAccountId()==null) return null;
        var descriptions=db.queryForList("""
            select distinct on (r.occurred_at) r.id,r.description,a.kind
            from money_statement_rows r
            join money_bank_statements s on s.user_id=r.user_id and s.id=r.statement_id and s.account_id=r.account_id
            left join money_statement_effects e on e.user_id=r.user_id and e.row_id=r.id and e.cash_key=r.cash_key
            left join money_integrity_bank_annotations a on a.user_id=r.user_id and a.row_id=r.id
            where r.user_id=? and r.account_id=? and s.currency='KRW' and r.direction='IN' and r.amount=?
              and s.verification in ('BANK_PDF_TABLE','OWNER_ATTESTED_NATIVE_REPLAY')
              and (e.transaction_id=? or a.kind is not null and e.transaction_id is null and r.time_precision='SECOND'
                and r.occurred_at between ?::timestamptz-interval '59 seconds' and ?::timestamptz+interval '59 seconds'
                and not exists(select 1 from money_transactions other where other.user_id=r.user_id and other.id<>?
                    and other.to_account_id=r.account_id and other.amount=r.amount and other.currency='KRW'
                    and not other.excluded and other.merged_into is null
                    and other.occurred_at between r.occurred_at-interval '59 seconds' and r.occurred_at+interval '59 seconds'))
            order by r.occurred_at,a.kind is not null desc,r.id limit 2
            """,owner,fact.toAccountId(),fact.amount(),fact.id(),Timestamp.from(fact.occurredAt()),
                Timestamp.from(fact.occurredAt()),fact.id());
        if(descriptions.size()!=1)return null;
        var proof=descriptions.getFirst();
        UUID bankRow=(UUID)proof.get("id");
        String annotation=(String)proof.get("kind");
        if("LOAN_RECEIPT".equals(annotation)||"SAVINGS_WITHDRAWAL".equals(annotation))
            return new CreditRelation(bankRow,annotation);
        if(!MoneyObservedDirectionService.statementVerified(db,owner,fact,Direction.IN))return null;
        String label=Objects.toString(proof.get("description"),"").replaceAll("\\s+","");
        if(label.matches("대출금(?:입금)?|대출실행(?:금)?|신규대출(?:금)?"))return new CreditRelation(bankRow,"LOAN_RECEIPT");
        if("KAKAO".equals(account.provider())&&SAVINGS_RETURN.matcher(label).find())return new CreditRelation(bankRow,"SAVINGS_WITHDRAWAL");
        return null;
    }

    private boolean linkedNativeClock(MoneyTransaction fact) {
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from money_statement_effects e
                join money_statement_rows r on r.user_id=e.user_id and r.id=e.row_id and r.cash_key=e.cash_key
                join money_bank_statements s on s.user_id=r.user_id and s.id=r.statement_id
                join money_meaning_audit a on a.user_id=e.user_id and a.subject_id=e.transaction_id
                  and a.action='BANK_ACCOUNT_CLOCK' and a.next_value->>'rowId'=r.id::text
                  and a.next_value->>'accountId'=r.account_id::text
                where e.user_id=? and e.transaction_id=? and r.account_id=? and s.account_id=r.account_id
                  and r.direction='OUT' and r.amount=? and s.currency=? and r.time_precision='SECOND'
                  and s.verification in ('BANK_PDF_TABLE','OWNER_ATTESTED_NATIVE_REPLAY')
                  and (r.occurred_at at time zone 'Asia/Seoul')::date=(?::timestamptz at time zone 'Asia/Seoul')::date)
            """,Boolean.class,owner,fact.id(),fact.fromAccountId(),fact.amount(),fact.currency(),Timestamp.from(fact.occurredAt())));
    }

    boolean estimatedRefund(UUID id) {
        return Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from money_transactions t where t.user_id=? and t.id=? and "
                +REFUND_ESTIMATE+")",Boolean.class,owner,id));
    }

    boolean estimatedIncome(UUID id) {
        return Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from money_transactions t where t.user_id=? and t.id=? and "
                +ESTIMATE+")",Boolean.class,owner,id));
    }

    boolean existingRelation(UUID id) {
        return Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from money_read_financial_decisions where user_id=? and transaction_id=?)",
                Boolean.class,owner,id));
    }

    UUID refundOriginal(MoneyTransaction fact) {
        if(fact.toAccountId()==null || fact.fromAccountId()!=null)return null;
        // Same merchant after removing the reversal word, same account, and one live purchase with headroom.
        var candidates=db.queryForList("""
             select x.id from money_transactions x
              where x.user_id=? and x.from_account_id=? and x.type='EXPENSE' and x.meaning_state='CONFIRMED'
                and not x.excluded and x.merged_into is null and x.currency=?
                and x.occurred_at<=? and x.occurred_at>=?::timestamptz-interval '90 days'
                and length(regexp_replace(lower(coalesce(x.counterparty_text,'')),'[^[:alnum:]가-힣]','','g'))>=3
                and regexp_replace(lower(coalesce(x.counterparty_text,'')),'[^[:alnum:]가-힣]','','g') =
                    regexp_replace(regexp_replace(lower(coalesce(?,'')),'환불|취소|환입|환급|반환','','g'),'[^[:alnum:]가-힣]','','g')
                and x.amount-coalesce((select sum(r.amount) from money_transactions r
                     where r.user_id=x.user_id and r.refund_of=x.id and not r.excluded and r.merged_into is null),0)>=?
              order by x.occurred_at desc,x.id limit 2
             """, UUID.class,owner,fact.toAccountId(),fact.currency(),Timestamp.from(fact.occurredAt()),
                Timestamp.from(fact.occurredAt()),fact.counterpartyText(),fact.amount());
        return candidates.size()==1?candidates.getFirst():null;
    }

    UUID category(MoneyTransaction fact, boolean estimatingType) {
        if(fact.categoryId()!=null || !List.of(TransactionType.INCOME,TransactionType.EXPENSE).contains(fact.type()))return null;
        if(Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from money_transactions t where t.user_id=? and t.id=? and "
                +CASH_PAIR+")",Boolean.class,owner,fact.id())))return null;
        var categories=db.queryForList("""
            with target as (
              select t.*,regexp_replace(lower(normalize(coalesce(t.counterparty_text,''),NFKC)),'[^[:alnum:]가-힣]','','g') as merchant
              from money_transactions t where t.user_id=? and t.id=?
                and not exists(select 1 from money_read_financial_decisions d where d.user_id=t.user_id and d.transaction_id=t.id
                     and d.declared_type is distinct from t.type)
                and not exists(select 1 from money_bookkeeping_overrides o where o.user_id=t.user_id and o.transaction_id=t.id
                     and o.slot=0 and jsonb_exists(o.overrides,'categoryId'))
                and not exists(select 1 from money_rule_projections p where p.user_id=t.user_id and p.transaction_id=t.id
                     and jsonb_exists(p.defaults,'categoryId'))
                and not exists(select 1 from money_classification_state s where s.user_id=t.user_id and s.transaction_id=t.id
                     and s.direct_protected)
            ), ranked as (
              select c.id,0 as priority, bool_or(x.amount=t.amount) as exact_amount,count(*) as uses,max(x.occurred_at) as last_used
                from target t join money_transactions x on x.user_id=t.user_id and x.id<>t.id and x.type=t.type
                 and x.currency=t.currency and not x.excluded and x.merged_into is null and x.meaning_state='CONFIRMED'
                 and coalesce(x.from_account_id,x.to_account_id)=coalesce(t.from_account_id,t.to_account_id)
                 and abs(extract(epoch from x.occurred_at-t.occurred_at))<=180*86400
                 and length(t.merchant)>=3
                 and regexp_replace(lower(normalize(coalesce(x.counterparty_text,''),NFKC)),'[^[:alnum:]가-힣]','','g')=t.merchant
                join money_classification_state s on s.user_id=x.user_id and s.transaction_id=x.id
                 and s.direct_protected and not s.future_reference_excluded
                join money_categories c on c.user_id=t.user_id and c.id=s.category_id and c.kind=t.type and not c.archived
                where not exists(select 1 from money_categories parent where parent.user_id=c.user_id and parent.id=c.parent_id and parent.archived)
                group by c.id
              union all
              select c.id,1,false,case when regexp_replace(c.name,'[[:space:]]','','g') like '쿠팡풀필%' then 1 else 0 end,null from target t
                join money_accounts a on a.user_id=t.user_id and a.id=t.to_account_id and a.role='INCOME_HUB'
                join money_categories c on c.user_id=t.user_id and c.kind='INCOME' and not c.archived
                join money_v4_income_categories v on v.user_id=c.user_id and v.basis='QUALIFIED' and v.category_id in (c.id,c.parent_id)
               where t.type='INCOME' and t.merchant ~ '^(인터넷뱅킹|전자금융)?(쿠팡풀필먼트|급여|월급|근로소득)'
                 and (regexp_replace(c.name,'[[:space:]]','','g') in ('급여','급여소득','근로소득','월급','급여상여')
                   or t.merchant like '%쿠팡풀필%' and regexp_replace(c.name,'[[:space:]]','','g') like '쿠팡풀필%')
              union all
              select c.id,2,false,0,null from target t join money_categories c on c.user_id=t.user_id and c.kind=t.type and not c.archived
               where (t.type='EXPENSE' and c.name in ('기타','기타 지출','기타지출') or
                      t.type='INCOME' and c.name in ('기타','기타 소득','기타소득','기타 수입','기타수입'))
                 and not exists(select 1 from money_categories parent where parent.user_id=c.user_id and parent.id=c.parent_id and parent.archived)
            )
            select ranked.id from ranked join money_categories c on c.id=ranked.id and c.user_id=?
             where ? or c.kind='EXPENSE' or exists (select 1 from money_v4_income_categories v
                 where v.user_id=c.user_id and v.category_id in (c.id,c.parent_id) and v.basis='QUALIFIED')
             order by priority, exact_amount desc, uses desc, last_used desc nulls last, ranked.id limit 1
            """,UUID.class,owner,fact.id(),owner,estimatingType);
        return categories.isEmpty()?null:categories.getFirst();
    }

    int fillTracking(Timestamp from, long policyVersion) {
        int tracking=db.update("""
            insert into money_integrity_tracking_estimates(user_id,account_id,kind,valid_from,valid_until,selected,basis_version,policy_version)
            select a.user_id,a.id,s.kind,greatest(?, min(t.occurred_at)),s.effective_at,a.id=any(s.accounts),s.version,?
              from money_accounts a
              join (select distinct on(kind) user_id,kind,effective_at,version,accounts from money_tracking_selections
                     where user_id=? order by kind,effective_at,version desc) s on s.user_id=a.user_id
              join money_transactions t on t.user_id=a.user_id and (t.from_account_id=a.id or t.to_account_id=a.id)
               and t.occurred_at<s.effective_at and t.occurred_at>=? and not t.excluded and t.merged_into is null
             where a.user_id=? and a.include_in_statistics
               and (s.kind='INCOME' and t.to_account_id=a.id or s.kind='EXPENSE' and t.from_account_id=a.id
                    or s.kind in ('SAVINGS','INSTALLMENT') and a.id=any(s.accounts))
             group by a.user_id,a.id,s.kind,s.effective_at,s.version,s.accounts
            on conflict (user_id,account_id,kind) do update
              set valid_from=excluded.valid_from,policy_version=excluded.policy_version
              where money_integrity_tracking_estimates.undone_at is null
                and money_integrity_tracking_estimates.valid_from>excluded.valid_from
                and money_integrity_tracking_estimates.valid_until=excluded.valid_until
                and money_integrity_tracking_estimates.basis_version=excluded.basis_version
            """,from,policyVersion,owner,from,owner);
        return tracking+fillBankStockTracking(from,policyVersion)+db.update("""
            insert into money_integrity_membership_estimates
                (user_id,account_id,valid_from,valid_until,archived,include_in_statistics,policy_version)
            select a.user_id,a.id,greatest(?,least(a.created_at,bank.first_movement)),first.effective_at,
                   first.archived,first.include_in_statistics,?
            from money_accounts a
            join lateral (select * from money_statistical_membership_history h
                where h.user_id=a.user_id and h.account_id=a.id order by h.effective_at limit 1) first on true
            left join lateral (
                select min(r.occurred_at) as first_movement from money_bank_statements s
                join money_statement_rows r on r.user_id=s.user_id and r.statement_id=s.id and r.account_id=s.account_id
                where s.user_id=a.user_id and s.account_id=a.id and s.currency='KRW'
                  and s.verification in ('BANK_PDF_TABLE','OWNER_ATTESTED_NATIVE_REPLAY')
            ) bank on true
            where a.user_id=? and greatest(?,least(a.created_at,bank.first_movement))<first.effective_at
            on conflict(user_id,account_id) do update set valid_from=excluded.valid_from,policy_version=excluded.policy_version
              where money_integrity_membership_estimates.undone_at is null
                and money_integrity_membership_estimates.valid_from>excluded.valid_from
                and money_integrity_membership_estimates.valid_until=excluded.valid_until
            """,from,policyVersion,owner,from);
    }

    private int fillBankStockTracking(Timestamp from,long policyVersion) {
        return db.update("""
            insert into money_integrity_tracking_estimates
                (user_id,account_id,kind,valid_from,valid_until,selected,basis_version,policy_version)
            select a.user_id,a.id,tracked.kind,greatest(?,bank.first_movement),first.effective_at,true,settings.version,?
            from money_accounts a
            join money_tracking_accounts tracked on tracked.user_id=a.user_id and tracked.account_id=a.id
              and (tracked.kind='SAVINGS' and a.savings_subtype='SAVINGS_ACCOUNT'
                or tracked.kind='INSTALLMENT' and a.savings_subtype='INSTALLMENT')
            join money_tracking_settings settings on settings.user_id=a.user_id
            join lateral (select s.effective_at from money_tracking_selections s
                where s.user_id=a.user_id and s.kind=tracked.kind
                order by s.effective_at,s.version desc limit 1) first on true
            join lateral (
                select min(r.occurred_at) as first_movement from money_bank_statements s
                join money_statement_rows r on r.user_id=s.user_id and r.statement_id=s.id and r.account_id=s.account_id
                where s.user_id=a.user_id and s.account_id=a.id and s.currency='KRW'
                    and s.verification in ('BANK_PDF_TABLE','OWNER_ATTESTED_NATIVE_REPLAY')
            ) bank on bank.first_movement is not null
            where a.user_id=? and a.fund_group='SAVINGS' and not a.archived and a.include_in_statistics
              and greatest(?,bank.first_movement)<first.effective_at
            on conflict (user_id,account_id,kind) do update
              set valid_from=excluded.valid_from,policy_version=excluded.policy_version
              where money_integrity_tracking_estimates.undone_at is null
                and money_integrity_tracking_estimates.selected
                and money_integrity_tracking_estimates.valid_from>excluded.valid_from
                and money_integrity_tracking_estimates.valid_until=excluded.valid_until
            """,from,policyVersion,owner,from);
    }

    boolean cashBacked(MoneyTransaction fact, Direction direction) {
        return MoneyObservedDirectionService.statementVerified(db,owner,fact,direction)
                || Boolean.TRUE.equals(db.queryForObject("""
                    select observed_direction=type from money_transactions where user_id=? and id=?
                    """,Boolean.class,owner,fact.id()));
    }

    UUID atmCounterpart(MoneyService money, MoneyTransaction fact,Direction direction) {
        if(!atm(fact)||!cashBacked(fact,direction))return null;
        var nearby=atmCandidates(fact,direction);
        if(nearby.size()!=1)return null;
        var other=money.transaction(nearby.getFirst());
        Direction opposite=direction==Direction.IN?Direction.OUT:Direction.IN;
        if(!cashBacked(other,opposite)||MoneyFinancialEvidence.ownerProtected(db,owner,other.id())
                ||!atmCandidates(other,opposite).equals(List.of(fact.id())))return null;
        return other.id();
    }

    private boolean atm(MoneyTransaction fact) {
        return Objects.toString(fact.counterpartyText(),"").toUpperCase(java.util.Locale.ROOT).contains("ATM");
    }

    private List<UUID> atmCandidates(MoneyTransaction fact,Direction direction) {
        UUID account=direction==Direction.OUT?fact.fromAccountId():fact.toAccountId();
        return db.queryForList("""
            select id from money_transactions where user_id=? and id<>? and type=?
             and coalesce(from_account_id,to_account_id)=? and (from_account_id is null)<>(to_account_id is null)
             and amount=? and currency=? and meaning_state='UNRESOLVED' and category_id is null and not manual
             and not excluded and merged_into is null and refund_of is null and loan_id is null
             and transfer_destination_status is null and upper(coalesce(counterparty_text,'')) like '%ATM%'
             and occurred_at between ? and ? order by occurred_at,id limit 2
            """,UUID.class,owner,fact.id(),direction==Direction.IN?"EXPENSE":"INCOME",account,fact.amount(),fact.currency(),
                Timestamp.from(fact.occurredAt().minusSeconds(300)),Timestamp.from(fact.occurredAt().plusSeconds(300)));
    }

    private static final String ACTIVE_AUDIT = """
        and not exists(select 1 from money_meaning_audit eu where eu.user_id=ea.user_id and eu.subject_id=ea.subject_id
          and eu.action='INTEGRITY_UNDO' and eu.next_value->>'changeId'=ea.next_value->>'changeId')
        """;
    static final String ESTIMATE = """
        exists(select 1 from money_meaning_audit ea where ea.user_id=t.user_id and ea.subject_id=t.id
           and ea.action='INTEGRITY_ESTIMATE' and ea.next_value->>'type'=t.type
        """+ACTIVE_AUDIT+")";
    static final String REFUND_ESTIMATE = """
        exists(select 1 from money_meaning_audit ea where ea.user_id=t.user_id and ea.subject_id=t.id
           and ea.action='INTEGRITY_REFUND_ESTIMATE'
        """+ACTIVE_AUDIT+")";
    static final String RELATION_ESTIMATE = """
        exists(select 1 from money_meaning_audit ea where ea.user_id=t.user_id and ea.subject_id=t.id
           and ea.action='INTEGRITY_RELATION_ESTIMATE' and ea.next_value->>'reason'=d.declared_type
        """+ACTIVE_AUDIT+")";
    static final String CASH_PAIR = """
        exists(select 1 from money_meaning_audit ea
          join money_transactions peer on peer.user_id=ea.user_id and peer.id=(ea.next_value->>'peerId')::uuid
          where ea.user_id=t.user_id and ea.subject_id=t.id and ea.action='INTEGRITY_CASH_PAIR'
           and ea.next_value->>'version'=t.version::text and ea.next_value->>'peerVersion'=peer.version::text
           and not peer.excluded and peer.merged_into is null)
        """;
    static final String CATEGORY_ESTIMATE = """
        exists(select 1 from money_meaning_audit ea where ea.user_id=t.user_id and ea.subject_id=t.id
           and ea.action='INTEGRITY_CATEGORY_ESTIMATE' and ea.next_value->>'version'=t.version::text)
        """;
}
