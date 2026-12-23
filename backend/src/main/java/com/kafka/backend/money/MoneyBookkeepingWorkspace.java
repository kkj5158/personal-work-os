package com.kafka.backend.money;

import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.common.InvalidRequestException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import static com.kafka.backend.money.MoneyService.require;

@Service
@Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
public class MoneyBookkeepingWorkspace {
    public record Filter(LocalDate from, LocalDate to, String search, String accountIds, String categoryIds,
            String baseDirection, Boolean uncategorized, String currency, BigDecimal minAmount, BigDecimal maxAmount,
            Integer limit, Integer offset, Boolean allPeriods) {}
    public enum SliceBucket { I, E, FAMILY_SUPPORT, PROVISIONAL_IN, PROVISIONAL_OUT }
    public record TablePage(List<Map<String,Object>> items, long total, BigDecimal filteredAmount,
            String currency, Map<String,Long> directionCounts) {}
    public enum Lane { UNRESOLVED, FOLLOWUP, FAILED }
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final String ACTIVE = " from money_transactions t" + MoneyOwnerFinancialDecision.JOIN
            + " where t.user_id=? and not t.excluded and t.merged_into is null"
            + " and t.type not in ('INITIAL_BALANCE','BALANCE_ADJUSTMENT')";
    private final JdbcTemplate db;
    private final CurrentUserProvider users;
    private final MoneyAccountLedgerService ledger;
    private final MoneyFinancialEngineService engine;
    private final MoneyService money;
    private final MoneyV4ReadService charts;

    public MoneyBookkeepingWorkspace(JdbcTemplate db, CurrentUserProvider users, MoneyAccountLedgerService ledger,
            MoneyFinancialEngineService engine, MoneyService money, MoneyV4ReadService charts) {
        this.db=db; this.users=users; this.ledger=ledger; this.engine=engine; this.money=money;
        this.charts=charts;
    }

    public Map<String,Object> confirmed(Filter f) {
        return list(f,false);
    }

    public Map<String,Object> bookkeeping(Filter f) {
        return list(f,true);
    }

    public MoneyV4ReadService.Page contributions(LocalDate from, LocalDate to, String bucket, String category,
            String accounts, String search, int limit, int offset) {
        require(Set.of("I","E","FAMILY_SUPPORT").contains(bucket) && category!=null && !category.isBlank(),
                "구성 분류를 확인하세요.");
        var slice=charts.items(from,to,"KRW",bucket,accounts,category,null,search,limit,offset);
        if(slice.items().isEmpty()) return slice;

        // Keep the chart's membership, total and ordering. Load the same owner-scoped
        // ledger fields used by the full table for this page, within one read snapshot.
        var contributionById=new HashMap<UUID,Map<String,Object>>();
        for(var item:slice.items()) contributionById.put((UUID)item.get("id"),item);
        var rows=db.queryForList("select t.*,"+MoneyOwnerFinancialDecision.FIELDS+ACTIVE
                +" and t.id=any(?) order by t.occurred_at desc,t.id",
                users.getCurrentUserId(),contributionById.keySet().toArray(UUID[]::new));
        enrichRows(rows);
        for(var row:rows) {
            var contribution=contributionById.get(row.get("id"));
            row.put("contributionAmount",contribution.get("amount"));
            row.put("contributionCategoryId",contribution.get("categoryId"));
        }
        return new MoneyV4ReadService.Page(slice.total(),slice.filteredAmount(),rows);
    }

    private Map<String,Object> list(Filter f,boolean includeObserved) {
        boolean allPeriods=Boolean.TRUE.equals(f.allPeriods());
        if(allPeriods) {
            require(Boolean.TRUE.equals(f.uncategorized()) && f.from()==null && f.to()==null,
                    "전체 기간 조회는 미분류 거래에 사용할 수 있습니다.");
        } else {
            require(f.from()!=null && f.to()!=null && !f.to().isBefore(f.from()) && ChronoUnit.DAYS.between(f.from(),f.to())<=366,
                    "조회 기간은 1일부터 367일까지 선택하세요.");
        }
        int limit=f.limit()==null?50:f.limit(), offset=f.offset()==null?0:f.offset();
        validatePage(limit,offset);
        UUID owner=users.getCurrentUserId();
        var args=new ArrayList<Object>(List.of(owner));
        var where=new StringBuilder(ACTIVE).append(includeObserved&&!allPeriods
                ? " and (t.meaning_state='CONFIRMED' or ("+MoneyOwnerFinancialDecision.PROVISIONAL+"))"
                : " and t.meaning_state='CONFIRMED'");
        if(!allPeriods) {
            where.append(" and t.occurred_at>=? and t.occurred_at<?");
            args.add(Timestamp.from(f.from().atStartOfDay(SEOUL).toInstant()));
            args.add(Timestamp.from(f.to().plusDays(1).atStartOfDay(SEOUL).toInstant()));
        }
        if(f.accountIds()!=null) {
            var accounts=ids(f.accountIds());
            where.append(" and (t.from_account_id=any(?) or t.to_account_id=any(?))");
            args.add(accounts); args.add(accounts);
        }
        if(f.currency()!=null) {
            require(f.currency().matches("[A-Z]{3}"),"통화 코드를 확인하세요.");
            where.append(" and t.currency=?"); args.add(f.currency());
        }
        if(f.baseDirection()!=null) {
            var types=switch(f.baseDirection()) {
                case "INCOME" -> "('INCOME','REFUND','LOAN_RECEIPT')";
                case "EXPENSE" -> "('EXPENSE','LOAN_PAYMENT')";
                case "TRANSFER" -> "('TRANSFER')";
                default -> throw new InvalidRequestException("수입·지출·이체 중 선택하세요.");
            };
            where.append(" and t.type in ").append(types);
        }
        MoneyWebRevisionService.amountRange(f.minAmount(),f.maxAmount());
        if(f.minAmount()!=null){where.append(" and t.amount>=?"); args.add(f.minAmount());}
        if(f.maxAmount()!=null){where.append(" and t.amount<=?"); args.add(f.maxAmount());}
        MoneyService.text(f.search(),200,false,"검색");
        boolean searching=f.search()!=null&&!f.search().isBlank();
        boolean uncategorized=Boolean.TRUE.equals(f.uncategorized());
        String cte="";
        if(searching || uncategorized || f.categoryIds()!=null) {
            cte=MoneyWebService.V4_BOOK;
            args.addFirst(owner);
            if(searching) {
                where.append("""
                     and (position(lower(?) in lower(concat_ws(' ',t.title,t.memo,t.counterparty_text)))>0
                       or exists(select 1 from effective e where e.id=t.id and
                         position(lower(?) in lower(concat_ws(' ',e.title,e.memo,e."counterpartyText")))>0))
                    """);
                args.add(f.search()); args.add(f.search());
            }
            if(uncategorized || f.categoryIds()!=null) {
                var categories=new ArrayList<String>();
                if(uncategorized) categories.add("e.\"categoryId\" is null");
                if(f.categoryIds()!=null) {categories.add("e.\"categoryId\"=any(?)"); args.add(ids(f.categoryIds()));}
                where.append(" and exists(select 1 from effective e where e.id=t.id and (")
                        .append(String.join(" or ",categories)).append("))");
            }
        }
        return page(cte,where.toString(),args,limit,offset).asMap();
    }

    /** A chart slice supplies membership and contribution. The ledger supplies the edit fields. */
    public TablePage table(Filter f, SliceBucket bucket, String category) {
        return table(f,bucket,category,false);
    }

    public TablePage table(Filter f, SliceBucket bucket, String category, boolean autoEstimated) {
        require(!Boolean.TRUE.equals(f.allPeriods()) && f.from()!=null && f.to()!=null
                && !f.to().isBefore(f.from()) && ChronoUnit.DAYS.between(f.from(),f.to())<=366,
                "조회 기간은 1일부터 367일까지 선택하세요.");
        boolean provisional=bucket==SliceBucket.PROVISIONAL_IN || bucket==SliceBucket.PROVISIONAL_OUT;
        require(bucket==null || provisional ? category==null : category!=null && !category.isBlank(), "구성 분류를 확인하세요.");
        if(f.baseDirection()!=null) require(Set.of("INCOME","EXPENSE","TRANSFER").contains(f.baseDirection()), "입금·출금·이체 중 선택하세요.");
        String currency=(bucket!=null||autoEstimated) && f.currency()==null ? "KRW" : f.currency();
        require(currency==null || currency.matches("[A-Z]{3}"), "통화 코드를 확인하세요.");
        int limit=f.limit()==null?50:f.limit(), offset=f.offset()==null?0:f.offset();
        validatePage(limit,offset);
        MoneyService.text(f.search(),200,false,"검색");
        MoneyWebRevisionService.amountRange(f.minAmount(),f.maxAmount());
        var params=new MapSqlParameterSource("owner",users.getCurrentUserId())
                .addValue("start",Timestamp.from(f.from().atStartOfDay(SEOUL).toInstant()))
                .addValue("end",Timestamp.from(f.to().plusDays(1).atStartOfDay(SEOUL).toInstant()))
                .addValue("limit",limit).addValue("offset",offset).addValue("currency",currency);
        var sql=new StringBuilder("WITH ");
        String membership="", contribution=autoEstimated?"t.amount":"null::numeric", chartCategory="null::uuid";
        if(bucket!=null) {
            params.addValue("bucket",bucket.name()).addValue("previewAdmission",false);
            sql=new StringBuilder(MoneyV4ReadService.facts).append("""
                    , members as (
                      select id, amount, assigned_category from contributions where bucket=:bucket
                    """).append(MoneyV4ReadService.accountScope(f.accountIds(),params));
            if(!provisional) sql.append(MoneyV4ReadService.categoryScope(category,params));
            if(bucket==SliceBucket.FAMILY_SUPPORT) {
                sql.append(" and exists(select 1 from money_composition_preferences where user_id=:owner and include_family_support)");
            }
            sql.append("), ");
            membership=" join members m on m.id=t.id ";
            contribution="m.amount";
            chartCategory="m.assigned_category";
        }
        // Keep the chart's historical tracking perspective, including the original leg of a refund.
        sql.append("candidates as (select t.id,t.occurred_at,t.amount as cash_amount,")
            .append(MoneyOwnerFinancialDecision.CASH_DIRECTION).append(" as direction,")
            .append(contribution).append(" as contribution,").append(chartCategory).append(" as chart_category")
            .append(" from money_transactions t").append(MoneyOwnerFinancialDecision.JOIN).append(membership)
            .append("""
                    where t.user_id=:owner and not t.excluded and t.merged_into is null
                      and t.type not in ('INITIAL_BALANCE','BALANCE_ADJUSTMENT')
                      and t.occurred_at>=:start and t.occurred_at<:end
                    """);
        if(bucket==null) {
            sql.append(" and (t.meaning_state='CONFIRMED' or (").append(MoneyOwnerFinancialDecision.PROVISIONAL).append("))");
            if(f.accountIds()!=null) {
                UUID[] accounts=ids(f.accountIds());
                if(accounts.length==0) sql.append(" and false");
                else {
                    params.addValue("tableAccounts",Arrays.asList(accounts));
                    sql.append(" and (t.from_account_id in (:tableAccounts) or t.to_account_id in (:tableAccounts))");
                }
            }
        }
        if(autoEstimated) sql.append(" and t.meaning_state='CONFIRMED' and (")
                .append("(d.transaction_id is null and ").append(MoneyIntegrityEstimation.ESTIMATE).append(") or ")
                .append(MoneyIntegrityEstimation.CATEGORY_ESTIMATE).append(" or ")
                .append("(t.type='REFUND' and t.refund_of is null and ").append(MoneyIntegrityEstimation.REFUND_ESTIMATE).append(") or ")
                .append(MoneyIntegrityEstimation.RELATION_ESTIMATE).append(")");
        if(currency!=null) sql.append(" and t.currency=:currency");
        if(f.minAmount()!=null) {sql.append(" and t.amount>=:minAmount");params.addValue("minAmount",f.minAmount());}
        if(f.maxAmount()!=null) {sql.append(" and t.amount<=:maxAmount");params.addValue("maxAmount",f.maxAmount());}
        sql.append(") ");

        boolean searching=f.search()!=null&&!f.search().isBlank();
        boolean categories=f.categoryIds()!=null||Boolean.TRUE.equals(f.uncategorized());
        boolean effective=searching||categories&&bucket==null;
        if(effective) sql.append(MoneyWebService.TABLE_BOOK);
        sql.append(", matching as (select c.* from candidates c");
        if(effective) sql.append(" left join effective e on e.id=c.id ");
        if(searching) sql.append("""
                 join money_transactions t on t.user_id=:owner and t.id=c.id
                 left join money_accounts src on src.user_id=t.user_id and src.id=t.from_account_id
                 left join money_accounts dest on dest.user_id=t.user_id and dest.id=t.to_account_id
                """);
        sql.append(" where true");
        if(searching) {
            params.addValue("search",f.search().strip());
            sql.append("""
                     and position(lower(:search) in lower(concat_ws(' ',coalesce(e.title,t.title),
                        case when e.id is not null then e.memo else t.memo end,
                        e."counterpartyText",t.counterparty_text,src.display_name,dest.display_name)))>0
                    """);
        }
        if(categories) {
            if(bucket==null) sql.append(" and e.id is not null");
            String field=bucket==null?"e.\"categoryId\"":"c.chart_category";
            var predicates=new ArrayList<String>();
            if(Boolean.TRUE.equals(f.uncategorized())) predicates.add(field+" is null");
            if(f.categoryIds()!=null) {
                UUID[] categoriesFilter=ids(f.categoryIds());
                if(categoriesFilter.length>0) {
                    params.addValue("tableCategories",Arrays.asList(categoriesFilter));
                    predicates.add(field+" in (:tableCategories)");
                } else predicates.add("false");
            }
            sql.append(" and (").append(String.join(" or ",predicates)).append(")");
        }
        sql.append(") ");
        var named=new NamedParameterJdbcTemplate(db);
        String selection=f.baseDirection()==null?"true":"direction=:direction";
        if(f.baseDirection()!=null) params.addValue("direction",f.baseDirection());
        var summary=named.queryForMap(sql+"""
                select count(*) filter(where %s) as total, coalesce(sum(contribution) filter(where %s),0) as amount,
                       count(*) as all_rows, count(*) filter(where direction='INCOME') as income,
                       count(*) filter(where direction='EXPENSE') as expense,
                       count(*) filter(where direction='TRANSFER') as transfer
                from matching
                """.formatted(selection,selection),params);
        String order=autoEstimated?"cash_amount desc,occurred_at desc,id":"occurred_at desc,id";
        String pageOrder=autoEstimated?"p.cash_amount desc,p.occurred_at desc,p.id":"p.occurred_at desc,p.id";
        var items=named.queryForList(sql+"""
                , page as (select * from matching where %s order by %s limit :limit offset :offset)
                select t.*, %s, p.contribution as "contributionAmount", p.chart_category as "contributionCategoryId"
                from page p join money_transactions t on t.user_id=:owner and t.id=p.id
                %s order by %s
                """.formatted(selection,order,MoneyOwnerFinancialDecision.FIELDS,MoneyOwnerFinancialDecision.JOIN,pageOrder),params);
        clean(items);
        ledger.enrich(items,null,false);
        return new TablePage(items,number(summary,"total"),bucket==null&&!autoEstimated?null:(BigDecimal)summary.get("amount"),currency,
                Map.of("ALL",number(summary,"all_rows"),"INCOME",number(summary,"income"),
                        "EXPENSE",number(summary,"expense"),"TRANSFER",number(summary,"transfer")));
    }

    private static long number(Map<String,Object> row,String key) {
        return ((Number)row.get(key)).longValue();
    }

    private static void clean(List<Map<String,Object>> items) {
        for(var row:items) {
            row.remove("user_id");
            row.replaceAll((key,value)->value instanceof Timestamp t?t.toInstant():value);
        }
    }

    public Map<String,Object> reviewCounts() {
        return reviewCounts(null,null);
    }

    public Map<String,Object> reviewCounts(LocalDate from, LocalDate to) {
        UUID owner=users.getCurrentUserId();
        require((from==null)==(to==null) && (from==null || !from.isAfter(to)),"조회 기간을 확인하세요.");
        Timestamp start=from==null?null:Timestamp.from(from.atStartOfDay(SEOUL).toInstant());
        Timestamp end=to==null?null:Timestamp.from(to.plusDays(1).atStartOfDay(SEOUL).toInstant());
        String range=from==null?"":" and t.occurred_at>=? and t.occurred_at<?";
        Object[] args=from==null?new Object[]{owner}:new Object[]{owner,start,end};
        var raw=MoneyGateZeroReview.counts(db,owner,start,end);
        String relation="("+MoneyOwnerFinancialDecision.RELATION+")";
        var fact=db.queryForMap("select count(*) filter(where "+relation+"='NONE' and t.meaning_state='UNRESOLVED') as unresolved,"
                +" count(*) filter(where "+relation+"<>'NONE') as followup,"
                +" coalesce(sum(t.amount) filter(where "+relation+"='NONE' and t.meaning_state='UNRESOLVED' and t.currency='KRW' and t.to_account_id is not null),0) as incoming,"
                +" coalesce(sum(t.amount) filter(where "+relation+"='NONE' and t.meaning_state='UNRESOLVED' and t.currency='KRW' and t.from_account_id is not null),0) as outgoing,"
                +" count(*) filter(where "+relation+"='LOAN_SPLIT_PENDING') as split_pending"+ACTIVE+range,args);
        long unresolved=number(fact,"unresolved"),followup=number(fact,"followup");
        long pending=number(raw,"PENDING_NOTIFICATION"),failed=number(raw,"FAILED_NOTIFICATION");
        // Linked notifications are absent from the Gate 0 counts. Financial lanes are mutually exclusive.
        return Map.of("total",pending+failed+unresolved+followup,"lanes",Map.of(
                "UNRESOLVED",unresolved,"FOLLOWUP",followup,"PENDING",pending,"FAILED",failed,
                "DEFERRED",number(raw,"DEFERRED"),"COMPLETED",number(raw,"COMPLETED")),
                "unresolvedMeaning",Map.of("count",unresolved,"incoming",fact.get("incoming"),"outgoing",fact.get("outgoing"),
                    "canonicalUnresolved",unresolved,"loanSplitPending",number(fact,"split_pending"),"currency","KRW"));
    }

    public Map<String,Object> review(Lane lane,int limit,int offset) {
        validatePage(limit,offset);
        UUID owner=users.getCurrentUserId();
        if(lane==Lane.FAILED) {
            String failures=" from money_command_outcomes where user_id=? and status='NOT_APPLIED'";
            return Map.of("total",db.queryForObject("select count(*)"+failures,Long.class,owner),
                    "items",db.queryForList("select request_id as id,command,result->>'reason' as reason,"
                            +"result->>'message' as message,created_at as \"occurredAt\""+failures
                            +" order by created_at desc,request_id limit ? offset ?",owner,limit,offset));
        }
        String relation="("+MoneyOwnerFinancialDecision.RELATION+")";
        String where=ACTIVE+(lane==Lane.FOLLOWUP?" and "+relation+"<>'NONE'":
                " and t.meaning_state='UNRESOLVED' and "+relation+"='NONE'");
        var result=page("",where,new ArrayList<>(List.of(owner)),limit,offset);
        var accounts=lane==Lane.UNRESOLVED?money.accounts():List.<MoneyTypes.MoneyAccount>of();
        for(var item:result.items()) {
            var reason=lane==Lane.FOLLOWUP?item.get("relationStatus"):
                    engine.classify(money.transaction((UUID)item.get("id")),accounts).reason();
            item.put("reviewReason",reason);
        }
        return result.asMap();
    }

    private record Page(List<Map<String,Object>> items,long total) {
        Map<String,Object> asMap(){return Map.of("items",items,"total",total);}
    }

    private Page page(String cte,String where,List<Object> args,int limit,int offset) {
        long total=db.queryForObject(cte+"select count(*)"+where,Long.class,args.toArray());
        args.add(limit); args.add(offset);
        var items=db.queryForList(cte+"select t.*,"+MoneyOwnerFinancialDecision.FIELDS+where
                +" order by t.occurred_at desc,t.id limit ? offset ?",args.toArray());
        enrichRows(items);
        return new Page(items,total);
    }

    private void enrichRows(List<Map<String,Object>> items) {
        clean(items);
        ledger.enrich(items,null);
    }

    private static void validatePage(int limit,int offset) {
        require(limit>=1 && limit<=50 && offset>=0 && offset<=10000,"조회 범위를 확인하세요.");
    }
    private static UUID[] ids(String value) {
        if(value.isBlank() || value.equals("none")) return new UUID[0];
        try {
            String[] parts=value.split(",",-1);
            require(parts.length<=200,"조회 항목이 너무 많습니다.");
            return Arrays.stream(parts).map(UUID::fromString).toArray(UUID[]::new);
        } catch(IllegalArgumentException ex){throw new InvalidRequestException("조회 식별자를 확인하세요.");}
    }
}
