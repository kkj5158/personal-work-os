package com.kafka.backend.money;

import com.kafka.backend.common.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import static com.kafka.backend.money.MoneyTypes.*;
import static com.kafka.backend.money.MoneyWebTypes.*;
import static com.kafka.backend.money.MoneyService.*;

/** Web meaning and analysis stay separate from immutable capture and canonical ledger facts. */
@Service
@Transactional
public class MoneyWebService {
 // PostgreSQL NUMERIC must never round through binary floating point.
 private static final ObjectMapper AGGREGATE_JSON=JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
 private final JdbcTemplate db;private final CurrentUserProvider users;private final MoneyService money;private final MoneyProductService product;private final ObjectMapper json;
 public MoneyWebService(JdbcTemplate db,CurrentUserProvider users,MoneyService money,MoneyProductService product,ObjectMapper json){this.db=db;this.users=users;this.money=money;this.product=product;this.json=json;}
 private UUID owner(){return users.getCurrentUserId();}
 private void lock(){db.queryForObject("select pg_advisory_xact_lock(hashtextextended(?,0))",Object.class,"money:"+owner());}
 private static void version(long actual,Long expected){if(expected==null||actual!=expected)throw new OptimisticLockConflictException("기록이 변경되었습니다. 다시 불러온 뒤 저장하세요.");}
 private static Object[] range(String from,String to){LocalDate a=LocalDate.parse(from),b=LocalDate.parse(to);require(!a.isAfter(b),"Start must precede end");return new Object[]{Timestamp.from(a.atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant()),Timestamp.from(b.plusDays(1).atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant())};}
 private List<Map<String,Object>> rows(String sql,Object... args){var rows=db.queryForList(sql,args);for(var row:rows)row.replaceAll((k,v)->v instanceof Timestamp t?t.toInstant():v);return rows;}
 private static String saving(String alias){return alias+".role in ('SAVINGS_GATEWAY','SAVINGS','PURPOSE_SAVINGS','PURPOSE_INSTALLMENT')";}

 public MoneyAccount inclusion(UUID id,AccountInclusion input){lock();var a=money.account(id);require(input!=null&&input.includeInAssets()!=null&&input.includeInStatistics()!=null,"Inclusion flags required");version(a.version(),input.expectedVersion());db.update("update money_accounts set include_in_assets=?,include_in_statistics=?,version=version+1,updated_at=now() where user_id=? and id=?",input.includeInAssets(),input.includeInStatistics(),owner(),id);return money.account(id);}

 private static String bookProjection(boolean v4,boolean cashBasis) {
  String type=v4&&!cashBasis?"case when t.type in ('REFUND','LOAN_RECEIPT') then 'INCOME' when t.type='LOAN_PAYMENT' then 'EXPENSE' else t.type end":"t.type";
  String state=v4?"(t.meaning_state='CONFIRMED' or (t.meaning_state='UNRESOLVED' and exists(select 1 from money_owner_financial_decisions sd where sd.user_id=t.user_id and sd.transaction_id=t.id and ((t.type='EXPENSE' and t.from_account_id is not null and t.to_account_id is null and sd.declared_type='LOAN_PAYMENT' and sd.relation_status='LOAN_SPLIT_PENDING') or (sd.semantic_category_id is not null and sd.declared_type='LOAN_RECEIPT' and sd.relation_status='LOAN_LINK_PENDING')))))":"t.meaning_state='CONFIRMED'";
  String provisional="t.meaning_state='UNRESOLVED' and t.observed_direction=t.type and not exists(select 1 from money_owner_financial_decisions od where od.user_id=t.user_id and od.transaction_id=t.id)";
  if(v4) state="("+state+" or ("+provisional+"))";
  String detail=v4?"coalesce((select sd.declared_type from money_read_financial_decisions sd where sd.user_id=t.user_id and sd.transaction_id=t.id and (t.meaning_state='UNRESOLVED' or sd.actor_id is null)),case when t.meaning_state='UNRESOLVED' then t.observed_direction else t.type end)":"t.type";
  String account=v4&&!cashBasis?"coalesce(t.from_account_id,t.to_account_id)":"coalesce(original.from_account_id,t.from_account_id,t.to_account_id)";
  String refund=v4 ? "coalesce((select p.category_id from money_v4_income_categories p where p.user_id=t.user_id and p.basis='REFUND' order by p.category_id limit 1),t.category_id)"
                  : "case when jsonb_exists(ob.overrides,'categoryId') then (ob.overrides->>'categoryId')::uuid else coalesce((op.defaults->>'categoryId')::uuid,original.category_id) end";
  String semanticCategory="(select sd.semantic_category_id from money_owner_financial_decisions sd where sd.user_id=t.user_id and sd.transaction_id=t.id)";
  String category=cashBasis ? "case when original.id is not null then case when jsonb_exists(ob.overrides,'categoryId') then (ob.overrides->>'categoryId')::uuid else coalesce((op.defaults->>'categoryId')::uuid,original.category_id) end when jsonb_exists(b.overrides,'categoryId') then (b.overrides->>'categoryId')::uuid else coalesce((rp.defaults->>'categoryId')::uuid,t.category_id) end"
                     : v4 ? "case when b.overrides->>'categoryId' is not null then (b.overrides->>'categoryId')::uuid when "+semanticCategory+" is not null then "+semanticCategory+" when jsonb_exists(b.overrides,'categoryId') then null when t.type='REFUND' then " + refund + " else coalesce((rp.defaults->>'categoryId')::uuid,t.category_id) end"
                     : "case when t.type='REFUND' and original.id is not null then " + refund + " when jsonb_exists(b.overrides,'categoryId') then (b.overrides->>'categoryId')::uuid else coalesce((rp.defaults->>'categoryId')::uuid,t.category_id) end";
  String eligible=v4?"t.type in ('INCOME','EXPENSE','REFUND','LOAN_PAYMENT','LOAN_RECEIPT')":"(t.type in ('INCOME','EXPENSE') or (t.type='REFUND' and original.id is not null))";
  String amount=cashBasis?"t.amount":"case when jsonb_exists(b.overrides,'amount') then (b.overrides->>'amount')::numeric else t.amount end";
  String occurredAt=cashBasis?"t.occurred_at":"case when jsonb_exists(b.overrides,'occurredAt') then (b.overrides->>'occurredAt')::timestamptz else t.occurred_at end";
  return """
  with effective as (
   select t.id,t.currency,case when %s then 'PROVISIONAL' else 'CONFIRMED' end as "interpretationStatus",coalesce(to_jsonb(t)->>'occurrence_precision','SECOND') as "occurrencePrecision",%s as "financialType",%s as type,t.version as "transactionVersion",coalesce(b.version,0) as version,coalesce(rp.version,0) as "projectionVersion",
    coalesce(rp.defaults,'{}'::jsonb)::text as "ruleDefaults",
    coalesce(cs.version,0) as "classificationVersion",cs.origin as "classificationOrigin",cs.event_id as "classificationEventId",coalesce(cs.direct_protected,false) as "directProtected",coalesce(cs.future_reference_excluded,false) as "futureReferenceExcluded",cj.status as "classificationJobStatus",cj.result::text as "classificationJobResult",ce.created_at as "classificationAt",ce.evidence->>'reason' as "classificationReason",
    mi.id as "merchantIdentityId",coalesce(ml.version,0) as "merchantLinkVersion",mi.name as "merchantIdentityName",mi.region as "merchantIdentityRegion",coalesce(mi.version,0) as "merchantIdentityVersion",
    coalesce(rp.evidence,'{}'::jsonb)::text as "ruleEvidence",
    coalesce((select jsonb_agg(s.raw_event_id order by s.raw_event_id) from money_transaction_sources s where s.user_id=t.user_id and s.transaction_id=t.id),'[]'::jsonb)::text as "sourceRawEventIds",
    case when t.type='REFUND' then original.occurred_at else t.occurred_at end as "trackingAt",
    case when t.type='REFUND' then original.from_account_id else coalesce(t.from_account_id,t.to_account_id) end as "historicalTrackingAccount",
    case when t.type in ('INCOME','LOAN_RECEIPT') then 'INCOME' else 'EXPENSE' end as "trackingKind",
    %s as "trackingAccountId",
    coalesce(b.overrides,'{}'::jsonb)::text as overrides,
    jsonb_build_object('title',coalesce(t.title,coalesce(f.display_name,t.counterparty_text,'외부')||' → '||coalesce(d.display_name,t.counterparty_text,'외부')),
      'memo',t.memo,'categoryId',t.category_id,'amount',t.amount,'accountId',coalesce(t.from_account_id,t.to_account_id),
      'counterpartyText',t.counterparty_text,'occurredAt',t.occurred_at,'excluded',false)::text as source,
    coalesce(nullif(btrim(b.overrides->>'title'),''),nullif(btrim(rp.defaults->>'title'),''),nullif(btrim(t.title),''),
      coalesce(f.display_name,nullif(btrim(t.counterparty_text),''),'외부')||' → '||coalesce(d.display_name,nullif(btrim(t.counterparty_text),''),'외부')) as title,
    case when jsonb_exists(b.overrides,'memo') then b.overrides->>'memo' else coalesce(rp.defaults->>'memo',t.memo) end as memo,
    %s as "categoryId",
    case when original.id is not null then case when jsonb_exists(ob.overrides,'categoryId')
      then (ob.overrides->>'categoryId')::uuid else coalesce((op.defaults->>'categoryId')::uuid,original.category_id) end
    end as "originalCategoryId",
    %s as amount,
    case when jsonb_exists(b.overrides,'accountId') then (b.overrides->>'accountId')::uuid else coalesce(t.from_account_id,t.to_account_id) end as "accountId",
    case when jsonb_exists(b.overrides,'counterpartyText') then b.overrides->>'counterpartyText' else t.counterparty_text end as "counterpartyText",
    %s as "occurredAt",
    coalesce((b.overrides->>'excluded')::boolean,false) as excluded,t.refund_of as "refundOf"
   from money_transactions t
   left join money_transactions original on original.user_id=t.user_id and original.id=t.refund_of
   left join money_bookkeeping_overrides ob on ob.user_id=t.user_id and ob.transaction_id=original.id and ob.slot=0
   left join money_rule_projections op on op.user_id=t.user_id and op.transaction_id=original.id
   left join money_rule_projections rp on rp.user_id=t.user_id and rp.transaction_id=t.id
   left join money_classification_state cs on cs.user_id=t.user_id and cs.transaction_id=t.id
   left join money_classification_events ce on ce.user_id=cs.user_id and ce.id=cs.event_id
   left join money_classification_jobs cj on cj.user_id=t.user_id and cj.transaction_id=t.id
   left join money_ai_transaction_merchants ml on ml.user_id=t.user_id and ml.transaction_id=t.id
   left join lateral (select candidate.* from (select m.*,count(*) over() as matches from money_ai_merchants m where m.user_id=t.user_id and (m.id=ml.merchant_id or ml.transaction_id is null and (lower(m.descriptor)=lower(t.counterparty_text) or exists(select 1 from jsonb_array_elements_text(m.aliases) a where lower(a)=lower(t.counterparty_text))))) candidate where matches=1) mi on true
   left join money_bookkeeping_overrides b on b.user_id=t.user_id and b.transaction_id=t.id and b.slot=0
   left join money_accounts f on f.user_id=t.user_id and f.id=t.from_account_id
   left join money_accounts d on d.user_id=t.user_id and d.id=t.to_account_id
   where t.user_id=? and %s and t.excluded=false and t.merged_into is null and %s
  """.formatted(provisional,detail,type,account,category,amount,occurredAt,state,eligible);
 }
 private static final String BOOK_PROJECTION=bookProjection(false,false);
 private static final String V4_METRIC_BOOK=bookProjection(true,true)+") ";
 static final String V4_BOOK=bookProjection(true,false)+") ";
 static final String TABLE_BOOK = bookProjection(true,false).replace("with effective as", ", effective as")
     .replace("t.user_id=?", "t.user_id=:owner and t.id in (select id from candidates)") + ") ";
 static final String BOOK_BASE=BOOK_PROJECTION+" and coalesce(f.include_in_statistics,true) and coalesce(d.include_in_statistics,true)) ";
 static final String ACCOUNT_LEDGER_BOOK_BASE=BOOK_PROJECTION+") ";
 static final String TRACKED_BOOK_ACCOUNT="""
    exists(select 1 from money_tracking_accounts ta join money_accounts a on a.id=ta.account_id and a.user_id=ta.user_id
      where ta.user_id=? and ta.kind=case when effective.type='INCOME' then 'INCOME' else 'EXPENSE' end
        and not a.archived and ta.account_id=effective."trackingAccountId")
    """;
 static final String HISTORICAL_BOOK_ACCOUNT="""
    money_tracked_at(?,effective."historicalTrackingAccount",effective."trackingKind",effective."trackingAt") is true
    """;
 /** Bounds come from the complete effective projection, including owner date overrides. */
 @Transactional(readOnly=true) public Map<String,Object> bookkeepingAllPeriods(String kind,String search,int limit,int offset,boolean includeExcluded,String accountIds,String categoryIds,BigDecimal minAmount,BigDecimal maxAmount,String classificationState,String classificationOrigin,String currency) {
  var bounds=db.queryForMap(BOOK_BASE+"select coalesce(min((\"occurredAt\" at time zone 'Asia/Seoul')::date),current_date)::text first,coalesce(max((\"occurredAt\" at time zone 'Asia/Seoul')::date),current_date)::text last from effective",owner());
  return bookkeeping(bounds.get("first").toString(),bounds.get("last").toString(),kind,search,limit,offset,includeExcluded,accountIds,categoryIds,minAmount,maxAmount,classificationState,classificationOrigin,currency);
 }
 @SuppressWarnings("unchecked") Map<String,Object> decodeBook(Map<String,Object> row){row.put("sourceRawEventIds",json.readValue((String)row.get("sourceRawEventIds"),List.class));row.put("overrides",json.readValue((String)row.get("overrides"),Map.class));row.put("source",AGGREGATE_JSON.readValue((String)row.get("source"),Map.class));row.put("ruleDefaults",json.readValue((String)row.get("ruleDefaults"),Map.class));row.put("ruleEvidence",json.readValue((String)row.get("ruleEvidence"),Map.class));return row;}
 @Transactional(readOnly=true) public Map<String,Object> bookkeeping(String from,String to,String kind,String search,int limit,int offset,boolean includeExcluded){
  return bookkeeping(from,to,kind,search,limit,offset,includeExcluded,null,null,null,null);
 }
 @Transactional(readOnly=true) public Map<String,Object> bookkeeping(String from,String to,String kind,String search,int limit,int offset,boolean includeExcluded,String accountIds,String categoryIds,BigDecimal minAmount,BigDecimal maxAmount){return bookkeeping(from,to,kind,search,limit,offset,includeExcluded,accountIds,categoryIds,minAmount,maxAmount,"ALL",null);}
 @Transactional(readOnly=true) public Map<String,Object> bookkeeping(String from,String to,String kind,String search,int limit,int offset,boolean includeExcluded,String accountIds,String categoryIds,BigDecimal minAmount,BigDecimal maxAmount,String classificationState,String classificationOrigin){
  return bookkeeping(from,to,kind,search,limit,offset,includeExcluded,accountIds,categoryIds,minAmount,maxAmount,classificationState,classificationOrigin,null);
 }
 @Transactional(readOnly=true) public Map<String,Object> bookkeeping(String from,String to,String kind,String search,int limit,int offset,boolean includeExcluded,String accountIds,String categoryIds,BigDecimal minAmount,BigDecimal maxAmount,String classificationState,String classificationOrigin,String currency){
  return bookkeeping(from,to,kind,search,limit,offset,includeExcluded,accountIds,categoryIds,minAmount,maxAmount,classificationState,classificationOrigin,currency,false);
 }
 @Transactional(readOnly=true) public Map<String,Object> bookkeeping(String from,String to,String kind,String search,int limit,int offset,boolean includeExcluded,String accountIds,String categoryIds,BigDecimal minAmount,BigDecimal maxAmount,String classificationState,String classificationOrigin,String currency,boolean ordinarySpending){
  return bookkeeping(from,to,kind,search,limit,offset,includeExcluded,accountIds,categoryIds,minAmount,maxAmount,classificationState,classificationOrigin,currency,ordinarySpending,false);
 }
 @Transactional(readOnly=true) public Map<String,Object> bookkeeping(String from,String to,String kind,String search,int limit,int offset,boolean includeExcluded,String accountIds,String categoryIds,BigDecimal minAmount,BigDecimal maxAmount,String classificationState,String classificationOrigin,String currency,boolean ordinarySpending,boolean bookkeepingScope){
  return bookkeeping(from,to,kind,search,limit,offset,includeExcluded,accountIds,categoryIds,minAmount,maxAmount,classificationState,classificationOrigin,currency,ordinarySpending,bookkeepingScope,false);
 }
 @Transactional(readOnly=true) public Map<String,Object> bookkeeping(String from,String to,String kind,String search,int limit,int offset,boolean includeExcluded,String accountIds,String categoryIds,BigDecimal minAmount,BigDecimal maxAmount,String classificationState,String classificationOrigin,String currency,boolean ordinarySpending,boolean bookkeepingScope,boolean metricDrilldown){
  return bookkeeping(from,to,kind,search,limit,offset,includeExcluded,accountIds,categoryIds,minAmount,maxAmount,classificationState,classificationOrigin,currency,ordinarySpending,bookkeepingScope,metricDrilldown,false);
 }
 @Transactional(readOnly=true) public Map<String,Object> bookkeeping(String from,String to,String kind,String search,int limit,int offset,boolean includeExcluded,String accountIds,String categoryIds,BigDecimal minAmount,BigDecimal maxAmount,String classificationState,String classificationOrigin,String currency,boolean ordinarySpending,boolean bookkeepingScope,boolean metricDrilldown,boolean v4){
  return queryBookkeeping(from,to,kind,search,limit,offset,includeExcluded,accountIds,categoryIds,minAmount,maxAmount,classificationState,classificationOrigin,currency,bookkeepingScope,metricDrilldown,v4,false);
 }
 @Transactional(readOnly=true) public Map<String,Object> metricBookkeeping(String from,String to,String kind,String search,int limit,int offset,String accountIds,String categoryIds,BigDecimal minAmount,BigDecimal maxAmount,String classificationState,String classificationOrigin,String currency,boolean excludeEstimated){
  return queryBookkeeping(from,to,kind,search,limit,offset,false,accountIds,categoryIds,minAmount,maxAmount,classificationState,classificationOrigin,currency,true,true,true,excludeEstimated);
 }
 private Map<String,Object> queryBookkeeping(String from,String to,String kind,String search,int limit,int offset,boolean includeExcluded,String accountIds,String categoryIds,BigDecimal minAmount,BigDecimal maxAmount,String classificationState,String classificationOrigin,String currency,boolean bookkeepingScope,boolean metricDrilldown,boolean v4,boolean excludeEstimated){
  require(classificationState!=null&&Set.of("ALL","RECENT_AUTO","UNCLASSIFIED","WORK_NEEDED","READY","ERRORS").contains(classificationState),"분류 상태를 확인해 주세요.");
  page(limit,offset);var query=bookQuery(from,to,kind,search,includeExcluded,accountIds,categoryIds,minAmount,maxAmount,classificationState,classificationOrigin,bookkeepingScope,metricDrilldown);String filter=query.filter();Object[] args=query.parameters();
  if(metricDrilldown){
   require(bookkeepingScope && currency!=null,"집계 거래표의 기간과 통화를 확인하세요.");
   var dates=range(from,to);
   var params=new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("owner",owner())
      .addValue("start",dates[0]).addValue("end",dates[1]).addValue("currency",currency)
      .addValue("bucket",kind.equals("INCOME")?"I":"E");
   var scoped=new ArrayList<>(Arrays.asList(args));
   filter+=MoneyV4ReadService.bookMembership(params,scoped,excludeEstimated);
   args=scoped.toArray();
  }
  // The legacy ordinarySpending flag is accepted; every projection now excludes repayments.
  String base=metricDrilldown?V4_METRIC_BOOK:v4?V4_BOOK:bookkeepingScope?ACCOUNT_LEDGER_BOOK_BASE:BOOK_BASE;
  if(currency!=null){require(currency.matches("[A-Z]{3}"),"통화를 확인하세요.");filter+=" and currency=?";var scoped=new ArrayList<>(Arrays.asList(args));scoped.add(currency);args=scoped.toArray();}
  var summary=rows(base+"select count(*) count,string_agg(distinct currency,',') currencies,coalesce(sum(case when type='REFUND' then -amount else amount end),0) total"+filter,args).getFirst();
  var currencies=summary.get("currencies")==null?List.<String>of():Arrays.asList(summary.get("currencies").toString().split(","));boolean unsupported=currency==null&&currencies.stream().anyMatch(c->!"KRW".equals(c));summary.put("currencies",currencies);if(unsupported)summary.put("total",null);
  var listArgs=new ArrayList<>(Arrays.asList(args));listArgs.add(limit);listArgs.add(offset);
  var items=rows(base+"select *"+filter+" order by "+(classificationState.equals("RECENT_AUTO")?"\"classificationAt\" desc nulls last,":"")+"\"occurredAt\" desc,id limit ? offset ?",listArgs.toArray()).stream().map(this::decodeBook).toList();
  var composition=unsupported?List.<Map<String,Object>>of():rows(base+"select \"categoryId\",\"counterpartyText\",coalesce(sum(case when type='REFUND' then -amount else amount end),0) amount,count(*) count"+filter+" group by \"categoryId\",\"counterpartyText\" order by amount desc",args);
  var trend=unsupported?List.<Map<String,Object>>of():rows(base+"select to_char(\"occurredAt\" at time zone 'Asia/Seoul','YYYY-MM-DD') as \"day\",sum(case when type='REFUND' then -amount else amount end) amount"+filter+" group by \"day\" order by \"day\"",args);
  return Map.of("items",items,"total",summary.get("count"),"summary",summary,"composition",composition,"trend",trend,"currencies",currencies,"hasMixedCurrencies",unsupported,"analyticsUnavailable",unsupported);
 }
 private static final String PENDING_DRAFT="exists(select 1 from money_classification_drafts wd where wd.transaction_id=effective.id and wd.status not in ('SAVED','EXCLUDED'))";
 private static final String ISSUE="exists(select 1 from money_recommendation_items wi join money_recommendation_runs wr on wr.id=wi.run_id and wr.user_id=wi.user_id where wi.transaction_id=effective.id and wr.status<>'PREVIEW_REQUIRED' and wi.status in ('FAILED_KNOWN','STALE_CONFLICT','EXTERNAL_OUTCOME_UNKNOWN','RUNNING','QUEUED','BUDGET_WAIT')) or exists(select 1 from money_recommendation_save_items ws where ws.transaction_id=effective.id and ws.status in ('FAILED_KNOWN','STALE_CONFLICT','OUTCOME_UNKNOWN','QUEUED'))";
 /** Calendar is a complete dated read of the very same ledger projection and filter predicates. */
 @Transactional(readOnly=true) public Map<String,Object> calendarLedger(String month,String kind,String accountIds,String categoryIds){
  var selected=YearMonth.parse(month);var first=selected.atDay(1);var last=selected.atEndOfMonth();
  var result=new LinkedHashMap<String,Object>(bookkeeping(first.toString(),last.toString(),kind,null,1,0,false,accountIds,categoryIds,null,null));
  var query=bookQuery(first.toString(),last.toString(),kind,null,false,accountIds,categoryIds,null,null,"ALL",null,false,false);
  result.put("items",rows(BOOK_BASE+"select *"+query.filter()+" order by \"occurredAt\",id",query.parameters()).stream().map(this::decodeBook).toList());
  @SuppressWarnings("unchecked") var summary=new LinkedHashMap<String,Object>((Map<String,Object>)result.get("summary"));
  var counts=rows(BOOK_BASE+"select count(*) filter(where type='REFUND') as \"refundCount\",count(*) filter(where type<>'REFUND') as \"transactionCount\",count(distinct (\"occurredAt\" at time zone 'Asia/Seoul')::date) filter(where type='EXPENSE') as \"spendingDayCount\",count(distinct (\"occurredAt\" at time zone 'Asia/Seoul')::date) filter(where type='INCOME') as \"incomeDayCount\""+query.filter(),query.parameters()).getFirst();
  summary.putAll(counts);var today=LocalDate.now(ZoneId.of("Asia/Seoul"));int days=selected.isBefore(YearMonth.from(today))?selected.lengthOfMonth():selected.equals(YearMonth.from(today))?today.getDayOfMonth():0;
  summary.put("averageDailySpending",days==0||summary.get("total")==null?null:((BigDecimal)summary.get("total")).divide(BigDecimal.valueOf(days),0,java.math.RoundingMode.HALF_UP));
  result.put("summary",summary);return result;
 }
 private record BookQuery(String filter,Object[] parameters){}
 /** Count and row reads share the same effective projection, predicates, binds and validation. */
 private BookQuery bookQuery(String from,String to,String kind,String search,boolean includeExcluded,String accountIds,String categoryIds,BigDecimal minAmount,BigDecimal maxAmount,String classificationState,String classificationOrigin,boolean bookkeepingScope,boolean metricDrilldown){
  MoneyWebRevisionService.amountRange(minAmount,maxAmount);require(Set.of("EXPENSE","INCOME").contains(kind),"Bookkeeping view must be EXPENSE or INCOME");var dates=range(from,to);text(search,200,false,"Search");
  String filter=" from effective where \"occurredAt\">=? and \"occurredAt\"<? and "+(kind.equals("INCOME")?"type='INCOME'":"type in ('EXPENSE','REFUND')")+(includeExcluded?"":" and not excluded")+" and position(lower(?) in lower(coalesce(title,'')||' '||coalesce(memo,'')||' '||coalesce(\"counterpartyText\",'')))>0";
  var parameters=new ArrayList<Object>(Arrays.asList(owner(),dates[0],dates[1],search==null?"":search));
  if(!metricDrilldown){filter+=" and "+HISTORICAL_BOOK_ACCOUNT;parameters.add(owner());}
  if(classificationState.equals("UNCLASSIFIED"))filter+=" and \"categoryId\" is null";if(classificationState.equals("RECENT_AUTO"))filter+=" and \"classificationOrigin\" in ('AI','APPROVED_RULE','DIRECT_REFERENCE')";

  String choice="exists(select 1 from money_classification_choices wc where wc.transaction_id=effective.id)";
  if(classificationState.equals("READY"))filter+=" and "+PENDING_DRAFT;
  if(classificationState.equals("ERRORS"))filter+=" and ("+ISSUE+")";
  if(classificationState.equals("WORK_NEEDED"))filter+=" and (\"categoryId\" is null or (not \"directProtected\" and coalesce(\"classificationOrigin\",'') not in ('DIRECT','CONFIRMED') and (\"classificationOrigin\" in ('AI','APPROVED_RULE','DIRECT_REFERENCE') or (overrides::jsonb->>'categoryId' is null and source::jsonb->>'categoryId' is null))) or "+PENDING_DRAFT+" or "+choice+" or "+ISSUE+")";
  if(classificationOrigin!=null){var origins=new LinkedHashSet<>(Arrays.asList(classificationOrigin.split(",")));require(!origins.isEmpty()&&origins.stream().allMatch(Set.of("DIRECT","CONFIRMED","DIRECT_REFERENCE","APPROVED_RULE","AI")::contains),"분류 출처를 확인해 주세요.");filter+=" and \"classificationOrigin\"=any(?)";parameters.add(origins.toArray(new String[0]));}
  filter+=bookFilter(parameters,accountIds,bookkeepingScope?"trackingAccountId":"accountId");filter+=bookFilter(parameters,categoryIds,"categoryId");
  if(minAmount!=null){require(minAmount.signum()>=0,"Minimum must be nonnegative");filter+=" and amount>=?";parameters.add(minAmount);}
  if(maxAmount!=null){require(maxAmount.signum()>=0&&(minAmount==null||maxAmount.compareTo(minAmount)>=0),"Invalid amount range");filter+=" and amount<=?";parameters.add(maxAmount);}
  return new BookQuery(filter,parameters.toArray());
 }
 @Transactional(readOnly=true) Map<String,Object> bookkeepingStatusCounts(String from,String to,String kind,String search,boolean includeExcluded,String accountIds,String categoryIds,BigDecimal minAmount,BigDecimal maxAmount,String classificationOrigin){
  var query=bookQuery(from,to,kind,search,includeExcluded,accountIds,categoryIds,minAmount,maxAmount,"ALL",classificationOrigin,false,false);
  return new LinkedHashMap<>(db.queryForMap(BOOK_BASE+"select count(*) as \"ALL\",count(*) filter(where \"categoryId\" is null) as \"UNCLASSIFIED\",count(*) filter(where "+PENDING_DRAFT+") as \"READY\",count(*) filter(where "+ISSUE+") as \"ERRORS\""+query.filter(),query.parameters()));
 }
 private String bookFilter(List<Object> args,String values,String column){
  if(values==null)return "";if(values.isBlank()||values.equals("none"))return " and false";
  var ids=new LinkedHashSet<>(Arrays.asList(values.split(",")));require(ids.size()<=200,"Too many filters");
  var clauses=new ArrayList<String>();
  for(String id:ids){
   if(column.equals("categoryId")&&id.equals("uncategorized")){clauses.add("\"categoryId\" is null");continue;}
   boolean direct=column.equals("categoryId")&&id.startsWith("direct:");UUID key=uuid(direct?id.substring(7):id);
   if(column.equals("categoryId")&&!direct){clauses.add("\"categoryId\" in (select c.id from money_categories c where c.user_id=? and (c.id=? or c.parent_id=?))");args.add(owner());args.add(key);args.add(key);}
   else {clauses.add("\""+column+"\"=?");args.add(key);}
  }
  return " and ("+String.join(" or ",clauses)+")";
 }
 @Transactional(readOnly=true) Map<String,Object> v4Book(UUID id,boolean tracked){
  String filter=tracked?" AND "+HISTORICAL_BOOK_ACCOUNT:"";
  Object[] args=tracked?new Object[]{owner(),id,owner()}:new Object[]{owner(),id};
  var result=rows(V4_BOOK+"select * from effective where id=?"+filter,args);
  if(result.isEmpty())throw new ResourceNotFoundException("가계부 거래를 찾을 수 없습니다.");
  return decodeBook(result.getFirst());
 }
 /** Explicit owner category editing in the account ledger does not opt an account into statistics. */
 @Transactional(readOnly=true) Map<String,Object> accountLedgerBookkeepingRow(UUID id){var result=rows(V4_BOOK+"select * from effective where id=? and \"financialType\" in ('EXPENSE','INCOME','REFUND','LOAN_PAYMENT','LOAN_RECEIPT')",owner(),id);if(result.isEmpty())throw new ResourceNotFoundException("계좌 거래장의 확정 소비·수입 거래가 필요합니다.");var book=decodeBook(result.getFirst());book.put("accountLedgerScope",true);return book;}
 @Transactional(readOnly=true) public Map<String,Object> bookkeepingRow(UUID id){var result=rows(BOOK_BASE+"select * from effective where id=?",owner(),id);if(result.isEmpty())throw new ResourceNotFoundException("Bookkeeping row not found");return decodeBook(result.getFirst());}
 @Transactional(readOnly=true) public Map<String,Object> trackedBookkeepingRow(UUID id){
  var result=rows(ACCOUNT_LEDGER_BOOK_BASE+"select * from effective where id=? and "+TRACKED_BOOK_ACCOUNT,owner(),id,owner());
  if(result.isEmpty())throw new ResourceNotFoundException("Bookkeeping row not found");
  return decodeBook(result.getFirst());
 }
 /** The shared direct editor also serves explicitly tracked accounts excluded from global analytics. */
 @Transactional(readOnly=true) Map<String,Object> editableBookkeepingRow(UUID id){
  var result=rows(BOOK_BASE+"select * from effective where id=?",owner(),id);
  return result.isEmpty()?trackedBookkeepingRow(id):decodeBook(result.getFirst());
 }
 public Map<String,Object> saveBookkeeping(UUID id,BookkeepingEdit input){lock();require(input!=null&&input.overrides()!=null,"Overrides required");var source=money.transaction(id);var old=editableBookkeepingRow(id);return saveVerifiedBookkeeping(id,input,old,source.type());}
 /** Item-transaction local reuse: caller holds the owner lock and has just validated this owned projection. */
 Map<String,Object> saveVerifiedBookkeeping(UUID id,BookkeepingEdit input,Map<String,Object> old,TransactionType type){version(((Number)old.get("transactionVersion")).longValue(),input.expectedTransactionVersion());version(((Number)old.get("version")).longValue(),input.expectedVersion());
  if(input.expectedProjectionVersion()!=null)version(((Number)old.get("projectionVersion")).longValue(),input.expectedProjectionVersion());
  var o=input.overrides();require(o.keySet().stream().allMatch(Set.of("title","memo","categoryId","amount","accountId","counterpartyText","occurredAt","excluded")::contains),"Unknown bookkeeping field");
  for(String key:List.of("title","memo","counterpartyText"))if(o.containsKey(key)){require(o.get(key)==null||o.get(key) instanceof String,"Text field required");text((String)o.get(key),key.equals("title")?240:key.equals("memo")?2000:500,key.equals("title"),key);}
  if(o.containsKey("amount")){require(o.get("amount") instanceof Number,"Amount required");amount(new BigDecimal(o.get("amount").toString()));}
  if(o.containsKey("accountId")){var a=money.account(uuid(o.get("accountId")));require(!a.archived(),"Account archived");}
  if(o.containsKey("categoryId")&&o.get("categoryId")!=null){var category=uuid(o.get("categoryId"));boolean retained=category.toString().equals(Objects.toString(old.get("categoryId"),""));require(Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from money_categories c left join money_categories p on p.id=c.parent_id and p.user_id=c.user_id where c.user_id=? and c.id=? and (? or (not c.archived and not coalesce(p.archived,false))))",Boolean.class,owner(),category,retained)),"Owned active category required");require(Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from money_categories where user_id=? and id=? and kind=?)",Boolean.class,owner(),category,type==TransactionType.INCOME?"INCOME":"EXPENSE")),"카테고리 유형이 가계부와 다릅니다.");}
  if(o.containsKey("occurredAt")){require(o.get("occurredAt") instanceof String,"Time required");Instant.parse((String)o.get("occurredAt"));}
  if(o.containsKey("excluded"))require(o.get("excluded") instanceof Boolean,"Excluded must be boolean");
  db.update("insert into money_bookkeeping_overrides(id,user_id,transaction_id,overrides,version) values(?,?,?,cast(? as jsonb),1) on conflict(user_id,transaction_id,slot) do update set overrides=excluded.overrides,version=money_bookkeeping_overrides.version+1,updated_at=now()",UUID.randomUUID(),owner(),id,json.writeValueAsString(o));new MoneyMeaningService(db,users,json).audit(id,"BOOKKEEPING_OVERRIDE",old.get("overrides"),o);return Boolean.TRUE.equals(old.get("accountLedgerScope"))?accountLedgerBookkeepingRow(id):editableBookkeepingRow(id);
 }
 private static UUID uuid(Object value){try{return UUID.fromString(Objects.toString(value,""));}catch(IllegalArgumentException e){throw new InvalidRequestException("Valid identifier required");}}

 private Loan loanRow(ResultSet r, int n) throws SQLException {
  var repaymentTime = r.getTimestamp("latest_repayment_at");
  var latest = repaymentTime == null ? null
      : new ConfirmedRepayment(repaymentTime.toInstant(), r.getBigDecimal("latest_repayment_amount"));
  var loan = new Loan(r.getObject("id", UUID.class), r.getString("name"), r.getString("lender"),
      r.getString("type"), r.getBigDecimal("original_principal"), r.getBigDecimal("remaining_principal"),
      r.getBigDecimal("interest_rate"), r.getBigDecimal("monthly_payment"), (Integer) r.getObject("payment_day"),
      r.getObject("next_due_date", LocalDate.class), r.getObject("payment_account_id", UUID.class),
      r.getObject("start_date", LocalDate.class), r.getObject("maturity_date", LocalDate.class),
      r.getString("status"), r.getString("memo"), r.getLong("version"), r.getTimestamp("updated_at").toInstant(),
      r.getLong("linked_fact_count"), r.getLong("unresolved_allocation_count"), latest);
  for (var f : MoneyOverdraftSemantics.read(db, owner(), product)) {
   if (loan.id().equals(f.get("loan_id"))) {
    return loan.withFacility((BigDecimal) f.get("facility_limit"), (BigDecimal) f.get("usedPrincipal"),
        (Instant) f.get("asOf"));
   }
  }
  return loan;
 }

 private static final String LOAN_SELECT = """
     select l.*,
       (select count(*) from money_transactions t where t.user_id=l.user_id and t.loan_id=l.id) as linked_fact_count,
       (select count(*) from money_transactions t where t.user_id=l.user_id and t.loan_id=l.id
          and t.type='LOAN_PAYMENT' and t.principal is null and not t.excluded and t.merged_into is null) as unresolved_allocation_count,
       latest.occurred_at as latest_repayment_at, latest.amount as latest_repayment_amount
     from money_loans l
     left join lateral (
       select t.occurred_at,t.amount from money_transactions t
       where t.user_id=l.user_id and t.loan_id=l.id and t.type='LOAN_PAYMENT'
         and t.principal is not null and not t.excluded and t.merged_into is null
       order by t.occurred_at desc,t.id desc limit 1
     ) latest on true
     """;

 @Transactional(readOnly=true)
 public List<Loan> loans() {
  return db.query(LOAN_SELECT + "where l.user_id=? and not l.deleted order by l.status,l.name,l.id", this::loanRow, owner());
 }

 @Transactional(readOnly=true)
 public Loan loan(UUID id) {
  var result = db.query(LOAN_SELECT + "where l.user_id=? and l.id=? and not l.deleted", this::loanRow, owner(), id);
  if (result.isEmpty()) throw new ResourceNotFoundException("Loan not found");
  return result.getFirst();
 }

 private static void nonnegative(BigDecimal value,boolean required){require(!required||value!=null,"Principal required");if(value!=null)require(value.signum()>=0&&value.stripTrailingZeros().scale()<=2&&value.compareTo(new BigDecimal("100000000000000000"))<0,"Invalid principal/payment");}
 public Loan saveLoan(UUID id,LoanInput v){lock();require(v!=null,"Loan required");if(id!=null){var old=loan(id);version(old.version(),v.expectedVersion());if(hasRepayments(id))require(v.remainingPrincipal()!=null&&old.remainingPrincipal().compareTo(v.remainingPrincipal())==0,"Correct a repayment fact instead of overwriting remaining principal");}text(v.name(),120,true,"Name");text(v.lender(),120,true,"Lender");text(v.type(),80,true,"Type");text(v.memo(),2000,false,"Memo");nonnegative(v.remainingPrincipal(),true);nonnegative(v.originalPrincipal(),false);nonnegative(v.monthlyPayment(),false);
  validateLoanStatus(v.status(), v.remainingPrincipal());
  validateLoanRate(v.interestRate());
  require(v.paymentDay()==null||(v.paymentDay()>=1&&v.paymentDay()<=31),"Payment day must be 1..31");require(v.startDate()==null||v.maturityDate()==null||!v.maturityDate().isBefore(v.startDate()),"Maturity precedes start");if(v.paymentAccountId()!=null)require(!money.account(v.paymentAccountId()).archived(),"Payment account archived");
  if(id==null){id=UUID.randomUUID();db.update("insert into money_loans(id,user_id,name,lender,type,remaining_principal) values(?,?,?,?,?,?)",id,owner(),v.name(),v.lender(),v.type(),v.remainingPrincipal());}
  db.update("update money_loans set name=?,lender=?,type=?,original_principal=?,remaining_principal=?,interest_rate=?,monthly_payment=?,payment_day=?,next_due_date=?,payment_account_id=?,start_date=?,maturity_date=?,status=?,memo=?,version=version+1,updated_at=now() where user_id=? and id=?",v.name(),v.lender(),v.type(),v.originalPrincipal(),v.remainingPrincipal(),v.interestRate(),v.monthlyPayment(),v.paymentDay(),v.nextDueDate(),v.paymentAccountId(),v.startDate(),v.maturityDate(),v.status(),v.memo(),owner(),id);return loan(id);
 }
 private static void validateLoanStatus(String status, BigDecimal remainingPrincipal) {
  require(status != null && Set.of("ACTIVE", "COMPLETED", "PAUSED", "INACTIVE").contains(status), "Loan status required");
  require(!"COMPLETED".equals(status) || remainingPrincipal.signum() == 0,
      "Completed loan requires zero remaining principal");
 }

 private static void validateLoanRate(BigDecimal rate) {
  require(rate == null || (rate.signum() >= 0 && rate.compareTo(BigDecimal.valueOf(100)) <= 0
      && rate.stripTrailingZeros().scale() <= 4), "Invalid interest rate");
 }

 public Loan updateLoanStatus(UUID id, LoanStatusInput input) {
  lock();
  var current = loan(id);
  version(current.version(), input.expectedVersion());
  validateLoanStatus(input.status(), current.remainingPrincipal());
  if (current.status().equals(input.status())) return current;
  db.update("update money_loans set status=?,version=version+1,updated_at=now() where user_id=? and id=?",
      input.status(), owner(), id);
  return loan(id);
 }

 public Loan updateLoanRate(UUID id, LoanRateInput input) {
  lock();
  var current = loan(id);
  version(current.version(), input.expectedVersion());
  var rate = input.interestRate();
  validateLoanRate(rate);
  if (rate == null ? current.interestRate() == null
      : current.interestRate() != null && rate.compareTo(current.interestRate()) == 0) return current;
  db.update("update money_loans set interest_rate=?,version=version+1,updated_at=now() where user_id=? and id=?",
      rate, owner(), id);
  return loan(id);
 }

 private boolean hasRepayments(UUID id){return Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from money_transactions where user_id=? and loan_id=?)",Boolean.class,owner(),id));}
 public void deleteLoan(UUID id,Long expected){lock();version(loan(id).version(),expected);require(!hasRepayments(id),"Loan has repayment history; use a lifecycle status instead");db.update("update money_loans set deleted=true,version=version+1,updated_at=now() where user_id=? and id=?",owner(),id);}

 @Transactional(readOnly=true) public Map<String,Object> overview(String from,String to){
  var dates=range(from,to);Object[] args={owner(),owner(),dates[0],dates[1]};
  var currencies=db.queryForList(MoneyAnalysis.FACTS+" select distinct currency from facts order by currency",String.class,args);boolean unsupported=currencies.stream().anyMatch(c->!c.equals("KRW"));
  if(unsupported)return Map.of("from",from,"to",to,"currencies",currencies,"hasMixedCurrencies",true,"analyticsUnavailable",true,"kpis",Map.of(),"composition",List.of(),"trend",List.of(),"flow",List.of(),"relationships",List.of());
  String unit=ChronoUnit.DAYS.between(LocalDate.parse(from),LocalDate.parse(to))>90?"month":"day";
  // One remote round trip and one materialized fact scan for all period analytics.
  String aggregate=MoneyAnalysis.FACTS+"""
    select 'kpis' section,row_to_json(x)::text value from
      (select coalesce(sum(income),0) income,coalesce(sum(consumption),0) consumption,coalesce(sum(savings),0) savings,
        count(*) filter(where unknown_savings_history) as "unknownSavingsHistoryCount",
        coalesce(sum(principal) filter(where type='LOAN_PAYMENT'),0) as "loanPrincipal",
        coalesce(sum(amount) filter(where type='LOAN_PAYMENT' and principal is null),0) as "unresolvedLoanPayments" from facts) x
    union all select 'trend',row_to_json(x)::text from
      (select to_char(date_trunc('%s',occurred_at at time zone 'Asia/Seoul'),'YYYY-MM-DD') as "day",
        sum(income) income,sum(consumption) consumption,sum(savings) savings from facts where type<>'LOAN_PAYMENT' group by 1 order by 1) x
    union all select 'composition',row_to_json(x)::text from
      (select type,category_id as "categoryId",counterparty_text as "counterpartyText",to_account_id as "toAccountId",
        sum(income) income,sum(consumption) consumption,sum(savings) savings from facts where type<>'LOAN_PAYMENT' group by 1,2,3,4) x
    union all select 'flow',row_to_json(x)::text from
      (select type,case when type='TRANSFER' then least(from_account_id,to_account_id) else from_account_id end as "fromAccountId",
        case when type='TRANSFER' then greatest(from_account_id,to_account_id) else to_account_id end as "toAccountId",
        case when type='TRANSFER' then null else counterparty_text end as "counterpartyText",
        sum(case when type='TRANSFER' and from_account_id>to_account_id then -amount else amount end) net,
        sum(amount) gross,count(*) count from facts group by 1,2,3,4 order by gross desc) x
    union all select 'relationships',row_to_json(x)::text from
      (select relation,sum(contribution) net,sum(abs(contribution)) gross,count(*) count,avg(abs(contribution)) average
        from relations group by relation order by relation) x
    """.formatted(unit);
  Map<String,List<Map<String,Object>>> aggregateRows=new HashMap<>();
  db.query(aggregate,r->{
    Map<String,Object> row=AGGREGATE_JSON.readValue(r.getString("value"),Map.class);
    for(String key:List.of("income","consumption","savings","loanPrincipal","unresolvedLoanPayments","net","gross","average"))if(row.get(key)!=null)row.put(key,new BigDecimal(row.get(key).toString()));
    if(row.get("count")!=null)row.put("count",((Number)row.get("count")).longValue());
    for(String key:List.of("categoryId","fromAccountId","toAccountId"))if(row.get(key)!=null)row.put(key,UUID.fromString(row.get(key).toString()));
    aggregateRows.computeIfAbsent(r.getString("section"),k->new ArrayList<>()).add(row);
  },args);
  var kpis=aggregateRows.get("kpis").getFirst();
  boolean savingsUnavailable=((Number)kpis.get("unknownSavingsHistoryCount")).longValue()>0;
  if(savingsUnavailable)kpis.put("savings",null);
  Instant now=Instant.now(),end=((Timestamp)dates[1]).toInstant().minusNanos(1);boolean historical=end.isBefore(now);
  var assets=product.accountBalances(historical?end:now);
  boolean known=assets.stream().filter(a->((MoneyAccount)a.get("account")).includeInAssets()).allMatch(a->((MoneyProductService.Balance)a.get("balance")).asOf()!=null);
  String balanceBasis=historical&&known?"PERIOD_END_CALCULATED":"LATEST_AVAILABLE";
  if(historical&&!known)assets=product.accountBalances(now);
  BigDecimal assetTotal=BigDecimal.ZERO;for(var a:assets)if(((MoneyAccount)a.get("account")).includeInAssets())assetTotal=assetTotal.add(((MoneyProductService.Balance)a.get("balance")).amount());
  var loanSummary=rows("select coalesce(sum(remaining_principal),0) amount,max(updated_at) as \"asOf\" from money_loans where user_id=? and not deleted",owner()).getFirst();
  var bankBalances=new HashMap<UUID,MoneyProductService.Balance>();for(var a:assets)bankBalances.put(((MoneyAccount)a.get("account")).id(),(MoneyProductService.Balance)a.get("balance"));var facilities=MoneyOverdraftSemantics.read(db,owner(),product,bankBalances);BigDecimal debt=MoneyOverdraftSemantics.debt((BigDecimal)loanSummary.get("amount"),facilities);for(var f:facilities)for(var a:assets)if(((MoneyAccount)a.get("account")).id().equals(f.get("account_id"))&&((MoneyAccount)a.get("account")).includeInAssets()){var balance=(MoneyProductService.Balance)a.get("balance");if(balance.asOf()!=null&&balance.amount().signum()<0)assetTotal=assetTotal.subtract(balance.amount());} kpis.put("overdraftFacilities",facilities);
  kpis.put("assets",assetTotal);kpis.put("loans",debt);kpis.put("netWorth",debt==null?null:assetTotal.subtract(debt));
  var trend=aggregateRows.getOrDefault("trend",List.of());
  var composition=aggregateRows.getOrDefault("composition",List.of());
  var flow=aggregateRows.getOrDefault("flow",List.of());
  Map<UUID,MoneyAccount> accounts=new HashMap<>();assets.forEach(a->{var acct=(MoneyAccount)a.get("account");accounts.put(acct.id(),acct);});
  for(var f:flow){if(((BigDecimal)f.get("net")).signum()<0){Object id=f.get("fromAccountId");f.put("fromAccountId",f.get("toAccountId"));f.put("toAccountId",id);f.put("net",((BigDecimal)f.get("net")).abs());}f.put("meaning",meaning((String)f.get("type"),accounts.get(f.get("fromAccountId")),accounts.get(f.get("toAccountId"))));}
  var result=new LinkedHashMap<String,Object>();result.put("from",from);result.put("to",to);result.put("currencies",currencies);result.put("hasMixedCurrencies",false);result.put("analyticsUnavailable",savingsUnavailable);result.put("unknownSavingsHistoryCount",kpis.get("unknownSavingsHistoryCount"));result.put("kpis",kpis);result.put("balances",assets);result.put("balanceBasis",balanceBasis);result.put("balanceAsOf",balanceBasis.equals("PERIOD_END_CALCULATED")?end:now);result.put("loanBasis","CURRENT_CONFIRMED_PRINCIPAL");result.put("loanAsOf",loanSummary.get("asOf"));result.put("unverifiedBalances",assets.stream().filter(a->((MoneyAccount)a.get("account")).includeInAssets()&&((MoneyProductService.Balance)a.get("balance")).asOf()==null).count());result.put("relationships",aggregateRows.getOrDefault("relationships",List.of()));result.put("flow",flow);result.put("composition",composition);result.put("trend",trend);return result;
 }
 @Transactional(readOnly=true) public Map<String,Object> flowDetail(String from,String to,String relation,int limit,int offset){return flowDetail(from,to,relation,limit,offset,null);}
 @Transactional(readOnly=true) public Map<String,Object> flowDetail(String from,String to,String relation,int limit,int offset,String pair){
  require(MoneyAnalysis.RELATIONS.contains(relation),"Unknown flow relationship");page(limit,offset);var dates=range(from,to);
  Object[] args={owner(),owner(),dates[0],dates[1],relation};
  String base=MoneyAnalysis.FACTS+", selected as (select * from relations where relation=?) ";
  var summary=rows(base+"select coalesce(sum(contribution),0) net,coalesce(sum(abs(contribution)),0) gross,count(*) count,coalesce(avg(abs(contribution)),0) average from selected",args).getFirst();
  var contributions=rows(base+"select from_account_id as \"fromAccountId\",to_account_id as \"toAccountId\",sum(contribution) net,sum(abs(contribution)) gross,count(*) count from selected group by 1,2 order by gross desc",args);
  var pageArgs=new ArrayList<Object>(Arrays.asList(args));String pairFilter="";
  if(pair!=null){var ids=pair.split(":");require(ids.length==2,"Invalid account relationship");for(String id:ids)if(!id.equals("external"))uuid(id);pairFilter=" where coalesce(from_account_id::text,'external')=? and coalesce(to_account_id::text,'external')=?";Collections.addAll(pageArgs,ids[0],ids[1]);}
  long evidenceTotal=pair==null?((Number)summary.get("count")).longValue():db.queryForObject(base+"select count(*) from selected"+pairFilter,Long.class,pageArgs.toArray());
  pageArgs.add(limit);pageArgs.add(offset);
  var evidence=rows(base+"select id,type,occurred_at as \"occurredAt\",from_account_id as \"fromAccountId\",to_account_id as \"toAccountId\",counterparty_text as \"counterpartyText\",title,category_id as \"categoryId\",amount,contribution,version,currency,memo,excluded,manual,refund_of as \"refundOf\" from selected"+pairFilter+" order by occurred_at desc,id limit ? offset ?",pageArgs.toArray());
  return Map.of("relation",relation,"summary",summary,"contributions",contributions,"items",evidence,"total",evidenceTotal);
 }
 static boolean savingRole(AccountRole r){return r==AccountRole.SAVINGS_GATEWAY||MoneyProductService.savings(r);}
 static String meaning(String type,MoneyAccount from,MoneyAccount to){return switch(type){case "INCOME"->"수입";case "EXPENSE"->"소비";case "REFUND"->"환불";case "LOAN_PAYMENT"->"대출 상환";case "LOAN_RECEIPT"->"대출 입금";default->{
  if(from==null||to==null)yield "계좌 재배분";
  if(!savingRole(from.role())&&savingRole(to.role()))yield "저축";
  if(savingRole(from.role())&&!savingRole(to.role()))yield "저축 회수";
  if(to.role()==AccountRole.PURPOSE_SAVINGS||to.role()==AccountRole.PURPOSE_INSTALLMENT)yield "목적별 저축 적립";
  if(to.role()==AccountRole.FIXED_SPENDING)yield "고정지출 자금 배분";
  if(to.role()==AccountRole.SPENDING)yield "생활비 자금 배분";
  yield "계좌 재배분";}};}
 public void deferReview(UUID id,Long expected){lock();var raw=money.notification(id);version(raw.processingVersion(),expected);require(raw.state()!=ProcessingState.PROCESSED,"Source resolved");db.update("update money_raw_notifications set review_deferred=true,processing_version=processing_version+1 where user_id=? and id=?",owner(),id);}
}
