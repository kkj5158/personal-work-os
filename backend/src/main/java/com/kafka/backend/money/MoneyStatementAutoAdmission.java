package com.kafka.backend.money;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

/** Appends a verified statement continuation to an already linked bank balance. */
final class MoneyStatementAutoAdmission {
    private MoneyStatementAutoAdmission() {}

    private static final String NEXT_ROWS = """
        select r.id,r.account_id,r.balance_after,r.amount,r.direction,r.occurred_at
        from money_statement_rows r
        join money_bank_statements s on s.user_id=r.user_id and s.id=r.statement_id and s.account_id=r.account_id
        join money_accounts a on a.user_id=r.user_id and a.id=r.account_id and not a.archived
        join money_statement_rows prev on prev.user_id=r.user_id and prev.statement_id=r.statement_id
          and prev.row_number=r.row_number+1 and prev.account_id=r.account_id and prev.time_precision='SECOND'
        join money_statement_effects e on e.user_id=prev.user_id and e.account_id=prev.account_id and e.cash_key=prev.cash_key
        join money_transactions anchor on anchor.user_id=e.user_id and anchor.id=e.transaction_id
          and not anchor.excluded and anchor.merged_into is null and anchor.currency='KRW' and anchor.amount=prev.amount
          and (case when prev.direction='IN' then anchor.to_account_id else anchor.from_account_id end)=r.account_id
        where r.user_id=? and r.occurred_at>=? and r.occurred_at<now()-interval '15 minutes'
          and s.currency='KRW' and s.verification in ('BANK_PDF_TABLE','OWNER_ATTESTED_NATIVE_REPLAY')
          and r.time_precision='SECOND' and r.amount>0 and r.occurred_at>prev.occurred_at
          and prev.balance_after + case when r.direction='IN' then r.amount else -r.amount end = r.balance_after
          and not exists(select 1 from money_statement_effects x
              where x.user_id=r.user_id and x.account_id=r.account_id and x.cash_key=r.cash_key)
          and not exists(select 1 from money_reconciliation_changes x join money_statement_rows old
              on old.user_id=x.user_id and old.id=x.row_id and old.account_id=r.account_id and old.cash_key=r.cash_key
              where x.user_id=r.user_id and x.action='REGISTER_CASH')
          and not exists(select 1 from money_transactions t where t.user_id=r.user_id and t.id<>anchor.id
              and not t.excluded and t.merged_into is null and (t.from_account_id=r.account_id or t.to_account_id=r.account_id)
              and t.occurred_at>=prev.occurred_at-interval '90 seconds')
          and not exists(select 1 from money_balance_checkpoints cp where cp.user_id=r.user_id and cp.account_id=r.account_id
              and cp.verified_at>=prev.occurred_at)
          and not exists(select 1 from money_balance_observations o where o.user_id=r.user_id and o.account_id=r.account_id
              and o.observed_at>=prev.occurred_at and o.status='ACTIVE')
          and not exists(select 1 from money_parse_attempts p join money_raw_notifications raw
              on raw.user_id=p.user_id and raw.id=p.raw_event_id
              where p.user_id=r.user_id and p.provider=a.provider and p.amount=r.amount
                and (p.candidate->>'occurredAt')::timestamptz between r.occurred_at-interval '90 seconds' and r.occurred_at+interval '90 seconds')
        order by r.occurred_at,r.id limit ?
        """;

    private static final String HISTORICAL_INSTALLMENTS = """
        select r.id,r.account_id,r.balance_after,r.amount,r.direction,r.occurred_at
        from money_statement_rows r
        join money_bank_statements s on s.user_id=r.user_id and s.id=r.statement_id and s.account_id=r.account_id
        join money_accounts a on a.user_id=r.user_id and a.id=r.account_id and not a.archived
          and a.savings_subtype='INSTALLMENT' and a.fund_group='SAVINGS'
        join lateral (select verified_at,amount from money_balance_checkpoints cp
            where cp.user_id=r.user_id and cp.account_id=r.account_id order by verified_at limit 1) checkpoint on true
        join lateral (select balance_after from money_statement_rows b
            where b.user_id=r.user_id and b.statement_id=r.statement_id
              and (b.occurred_at at time zone 'Asia/Seoul')::date<(checkpoint.verified_at at time zone 'Asia/Seoul')::date
            order by b.row_number limit 1) witness on witness.balance_after=checkpoint.amount
        where r.user_id=? and r.occurred_at>=? and s.currency='KRW' and s.verification='OWNER_ATTESTED_NATIVE_REPLAY'
          and r.direction='IN' and r.amount>0 and r.time_precision='DAY' and s.opening_balance=0
          and (r.occurred_at at time zone 'Asia/Seoul')::date<(checkpoint.verified_at at time zone 'Asia/Seoul')::date
          and not exists(select 1 from money_statement_rows b where b.user_id=r.user_id and b.statement_id=r.statement_id
              and b.row_number>=r.row_number and b.direction='OUT' and b.amount>0)
          and not exists(select 1 from money_statement_effects x
              where x.user_id=r.user_id and x.account_id=r.account_id and x.cash_key=r.cash_key)
          and not exists(select 1 from money_reconciliation_changes x join money_statement_rows old
              on old.user_id=x.user_id and old.id=x.row_id and old.account_id=r.account_id and old.cash_key=r.cash_key
              where x.user_id=r.user_id and x.action='REGISTER_CASH')
          and not exists(select 1 from money_transactions t where t.user_id=r.user_id and not t.excluded
              and t.merged_into is null and t.type not in ('INITIAL_BALANCE','BALANCE_ADJUSTMENT')
              and (t.from_account_id=r.account_id or t.to_account_id=r.account_id) and t.occurred_at<checkpoint.verified_at
              and not exists(select 1 from money_statement_effects e join money_statement_rows b
                on b.user_id=e.user_id and b.id=e.row_id and b.statement_id=r.statement_id
                where e.user_id=t.user_id and e.transaction_id=t.id and e.account_id=r.account_id))
          and not exists(select 1 from money_statement_rows duplicate
              where duplicate.user_id=r.user_id and duplicate.statement_id=r.statement_id and duplicate.id<>r.id
                and duplicate.occurred_at=r.occurred_at and duplicate.direction=r.direction and duplicate.amount=r.amount)
        order by r.occurred_at,r.id limit ?
        """;

    static int linkVerifiedNotifications(JdbcTemplate db,ObjectMapper json,MoneyService money,UUID owner,Instant from,int limit) {
        var choices=db.queryForList("""
            with matched as (
              select distinct r.id,r.account_id,r.cash_key,r.occurred_at,t.id as transaction_id
              from money_statement_rows r
              join money_bank_statements s on s.user_id=r.user_id and s.id=r.statement_id and s.account_id=r.account_id
              join money_parse_attempts p on p.user_id=r.user_id and p.provider=s.provider and p.status='PARSED'
                and p.direction=r.direction and p.amount=r.amount
                and p.candidate->'evidence'->>'shape'='VERIFIED_PUSH_V1'
                and case when jsonb_typeof(p.candidate->'postBalance')='number' then (p.candidate->>'postBalance')::numeric end=r.balance_after
                and (p.candidate->>'occurredAt')::timestamptz between r.occurred_at-interval '90 seconds' and r.occurred_at+interval '90 seconds'
              join money_raw_notifications raw on raw.user_id=p.user_id and raw.id=p.raw_event_id and raw.state='PROCESSED'
              join money_transaction_sources src on src.user_id=p.user_id and src.parse_attempt_id=p.id and src.raw_event_id=raw.id
              join money_transactions t on t.user_id=src.user_id and t.id=src.transaction_id
                and t.currency='KRW' and t.amount=r.amount and not t.excluded and t.merged_into is null
                and (case when r.direction='IN' then t.to_account_id else t.from_account_id end)=r.account_id
              where r.user_id=? and r.occurred_at>=? and r.time_precision='SECOND' and r.amount>0 and s.currency='KRW'
                and s.verification in ('BANK_PDF_TABLE','OWNER_ATTESTED_NATIVE_REPLAY')
                and not exists(select 1 from money_statement_effects e where e.user_id=r.user_id and e.account_id=r.account_id
                    and (e.cash_key=r.cash_key or e.transaction_id=t.id))
                and not exists(select 1 from money_reconciliation_changes ch join money_statement_rows old
                    on old.user_id=ch.user_id and old.id=ch.row_id and old.cash_key=r.cash_key and old.account_id=r.account_id
                    where ch.user_id=r.user_id and ch.action='LINK_SOURCE' and ch.subject_id=t.id)
            ), exact as (
              select m.*,count(*) over(partition by account_id,cash_key) as cash_matches,
                     count(*) over(partition by account_id,transaction_id) as transaction_matches
              from (select distinct on (account_id,cash_key,transaction_id) * from matched
                  order by account_id,cash_key,transaction_id,id) m
            )
            select * from exact where cash_matches=1 and transaction_matches=1 order by occurred_at,id limit ?
            """,owner,Timestamp.from(from),limit);
        for(var choice:choices){
            UUID row=(UUID)choice.get("id"),account=(UUID)choice.get("account_id");
            UUID transaction=(UUID)choice.get("transaction_id"),request=UUID.randomUUID();
            int updated=db.update("""
                insert into money_statement_effects(user_id,account_id,cash_key,transaction_id,row_id)
                values(?,?,?,?,?) on conflict do nothing
                """,owner,account,choice.get("cash_key"),transaction,row);
            if(updated!=1)throw new IllegalStateException("BANK_SOURCE_LINK_CHANGED");
            String fact=json.writeValueAsString(money.transaction(transaction));
            db.update("""
                insert into money_reconciliation_changes(id,user_id,request_id,row_id,subject_id,action,before_value,after_value)
                values(gen_random_uuid(),?,?,?,?, 'LINK_SOURCE',cast(? as jsonb),cast(? as jsonb))
                """,owner,request,row,transaction,fact,fact);
            db.update("""
                insert into money_meaning_audit(id,user_id,subject_id,action,previous_value,next_value)
                values(gen_random_uuid(),?,?,'INTEGRITY_BANK_SOURCE_LINK','{}'::jsonb,cast(? as jsonb))
                """,owner,transaction,json.writeValueAsString(Map.of("rowId",row,"requestId",request,
                    "source","EXACT_ACCOUNT_DIRECTION_AMOUNT_POST_BALANCE_NOTIFICATION")));
        }
        return choices.size();
    }

    static int append(JdbcTemplate db,ObjectMapper json,MoneyService money,UUID owner,Instant from,int limit) {
        // The caller holds the ordinary per-owner MONEY lock and the same transaction as the classification queue.
        int appended=admitRows(db,json,money,owner,from,limit,NEXT_ROWS,false);
        return appended+(appended==limit?0:admitRows(db,json,money,owner,from,limit-appended,HISTORICAL_INSTALLMENTS,true));
    }

    private static int admitRows(JdbcTemplate db,ObjectMapper json,MoneyService money,UUID owner,Instant from,int limit,
            String candidates,boolean historical) {
        var rows=db.queryForList(candidates,owner,Timestamp.from(from),limit);
        int applied=0;
        for(var row:rows) {
            UUID id=(UUID)row.get("id"), account=(UUID)row.get("account_id");
            if(!db.queryForList(candidates,owner,Timestamp.from(from),limit).stream().anyMatch(r->id.equals(r.get("id"))))continue;
            UUID request=UUID.randomUUID();
            UUID transaction=historical?money.recordHistoricalStatementCash(id):money.recordStatementCash(id);
            var fact=money.transaction(transaction);
            if(fact.amount().compareTo((BigDecimal)row.get("amount"))!=0
                    ||!account.equals("IN".equals(row.get("direction"))?fact.toAccountId():fact.fromAccountId()))
                throw new IllegalStateException("BANK_APPEND_CASH_INVARIANT");
            db.update("""
                insert into money_reconciliation_changes(id,user_id,request_id,row_id,subject_id,action,before_value,after_value)
                values(gen_random_uuid(),?,?,?,?, 'REGISTER_CASH','{}'::jsonb,cast(? as jsonb))
                """,owner,request,id,transaction,json.writeValueAsString(fact));
            db.update("""
                insert into money_meaning_audit(id,user_id,subject_id,action,previous_value,next_value)
                values(gen_random_uuid(),?,?,'INTEGRITY_STATEMENT_APPEND','{}'::jsonb,cast(? as jsonb))
                """,owner,transaction,json.writeValueAsString(Map.of("rowId",id,"requestId",request,
                    "source",historical?"VERIFIED_BEFORE_MATCHING_INSTALLMENT_CHECKPOINT":"VERIFIED_CONTIGUOUS_STATEMENT",
                    "bankBalanceAfter",row.get("balance_after"))));
            applied++;
        }
        return applied;
    }

    static boolean corroborates(JdbcTemplate db,UUID owner,UUID transaction,UUID account,
            MoneyTypes.ParsedCandidate candidate) {
        if(candidate.postBalance()==null||candidate.occurredAt()==null)return false;
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from money_statement_effects e
              join money_statement_rows r on r.user_id=e.user_id and r.id=e.row_id
              join money_bank_statements s on s.user_id=r.user_id and s.id=r.statement_id
              where e.user_id=? and e.transaction_id=? and r.account_id=? and r.direction=? and r.amount=?
                and r.balance_after=? and r.time_precision='SECOND'
                and s.currency='KRW' and s.verification in ('BANK_PDF_TABLE','OWNER_ATTESTED_NATIVE_REPLAY')
                and r.occurred_at between ?::timestamptz-interval '59 seconds' and ?::timestamptz+interval '59 seconds')
            """,Boolean.class,owner,transaction,account,candidate.direction().name(),candidate.amount(),
            candidate.postBalance(),Timestamp.from(candidate.occurredAt()),Timestamp.from(candidate.occurredAt())));
    }
}
