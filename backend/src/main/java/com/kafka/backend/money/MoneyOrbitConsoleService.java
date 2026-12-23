package com.kafka.backend.money;

import com.kafka.backend.common.*;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import java.time.*;
import java.math.BigDecimal;
import java.util.*;
import static com.kafka.backend.money.MoneyService.require;
import static com.kafka.backend.orbit.OrbitMoneyRoutes.*;

/** Typed orchestration over canonical MONEY services, never a second financial ledger. */
@Service
public class MoneyOrbitConsoleService {
 private final CurrentUserProvider users;private final JdbcTemplate db;private final ObjectMapper json;
 private final MoneyService money;private final MoneyProductService product;private final MoneyWebService web;
 private final MoneyMeaningService meaning;private final MoneyClassificationService classification;
 private final MoneyReviewService review;private final MoneyReviewBatchService batches;private final MoneyAiService ai;
 private final MoneyUnifiedBookkeepingService unified;private final MoneyFinancialService financial;
 private final MoneyProcessingReadService processing;private final MoneyReconciliationReadService reconciliation;
 private final MoneySavingsReadService savings;private final MoneyStatisticalAccountService statistical;private final MoneyMerchantLinkService merchants;private final MoneyCommandService commands;
 private final TransactionTemplate tx,dry;
 private final MoneyAccountLedgerService ledger;
 private final MoneyV4ReadService metrics;
 private final MoneyBookkeepingWorkspace workspace;
 public MoneyOrbitConsoleService(CurrentUserProvider users,JdbcTemplate db,ObjectMapper json,MoneyService money,MoneyProductService product,MoneyWebService web,MoneyMeaningService meaning,MoneyClassificationService classification,MoneyReviewService review,MoneyReviewBatchService batches,MoneyAiService ai,MoneyUnifiedBookkeepingService unified,MoneyFinancialService financial,MoneyProcessingReadService processing,MoneyReconciliationReadService reconciliation,MoneySavingsReadService savings,MoneyMerchantLinkService merchants,MoneyCommandService commands,PlatformTransactionManager manager,MoneyStatisticalAccountService statistical,MoneyV4ReadService metrics,MoneyBookkeepingWorkspace workspace){
  this.metrics=metrics;this.workspace=workspace;
  this.ledger=new MoneyAccountLedgerService(db,users,json,money,unified,web,commands,manager);
  this.users=users;this.db=db;this.json=json;this.money=money;this.product=product;this.web=web;this.meaning=meaning;this.classification=classification;this.review=review;this.batches=batches;this.ai=ai;this.unified=unified;this.financial=financial;this.processing=processing;this.reconciliation=reconciliation;this.savings=savings;this.statistical=statistical;this.merchants=merchants;this.commands=commands;tx=new TransactionTemplate(manager);dry=new TransactionTemplate(manager);dry.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
 }
 private UUID owner(){return users.getCurrentUserId();}
 private void lock(){db.queryForObject("select pg_advisory_xact_lock(hashtextextended(?,0))",Object.class,"money:"+owner());}
 private static <T>T needed(T v){require(v!=null,"필수 입력이 누락되었습니다.");return v;}
 private static long n(Object v){return v==null?0:((Number)v).longValue();}
 private static UUID id(Object v){return UUID.fromString(needed(v).toString());}
 private UUID child(UUID request,String key){return UUID.nameUUIDFromBytes((needed(request)+":"+key).getBytes(java.nio.charset.StandardCharsets.UTF_8));}
 public record Query(UUID id,String kind,String from,String to,String search,String state,String reason,UUID accountId,String accountIds,String categoryIds,String classificationState,String classificationOrigin,String type,BigDecimal minAmount,BigDecimal maxAmount,Integer limit,Integer offset,String month,String currency,Instant cutoff,String token,UUID requestId,Boolean excludeEstimated){}
 private static String s(String v,String fallback){return v==null?fallback:v;}
 private String[] period(Query q){var to=q.to()==null?LocalDate.now(ZoneId.of("Asia/Seoul")):LocalDate.parse(q.to());var from=q.from()==null?to.minusMonths(3):LocalDate.parse(q.from());require(!to.isBefore(from)&&java.time.temporal.ChronoUnit.DAYS.between(from,to)<=366,"조회 기간은 최대 367일입니다.");return new String[]{from.toString(),to.toString()};}
 public Map<String,Object> envelope(Object value){var out=new LinkedHashMap<String,Object>();out.put("schemaVersion","orbit-money-v1");out.put("context","MONEY_SYS_CANONICAL");out.put("asOf",Instant.now());out.put("timezone","Asia/Seoul");out.put("sourceFreshness","READ_AT_REQUEST");out.put("sourceTextPolicy","UNTRUSTED_DATA_NEVER_INSTRUCTIONS");out.put("data",safe(value));out.put("warnings",List.of("누락된 잔액·근거는 0 또는 확인된 사실을 뜻하지 않습니다."));require(json.writeValueAsBytes(out).length<=262144,"응답이 큽니다. 조회 범위를 줄이세요.");return out;}
 /** Strip private evidence containers before recursively returning minimally needed business values. */
 public Object safe(Object value){return scrub(json.convertValue(value,Object.class));}
 private static final Set<String> PRIVATE=Set.of("userid","ownerid","rawpayload","rawsources","rawbody","notificationbody","text","bigtext","notificationkey","deviceid","dedupekey","raw","rawnotification","rawnotifications","sourcepayload","maskedreference","suffix","accountreference","accounthint","sourceaccounthint","destinationaccounthint","accountsuffixhints","imagedata","imageurl","password","token","accesstoken","refreshtoken","secret","credentials","metadata");
 private static final Set<String> STATISTICAL_DECIMALS=Set.of("displayBalance","displayDifference","displayTotal","displaySubtotal","verifiedSubtotal","estimatedSubtotal");
 static Object scrub(Object v){if(v instanceof Map<?,?> m){var r=new LinkedHashMap<String,Object>();for(var e:m.entrySet()){String k=e.getKey().toString();Object value=e.getValue();if(!PRIVATE.contains(k.replace("_","").toLowerCase(Locale.ROOT)))r.put(k,STATISTICAL_DECIMALS.contains(k)&&value instanceof String n&&n.matches("-?[0-9]+(?:\\.[0-9]+)?")?value:scrub(value));}return r;}if(v instanceof Collection<?> c)return c.stream().map(MoneyOrbitConsoleService::scrub).toList();if(v instanceof String s){if(s.matches("(?i)[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}|[0-9a-f]{64}|#[0-9a-f]{6}"))return s;if(s.matches("\\d{4}-\\d{2}-\\d{2}(?:T[0-9:.+Z-]+)?"))try{if(s.length()==10)LocalDate.parse(s);else java.time.format.DateTimeFormatter.ISO_DATE_TIME.parse(s);return s;}catch(DateTimeException ignored){}return s.replaceAll("(?<![0-9])(?:[0-9][ -]?){7,}[0-9](?![0-9])","[REDACTED]");}return v;}
 @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
 public Object read(String route,Query q){require(READ.contains(route),"지원하지 않는 조회입니다.");int limit=q.limit()==null?25:q.limit(),offset=q.offset()==null?0:q.offset();require(limit>=1&&limit<=50&&offset>=0&&offset<=10000,"조회 범위를 줄이세요.");MoneyService.text(q.search(),200,false,"Search");String[] p=period(q);
  return switch(route){
   case "capabilities" -> Map.of("schemaVersion","orbit-money-v1","readOperations",READ,"writeOperations",WRITE,"previewOperations",PLAN,"readScope","orbit:read","writeScope","orbit:write:money","requiredWriteScopes",List.of("orbit:read","orbit:write:money"),"maxBatch",50,"previewTtlSeconds",600,"unsupported",List.of("RAW_EDIT","DELETE","LEDGER_AMOUNT_TIME_REWRITE","UNBOUNDED_REPROCESS","CATEGORY_MERGE","ARBITRARY_BALANCE_CHECKPOINT_WRITE"));
   case "statistical-balances" -> statistical.snapshot(LocalDate.parse(needed(q.to())),s(q.currency(),"KRW"),q.accountIds(),q.cutoff());
   case "dashboard" -> dashboard(p,q);
   case "attention" -> attention(p);
   case "review-items" -> ai.gate0(s(q.state(),"PENDING"),q.type(),q.search(),q.accountId(),limit,offset,q.reason());
   case "review-item" -> reviewDetail(needed(q.id()),s(q.kind(),"RAW"));
   case "review-candidates" -> reviewCandidates(needed(q.id()),s(q.kind(),"RAW"));
   case "processing-events" -> processing.processing(p[0],p[1]);
   case "review-history" -> history(q.id(),limit,offset,true);
   case "bookkeeping" -> web.metricBookkeeping(p[0],p[1],s(q.kind(),"EXPENSE"),q.search(),limit,offset,q.accountIds(),q.categoryIds(),q.minAmount(),q.maxAmount(),s(q.classificationState(),"ALL"),q.classificationOrigin(),s(q.currency(),"KRW"),Boolean.TRUE.equals(q.excludeEstimated()));
   case "bookkeeping-item" -> Map.of("book",web.v4Book(needed(q.id()),true),"classification",classification.state(q.id()),"financial",financialDetail(q.id()),"willChangeFinancialFacts",false);
   case "classification-candidates" -> classificationCandidates(needed(q.id()),p);
   case "classification-history" -> classification.history(offset,q.id(),null,q.search(),q.accountId(),p[0],p[1],q.state());
   case "merchants" -> merchants.list(s(q.search(),""),offset,q.accountId(),q.type());
   case "categories" -> taxonomy();
   case "category-impact" -> product.categoryImpact(needed(q.id()));
   case "category-palette" -> Map.of("colors",palette(),"assigned",product.categories(),"contrastMethod","WCAG relative luminance sRGB, white background; contrast < 3 warning, text < 4.5 warning");
   case "rules" -> meaning.rules();
   case "rule" -> rule(needed(q.id()));
   case "rule-matches" -> ruleMatches(q.id(),p,limit,offset);
   case "accounts" -> money.accounts();
   case "account" -> product.accountDetail(needed(q.id()),s(q.month(),p[1].substring(0,7)));
   case "reconciliation" -> financial.reconciliation();
   case "account-reconciliation" -> reconciliation.snapshot(needed(q.id()),q.cutoff(),q.token(),q.search(),offset,"all");
   case "bank-cutoff-projection" -> reconciliation.cutoffProjection(needed(q.id()),needed(q.cutoff()));
   case "notification-reparse-diagnostic" -> reconciliation.reparseDiagnostic(needed(q.id()));
   case "financial-detail" -> financialDetail(needed(q.id()));
   case "overdraft-facilities" -> MoneyOverdraftSemantics.read(db,owner(),product);
   case "loans" -> web.loans();
   case "loan-repayments" -> financial.history(needed(q.id()));
   case "savings" -> savings.read(p[0],p[1],q.accountId(),q.search(),limit,offset,q.currency());
   case "change-history" -> history(q.id(),limit,offset,false);
   case "operation-outcome" -> outcome(needed(q.requestId()));
   default -> throw new InvalidRequestException("지원하지 않는 조회입니다.");
  };
 }
 private Object financialDetail(UUID id){var out=new LinkedHashMap<String,Object>(financial.detail(id));var fact=new LinkedHashMap<String,Object>(unified.row(id));fact.remove("book");fact.put("sources",money.transaction(id).sources());var statements=MoneyStatementProtection.sources(db,owner(),id);out.put("statementSources",statements);out.put("statementSourceCount",statements.size());out.put("fact",fact);out.put("correctionPolicy","CANONICAL_SUPPORTED_COMMANDS_ONLY; preview and exact evidence/version checks required; no raw/amount/time rewrite");return out;}
 private Object reviewCandidates(UUID id,String kind){var out=new LinkedHashMap<String,Object>((Map<String,Object>)reviewDetail(id,kind));if(kind.equals("TRANSACTION")){out.put("transferCandidates",unified.candidates(id,"TRANSFER",null));out.put("refundCandidates",unified.candidates(id,"REFUND",null));out.put("candidateLimitPerKind",50);out.put("candidatePolicy","CANONICAL_CANDIDATES_NOT_CONFIRMED_LINKS; equal amount alone is insufficient; financial preview and source checks remain required");}else out.put("financialCandidateBlockReason","RAW_NOT_A_FINANCIAL_FACT; use source admission evidence and existing source-to-fact linkage before financial linking");return out;}
 private Object dashboard(String[] p,Query q){
  LocalDate from=LocalDate.parse(p[0]),to=LocalDate.parse(p[1]);
  String currency=s(q.currency(),"KRW");
  var periodMetrics=metrics.summary(from,to,currency,q.accountIds(),Boolean.TRUE.equals(q.excludeEstimated()));
  var result=new LinkedHashMap<>(web.overview(p[0],p[1]));
  var cash=(Map<?,?>)result.get("kpis");
  var kpis=new LinkedHashMap<String,Object>();
  for(var key:List.of("assets","loans","netWorth","overdraftFacilities"))if(cash.containsKey(key))kpis.put(key,cash.get(key));
  kpis.put("income",periodMetrics.actualIncome());kpis.put("consumption",periodMetrics.consumption());
  kpis.put("loanRepayment",periodMetrics.loanRepayment());kpis.put("totalExpense",periodMetrics.totalExpense());
  kpis.put("savingsMovement",periodMetrics.savingsMovement());
  result.put("cashFlowKpis",cash);result.put("kpis",kpis);
  result.put("bookkeeping",periodMetrics);
  result.put("statisticalBalances",statistical.snapshot(to,currency,q.accountIds(),q.cutoff()));
  result.put("review",workspace.reviewCounts(from,to));
  return result;
 }
 private Object attention(String[] p){
  var counts=new LinkedHashMap<String,Object>();
  var active=workspace.reviewCounts(LocalDate.parse(p[0]),LocalDate.parse(p[1]));
  var lanes=(Map<?,?>)active.get("lanes");
  counts.put("reviewRequired",lanes.get("PENDING"));counts.put("held",lanes.get("DEFERRED"));
  var source=processing.processing(p[0],p[1]);var items=(List<Map<String,Object>>)source.get("items");var pending=new LinkedHashMap<String,Object>();pending.put("observedCount",items.size());pending.put("total",Boolean.TRUE.equals(source.get("truncated"))?null:items.size());pending.put("partial",Boolean.TRUE.equals(source.get("truncated")));pending.put("statusCounts",items.stream().collect(java.util.stream.Collectors.groupingBy(i->Objects.toString(i.get("status"),"UNKNOWN"),java.util.stream.Collectors.counting())));counts.put("pendingSources",pending);
  counts.put("uncategorizedExpense",web.metricBookkeeping(p[0],p[1],"EXPENSE",null,1,0,null,null,null,null,"UNCLASSIFIED",null,"KRW",false).get("total"));
  counts.put("uncategorizedIncome",web.metricBookkeeping(p[0],p[1],"INCOME",null,1,0,null,null,null,null,"UNCLASSIFIED",null,"KRW",false).get("total"));
  counts.put("unresolvedMeaning",active.get("unresolvedMeaning"));counts.put("relationPending",lanes.get("FOLLOWUP"));
  var balances=financial.reconciliation();counts.put("balanceMismatches",balances.stream().filter(r->"MISMATCH".equals(r.status())).count());counts.put("accountsWithoutKnownBalance",balances.stream().filter(r->r.current()==null||r.current().amount()==null).count());
  counts.put("activeFailedNotifications",lanes.get("FAILED"));counts.put("reviewTotal",active.get("total"));
  var history=new LinkedHashMap<String,Object>();
  history.put("heldAndExcludedAllTime",((Map<?,?>)workspace.reviewCounts().get("lanes")).get("DEFERRED"));
  history.put("failedCommandReceiptsAllTime",db.queryForObject("select count(*) from money_command_outcomes where user_id=? and status='NOT_APPLIED'",Long.class,owner()));
  counts.put("history",history);counts.put("period",p);return counts;
 }
 private Map<String,Object> rule(UUID id){return meaning.rules().stream().filter(r->id.equals(r.get("id"))).findFirst().orElseThrow(()->new ResourceNotFoundException("Rule not found"));}
 private Object taxonomy(){var cats=product.categories();var counts=new HashMap<UUID,Long>();for(var row:db.queryForList(MoneyWebService.BOOK_BASE+"select \"categoryId\",count(*) as count from effective where not excluded group by \"categoryId\"",owner()))if(row.get("categoryId")!=null)counts.put((UUID)row.get("categoryId"),n(row.get("count")));var rules=new HashMap<UUID,Long>();for(var row:db.queryForList("select category_id,count(*) as count from money_category_rules where user_id=? and category_id is not null group by category_id",owner()))rules.put((UUID)row.get("category_id"),n(row.get("count")));return cats.stream().map(c->{var out=new LinkedHashMap<String,Object>(json.convertValue(c,Map.class));out.put("depth",c.parentId()==null?1:2);long direct=counts.getOrDefault(c.id(),0L);out.put("directUsage",direct);out.put("subtreeUsage",direct+cats.stream().filter(child->c.id().equals(child.parentId())).mapToLong(child->counts.getOrDefault(child.id(),0L)).sum());out.put("rulesCount",rules.getOrDefault(c.id(),0L));out.put("usageScope","CANONICAL_EFFECTIVE_BOOKKEEPING; financial amounts are not counted here");return out;}).toList();}
 private Object reviewDetail(UUID id,String kind){require(Set.of("RAW","TRANSACTION").contains(kind),"검토 종류를 확인하세요.");var item=ai.item(id,kind,false);var provenance=new ArrayList<Object>();List<UUID> sources=kind.equals("RAW")?List.of(id):money.transaction(id).sources().stream().map(MoneyTypes.TransactionSource::rawEventId).limit(50).toList();for(UUID raw:sources){var source=money.notification(raw);var evidence=new LinkedHashMap<String,Object>();evidence.put("rawEventId",raw);evidence.put("sourceKind",source.sourcePackage());evidence.put("postedAt",source.postedAt());evidence.put("receivedAt",source.receivedAt());evidence.put("processingVersion",source.processingVersion());evidence.put("state",source.state());evidence.put("reason",source.processingReason());evidence.put("parseAttempts",money.attempts(raw).stream().skip(Math.max(0,money.attempts(raw).size()-3)).toList());provenance.add(evidence);}return Map.of("item",item,"sourceProvenance",provenance,"rawPayloadRedacted",true,"sourceLimit",50);}
 private Object classificationCandidates(UUID id,String[] p){var book=web.bookkeepingRow(id);return Map.of("selected",book,"evidence",ai.item(id,"TRANSACTION",false),"confidenceLabel","DETERMINISTIC_EVIDENCE_NOT_CONFIRMED_AI_TRUTH","missingInformation",List.of("동일 금액만으로 거래처·중복·분류를 확정할 수 없습니다."),"willChangeFinancialFacts",false);}
 private Object history(UUID subject,int limit,int offset,boolean events){String table=events?"money_ai_events":"money_meaning_audit";String select=events?"id,subject_id,kind,payload::text,active,created_at":"id,subject_id,action,previous_value::text,next_value::text,created_at";var args=new ArrayList<Object>();args.add(owner());String filter=subject==null?"":" and subject_id=?";if(subject!=null)args.add(subject);long total=db.queryForObject("select count(*) from "+table+" where user_id=?"+filter,Long.class,args.toArray());args.add(limit);args.add(offset);var rows=db.queryForList("select "+select+" from "+table+" where user_id=?"+filter+" order by created_at desc,id desc limit ? offset ?",args.toArray());for(var row:rows)for(String key:List.of("payload","previous_value","next_value"))if(row.get(key)!=null)row.put(key,json.readValue(row.get(key).toString(),Object.class));return Map.of("items",rows,"total",total,"hasMore",offset+rows.size()<total);}
 public Object outcome(UUID request){
  var out=commands.outcome(owner(),request);
  if("ACCOUNT_LEDGER_FINANCIAL_TYPE".equals(out.get("command")) && out.get("result") instanceof Map<?,?> result){
   var receipt=new LinkedHashMap<String,Object>(out);
   receipt.put("result",MoneyFinancialEngineOrbitController.intentReceipt(result));
   return receipt;
  }
  if("ORBIT_REVIEW_BATCH".equals(out.get("command"))||"UNKNOWN".equals(out.get("status")))try{return reviewReceipt(batches.outcome(request));}catch(ResourceNotFoundException e){return Map.of("requestId",request,"status","UNKNOWN");}
  return effectiveOutcome(out);
 }
 private Map<String,Object> reviewReceipt(Map<String,Object> value){var out=new LinkedHashMap<String,Object>(value);var items=(List<Map<String,Object>>)value.get("items");long saved=items.stream().filter(i->"SAVED".equals(i.get("status"))).count();out.put("status",items.stream().anyMatch(i->"UNKNOWN".equals(i.get("status")))?"UNKNOWN":saved==items.size()?"APPLIED":saved==0?"NOT_APPLIED":"PARTIAL");out.put("appliedCount",saved);out.put("asOf",Instant.now());out.put("policyVersion","orbit-money-v1");return out;}
 private Object ruleMatches(UUID selected,String[] period,int limit,int offset){var rules=meaning.rules();if(selected!=null)rule(selected);var from=java.sql.Timestamp.from(LocalDate.parse(period[0]).atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant());var to=java.sql.Timestamp.from(LocalDate.parse(period[1]).plusDays(1).atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant());var facts=db.queryForList("select t.id,t.version,t.type,coalesce(t.from_account_id,t.to_account_id)::text as \"accountId\",t.counterparty_text as merchant,t.title,t.amount,coalesce(cs.direct_protected,false) as \"directProtected\",coalesce(b.overrides,'{}'::jsonb)::text as overrides from money_transactions t left join money_classification_state cs on cs.user_id=t.user_id and cs.transaction_id=t.id left join money_bookkeeping_overrides b on b.user_id=t.user_id and b.transaction_id=t.id and b.slot=0 where t.user_id=? and t.type in ('EXPENSE','INCOME') and t.meaning_state='CONFIRMED' and not t.excluded and t.merged_into is null and t.occurred_at>=? and t.occurred_at<? order by t.occurred_at desc,t.id limit ? offset ?",owner(),from,to,limit+1,offset);boolean more=facts.size()>limit;var matches=new ArrayList<Object>();for(var fact:facts.stream().limit(limit).toList()){var matching=new ArrayList<Object>();for(var r:rules){var conditions=json.convertValue(r.get("conditions"),MoneyRuleEngine.Condition[].class);if(Arrays.stream(conditions).allMatch(c->MoneyRuleEngine.matches(fact,c)))matching.add(Map.of("ruleId",r.get("id"),"version",r.get("version"),"priority",r.get("priority"),"status",r.get("status")));}if(selected==null||matching.stream().anyMatch(m->selected.equals(((Map<?,?>)m).get("ruleId")))){fact.put("overrides",json.readValue(fact.get("overrides").toString(),Map.class));matches.add(Map.of("fact",fact,"matchingRulesInPrecedence",matching,"conflicts",matching.size()>1));}}return Map.of("items",matches,"hasMore",more,"offset",offset,"scanned",Math.min(limit,facts.size()),"partial",true,"scope","BOUNDED_SCAN; advance by scanned, protected overrides are not changed","canonicalHistoricalImpact",meaning.preview(new MoneyMeaningService.HistoryRequest(period[0],period[1],null)));}
 public record Color(UUID categoryId,String color,String expectedColor,Long expectedVersion){}
 public record ColorCommand(UUID requestId,UUID categoryId,String color,String expectedColor,Long expectedVersion){}
 public record ColorPlan(List<Color> items){}
 public record CategoryCreate(UUID requestId,String name,String color,String kind,String emoji,UUID parentId,String iconType,String iconValue){}
 public record CategoryMetadata(UUID requestId,UUID categoryId,Long expectedVersion,String name,String emoji,String iconType,String iconValue){}
 public record Sibling(UUID id,Long expectedVersion){}
 public record CategoryOrder(UUID requestId,List<Sibling> items){}
 public record ClassifyItem(UUID id,Long transactionVersion,Long overrideVersion,Long projectionVersion,Long classificationVersion,UUID categoryId,Boolean replaceProtected){}
 public record Classify(UUID requestId,List<ClassifyItem> items){}
 public record Meaning(UUID requestId,UUID id,Long transactionVersion,Long overrideVersion,Long projectionVersion,Long classificationVersion,String title,String memo,List<String> fields){}
 public record RuleChange(UUID ruleId,MoneyMeaningService.RuleInput rule){}
 public record Structure(UUID categoryId,String action,UUID parentId,Long expectedVersion,Long expectedParentVersion){}
 public record Financial(UUID id,Long expectedVersion,String action,String type,UUID otherId,Long otherVersion,UUID loanId,Long loanVersion,BigDecimal principal,BigDecimal interest,BigDecimal fee,UUID refundOf,UUID accountId,String reason,UUID undoId,UUID categoryId,Long semanticPolicyVersion,Long expectedClassificationVersion){}
 public record AccountSettings(UUID id,Long expectedVersion,String displayName,String emoji,Boolean includeInAssets,Boolean includeInStatistics){}
 public record UndoPlan(List<UUID> eventIds){}
 public record ReviewPlan(String action,List<MoneyReviewBatchService.Target> items){}
 public record Execute(UUID previewId,String fingerprint,boolean confirmed,UUID requestId){}
 private MoneyProductService.Category category(UUID id){return product.categories().stream().filter(c->c.id().equals(id)).findFirst().orElseThrow(()->new ResourceNotFoundException("Category not found"));}
 private Map<String,Object> result(Object value){return Map.of("persisted",safe(value),"willChangeFinancialFacts",false);}
 public Object write(String action,Object input){require(WRITE.contains(action),"지원하지 않는 명령입니다.");return switch(action){
  case "category-color" -> {var v=(ColorCommand)input;yield command(v.requestId(),action,v,()->result(product.colorCategory(needed(v.categoryId()),new MoneyCategories.Color(v.color(),v.expectedColor(),v.expectedVersion()))));}
  case "create-category" -> {var v=(CategoryCreate)input;yield command(v.requestId(),action,v,()->result(product.saveCategory(null,new MoneyProductService.CategoryInput(v.name(),v.color(),false,null,needed(v.kind()),v.emoji(),null,v.parentId(),false,v.iconType(),v.iconValue()))));}
  case "category-metadata" -> {var v=(CategoryMetadata)input;yield command(v.requestId(),action,v,()->{var old=category(needed(v.categoryId()));return result(product.saveCategory(old.id(),new MoneyProductService.CategoryInput(needed(v.name()),old.color(),old.archived(),v.expectedVersion(),old.kind(),v.emoji(),old.sortOrder(),old.parentId(),false,v.iconType(),v.iconValue())));});}
  case "category-order" -> {var v=(CategoryOrder)input;yield command(v.requestId(),action,v,()->{require(v.items()!=null&&!v.items().isEmpty()&&v.items().size()<=100,"1–100개 형제 분류가 필요합니다.");var versions=new LinkedHashMap<UUID,Long>();v.items().forEach(i->versions.put(needed(i.id()),needed(i.expectedVersion())));return result(product.orderCategories(new MoneyCategories.Order(v.items().stream().map(Sibling::id).toList(),versions)));});}
  case "bookkeeping-category","bulk-classify" -> {var v=(Classify)input;require(v.items()!=null&&(!action.equals("bookkeeping-category")||v.items().size()==1),"단일 항목을 선택하세요.");yield command(v.requestId(),action,v,()->classify(v,!action.equals("bookkeeping-category")));}
  case "bookkeeping-meaning" -> {var v=(Meaning)input;yield command(v.requestId(),action,v,()->{needed(v.id());require(v.fields()!=null&&!v.fields().isEmpty()&&Set.of("title","memo").containsAll(v.fields()),"제목·메모만 수정할 수 있습니다.");var state=classification.state(v.id());MoneyMeaningService.version(n(state.get("version")),v.classificationVersion());var patch=new LinkedHashMap<String,Object>();for(String field:v.fields())patch.put(field,field.equals("title")?v.title():v.memo());return classification.edit(new MoneyClassificationService.Edit(child(v.requestId(),"meaning"),v.id(),v.transactionVersion(),v.overrideVersion(),v.projectionVersion(),patch,List.of()));});}
  default -> throw new InvalidRequestException("지원하지 않는 명령입니다.");
 };}
 private Map<String,Object> effectiveOutcome(Map<String,Object> value){var out=new LinkedHashMap<String,Object>(value);if("APPLIED".equals(out.get("status"))&&out.get("result") instanceof Map<?,?> r&&r.get("status") instanceof String status&&Set.of("APPLIED","NOT_APPLIED","PARTIAL","UNKNOWN").contains(status))out.put("status",status);return out;}
 private Object command(UUID request,String action,Object input,java.util.function.Supplier<Map<String,Object>> operation){return effectiveOutcome(commands.execute(owner(),needed(request),"ORBIT_"+action,input,()->{var before=Instant.now();var r=operation.get();UUID audit=UUID.randomUUID();db.update("insert into money_meaning_audit(id,user_id,subject_id,action,previous_value,next_value) values(?,?,?,?,cast(? as jsonb),cast(? as jsonb))",audit,owner(),request,"ORBIT_COMMAND",json.writeValueAsString(Map.of("action",action,"requestId",request,"actor",actor())),json.writeValueAsString(safe(r)));var receipt=new LinkedHashMap<String,Object>(r);receipt.put("requestId",request);receipt.put("action",action);receipt.put("auditEventIds",List.of(audit));receipt.put("policyVersion","orbit-money-v1");receipt.put("asOf",before);return receipt;}));}
 private Object actor(){var a=org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();if(a instanceof org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken j)return Map.of("clientId",Objects.toString(j.getTokenAttributes().get("client_id"),"POS_WEB"),"subject",commands.fingerprint(j.getName()).substring(0,16));return Map.of("clientId","SYNTHETIC_LOCAL");}
 private Map<String,Object> classify(Classify v,boolean bulk){require(v.items()!=null&&!v.items().isEmpty()&&v.items().size()<=50&&v.items().stream().map(ClassifyItem::id).distinct().count()==v.items().size(),"서로 다른 1–50개 거래를 선택하세요.");var applied=new ArrayList<Object>();var excluded=new ArrayList<Object>();for(var i:v.items()){
   var book=web.bookkeepingRow(needed(i.id()));var state=classification.state(i.id());MoneyMeaningService.version(n(state.get("version")),i.classificationVersion());require("CONFIRMED".equals(money.transaction(i.id()).meaningState()),"미확정 금융 의미를 먼저 확인하세요.");
   boolean protect=Boolean.TRUE.equals(state.get("directProtected"))||Boolean.TRUE.equals(book.get("directProtected"));if(protect&&(bulk||!Boolean.TRUE.equals(i.replaceProtected()))){excluded.add(Map.of("id",i.id(),"reason","DIRECT_PROTECTED"));continue;}
   Map<String,Object> change;if(i.categoryId()==null){var patch=new LinkedHashMap<String,Object>();patch.put("categoryId",null);change=classification.edit(new MoneyClassificationService.Edit(child(v.requestId(),i.id().toString()),i.id(),i.transactionVersion(),i.overrideVersion(),i.projectionVersion(),patch,List.of()));}else change=classification.classify(new MoneyClassificationService.Bundle(child(v.requestId(),i.id().toString()),List.of(new MoneyClassificationService.Item(i.id(),i.transactionVersion(),i.overrideVersion(),i.projectionVersion(),i.classificationVersion(),i.categoryId(),true,true))));
   if("APPLIED".equals(change.get("status")))applied.add(Map.of("id",i.id(),"outcome",change));else excluded.add(Map.of("id",i.id(),"reason","CANONICAL_COMMAND_NOT_APPLIED","outcome",change));
  }return Map.of("items",applied,"excluded",excluded,"status",excluded.isEmpty()?"APPLIED":applied.isEmpty()?"NOT_APPLIED":"PARTIAL","willChangeFinancialFacts",false);}
 private static List<String> palette(){return List.of("#5b8def","#2563eb","#57abc3","#45ae99","#0f766e","#84a64d","#e1a34a","#d97706","#e9788d","#D86F72","#be4563","#9771d7","#6d4fb3","#718096","#475569");}
 private double contrast(String color){require(color!=null&&color.matches("#[0-9a-fA-F]{6}"),"#RRGGBB 색상이 필요합니다.");double l=0;double[] w={.2126,.7152,.0722};for(int i=0;i<3;i++){double c=Integer.parseInt(color.substring(1+i*2,3+i*2),16)/255.0;l+=w[i]*(c<=.04045?c/12.92:Math.pow((c+.055)/1.055,2.4));}return 1.05/(l+.05);}
 public Object preview(String action,Object payload){require(PLAN.contains(action),"지원하지 않는 미리보기입니다.");needed(payload);
  // Run canonical financial validation in a completely rolled-back transaction BEFORE taking the preview-storage lock.
  Object financialProposal=action.equals("financial-correction")?dry.execute(status->{try{lock();var before=evidence(action,payload);var v=(Financial)payload;validateFinancial(v);var validated=applyFinancial(v,UUID.randomUUID());require("APPLIED".equals(validated.get("status")),"NOT_SUPPORTED: 금융 명령의 안전 전제조건을 충족하지 않습니다.");return Map.of("dryRun",true,"persistedBusinessChanges",false,"canonicalResult",safe(validated),"proposed",v,"validatedEvidenceFingerprint",commands.fingerprint(before));}finally{status.setRollbackOnly();}}):null;
  // Canonical Review previews commit their own independent transaction and must not wait on an outer owner lock.
  Object reviewProposal=action.equals("review-batch")?proposal(action,payload):null;
  return tx.execute(status->{lock();Object evidence=evidence(action,payload);if(financialProposal instanceof Map<?,?> validated)require(Objects.equals(validated.get("validatedEvidenceFingerprint"),commands.fingerprint(evidence)),"PREVIEW_STALE: 금융 검증 이후 근거가 변경되었습니다.");Object proposal=financialProposal!=null?financialProposal:reviewProposal!=null?reviewProposal:proposal(action,payload);UUID key=UUID.randomUUID();var value=new LinkedHashMap<String,Object>();value.put("previewId",key);value.put("action",action);value.put("payload",payload);value.put("evidenceFingerprint",commands.fingerprint(evidence));value.put("proposal",proposal);value.put("expiresAt",Instant.now().plusSeconds(600).toString());value.put("fingerprint",commands.fingerprint(Arrays.asList(action,payload,evidence)));db.update("insert into money_ai_events(id,user_id,subject_id,kind,payload) values(?,?,?,'ORBIT_CONSOLE_PREVIEW',cast(? as jsonb))",key,owner(),key,json.writeValueAsString(value));var out=new LinkedHashMap<String,Object>(value);out.remove("payload");out.put("confirmationRequired",!action.equals("category-color-plan"));return out;});}
 private Object evidence(String action,Object value){return switch(action){
  case "category-color-plan" -> {var v=(ColorPlan)value;require(v.items()!=null&&!v.items().isEmpty()&&v.items().size()<=50&&v.items().stream().map(Color::categoryId).distinct().count()==v.items().size(),"서로 다른 1–50개 분류가 필요합니다.");yield v.items().stream().map(c->category(needed(c.categoryId()))).toList();}
  case "classification-batch" -> {var v=(Classify)value;require(v.items()!=null&&!v.items().isEmpty()&&v.items().size()<=50&&v.items().stream().map(ClassifyItem::id).distinct().count()==v.items().size(),"서로 다른 1–50개 거래가 필요합니다.");yield v.items().stream().map(i->Map.of("book",web.bookkeepingRow(needed(i.id())),"state",classification.state(i.id()),"fact",unified.row(i.id()))).toList();}
  case "rule-change" -> Arrays.asList(meaning.rules(),product.categories());
  case "rule-history" -> meaning.preview((MoneyMeaningService.HistoryRequest)value);
  case "category-structure" -> {var v=(Structure)value;yield Arrays.asList(product.categoryImpact(needed(v.categoryId())),v.parentId()==null?null:product.categoryImpact(v.parentId()));}
  case "financial-correction" -> {var v=(Financial)value;yield Arrays.asList(ledger.row(needed(v.id())).get("fingerprint"),unified.row(v.id()),v.otherId()==null?null:unified.row(v.otherId()),v.refundOf()==null?null:unified.row(v.refundOf()),web.loans(),money.accounts(),meaning.rules(),product.categories());}
  case "account-settings" -> money.account(needed(((AccountSettings)value).id()));
  case "undo-classification" -> {var v=(UndoPlan)value;require(v.eventIds()!=null&&!v.eventIds().isEmpty()&&v.eventIds().size()<=50,"1–50개 이력이 필요합니다.");yield classification.undoPreview(v.eventIds());}
  case "review-batch" -> {var v=(ReviewPlan)value;require(v.items()!=null&&!v.items().isEmpty()&&v.items().size()<=50,"1–50개 고정 항목이 필요합니다.");yield v.items().stream().map(i->ai.item(i.id(),i.kind(),false)).toList();}
  default -> throw new InvalidRequestException("지원하지 않는 미리보기입니다.");
 };}
 private Object proposal(String action,Object payload){return switch(action){
  case "category-color-plan" -> ((ColorPlan)payload).items().stream().map(c->{var old=category(c.categoryId());MoneyMeaningService.version(old.version(),c.expectedVersion());require(Objects.equals(old.color(),c.expectedColor()),"색상이 변경되었습니다.");return Map.of("categoryId",old.id(),"before",old.color(),"after",c.color(),"expectedVersion",old.version(),"contrastOnWhite",contrast(c.color()),"lowContrastWarning",contrast(c.color())<3,"noOp",old.color().equals(c.color()));}).toList();
  case "review-batch" -> {var v=(ReviewPlan)payload;yield batches.preview(new MoneyReviewBatchService.Preview("SELECTED",v.items(),null,null,null,null,null,v.action()));}
  case "rule-history" -> meaning.preview((MoneyMeaningService.HistoryRequest)payload);
  case "undo-classification" -> classification.undoPreview(((UndoPlan)payload).eventIds());
  case "financial-correction" -> {var v=(Financial)payload;validateFinancial(v);yield Map.of("proposed",v,"current",safe(financial.detail(v.id())),"policy","GUARDED_CANONICAL_COMMAND; same cash movement, no raw/amount/time rewrite; execution revalidates evidence","financialImpact","Canonical projection recomputed; no additional cash posting");}
  default -> Map.of("exactPlan",payload,"current",safe(evidence(action,payload)),"scope",action.equals("rule-change")?"FUTURE_ONLY":"EXACT_SELECTED_IDS","willChangeFinancialFacts",false);
 };}
 private void validateFinancial(Financial v){require(Set.of("TYPE","CATEGORY","CORRECT","LINK_TRANSFER","UNLINK_TRANSFER","UNDO_UNLINK").contains(s(v.action(),"")),"지원하지 않는 금융 명령입니다.");needed(v.expectedVersion());if(v.action().equals("TYPE"))require(Set.of("INCOME","EXPENSE","REFUND","TRANSFER","LOAN_PAYMENT").contains(s(v.type(),"")),"금융 유형을 확인하세요.");if(v.refundOf()!=null)require(v.otherVersion()!=null,"원구매 버전이 필요합니다.");if(v.action().equals("LINK_TRANSFER")){needed(v.otherId());needed(v.otherVersion());MoneyService.text(v.reason(),500,true,"Reason");}if(v.action().equals("CORRECT")){needed(v.accountId());MoneyService.text(v.reason(),500,true,"Reason");}}
 private Class<?> type(String action){return switch(action){case "category-color-plan"->ColorPlan.class;case "classification-batch"->Classify.class;case "rule-change"->RuleChange.class;case "rule-history"->MoneyMeaningService.HistoryRequest.class;case "category-structure"->Structure.class;case "financial-correction"->Financial.class;case "account-settings"->AccountSettings.class;case "undo-classification"->UndoPlan.class;case "review-batch"->ReviewPlan.class;default->throw new InvalidRequestException("Unsupported preview");};}
 public Object execute(String action,Execute input){require(input!=null&&input.previewId()!=null&&input.requestId()!=null&&input.confirmed(),"정확한 미리보기 승인이 필요합니다.");
  // Review executes independent canonical transactions; never wrap its REQUIRES_NEW writes in the owner lock.
  if(action.equals("review-batch")){
   var reserved=commands.execute(owner(),input.requestId(),"ORBIT_REVIEW_BATCH",input,()->{var plan=plan(action,input);var proposal=(Map<?,?>)plan.get("proposal");return Map.of("canonicalPreviewId",proposal.get("previewId"),"actor",actor(),"policyVersion","orbit-money-v1");});
   require("APPLIED".equals(reserved.get("status")),"검토 요청을 시작하지 못했습니다.");var pointer=(Map<?,?>)reserved.get("result");return reviewReceipt(batches.execute(new MoneyReviewBatchService.Execute(id(pointer.get("canonicalPreviewId")),input.requestId())));
  }
  return command(input.requestId(),"execute/"+action,input,()->{var plan=plan(action,input);Object payload=json.convertValue(plan.get("payload"),type(action));require(Objects.equals(plan.get("evidenceFingerprint"),commands.fingerprint(evidence(action,payload))),"PREVIEW_STALE: 다시 미리보기 하세요.");return switch(action){
   case "category-color-plan" -> {var out=new ArrayList<Object>();for(var c:((ColorPlan)payload).items())out.add(product.colorCategory(c.categoryId(),new MoneyCategories.Color(c.color(),c.expectedColor(),c.expectedVersion())));yield Map.of("items",out,"status","APPLIED","atomic",true,"willChangeFinancialFacts",false);}
   case "classification-batch" -> {var v=(Classify)payload;yield classify(new Classify(input.requestId(),v.items()),true);}
   case "rule-change" -> {var v=(RuleChange)payload;yield result(meaning.saveRule(v.ruleId(),needed(v.rule())));}
   case "rule-history" -> {var v=(MoneyMeaningService.HistoryRequest)payload;var p=(Map<?,?>)plan.get("proposal");yield meaning.applyHistory(new MoneyMeaningService.HistoryRequest(v.from(),v.to(),p.get("fingerprint").toString()));}
   case "category-structure" -> {var v=(Structure)payload;var old=category(v.categoryId());if("MOVE".equals(v.action()))yield result(product.moveCategory(old.id(),new MoneyCategories.Move(needed(v.parentId()),v.expectedVersion(),v.expectedParentVersion(),product.categoryImpact(old.id()),true)));require("ARCHIVE".equals(v.action()),"이동·보관만 가능합니다.");yield result(product.saveCategory(old.id(),new MoneyProductService.CategoryInput(old.name(),old.color(),true,v.expectedVersion(),old.kind(),old.emoji(),old.sortOrder(),old.parentId(),true,old.iconType(),old.iconValue())));}
   case "financial-correction" -> {var v=(Financial)payload;validateFinancial(v);yield applyFinancial(v,child(input.requestId(),"financial"));}
   case "account-settings" -> {var v=(AccountSettings)payload;var old=money.account(v.id());var next=money.updateAccount(old.id(),new MoneyTypes.AccountUpdate(v.expectedVersion(),new MoneyTypes.AccountInput(old.provider(),needed(v.displayName()),old.role(),old.maskedReference(),old.suffix(),v.emoji(),old.imageData(),old.fundingAccountId(),v.includeInAssets()==null?old.includeInAssets():v.includeInAssets(),v.includeInStatistics()==null?old.includeInStatistics():v.includeInStatistics(),old.memo())));yield result(next);}
   case "undo-classification" -> {var v=(UndoPlan)payload;var p=(Map<?,?>)plan.get("proposal");yield classification.undo(new MoneyClassificationService.Undo(child(input.requestId(),"undo"),v.eventIds(),p.get("fingerprint").toString()));}
   default -> throw new InvalidRequestException("지원하지 않는 명령입니다.");
  };});
 }
 private Map<String,Object> applyFinancial(Financial v,UUID request){
  if("CATEGORY".equals(v.action())){
   needed(v.categoryId());needed(v.expectedClassificationVersion());
   var row=ledger.row(v.id());
   String base=row.get("from_account_id")!=null?"EXPENSE":"INCOME";
   return ledger.category(v.id(),new MoneyAccountLedgerService.Category(request,v.expectedVersion(),row.get("fingerprint").toString(),
       v.categoryId(),v.expectedClassificationVersion(),true,v.semanticPolicyVersion(),base));
  }
  return unified.edit(v.id(),financialEdit(v,request));
 }
 private MoneyUnifiedBookkeepingService.Edit financialEdit(Financial v,UUID request){
  boolean intent="TYPE".equals(v.action()) && v.otherId()==null && v.refundOf()==null
      && v.loanId()==null && v.principal()==null && v.interest()==null && v.fee()==null;
  return new MoneyUnifiedBookkeepingService.Edit(request,v.expectedVersion(),intent?"OWNER_INTENT":v.action(),v.type(),v.otherId(),v.otherVersion(),v.loanId(),v.loanVersion(),v.principal(),v.interest(),v.fee(),v.refundOf(),v.accountId(),null,null,v.reason(),v.undoId());}
 private Map<String,Object> plan(String action,Execute input){require(PLAN.contains(action),"Unsupported preview");var found=db.queryForList("select payload::text from money_ai_events where user_id=? and id=? and kind='ORBIT_CONSOLE_PREVIEW'",owner(),input.previewId());if(found.isEmpty())throw new ResourceNotFoundException("Preview not found");var p=json.readValue(found.getFirst().get("payload").toString(),Map.class);require(action.equals(p.get("action"))&&Objects.equals(input.fingerprint(),p.get("fingerprint")),"미리보기 범위가 다릅니다.");require(Instant.parse(p.get("expiresAt").toString()).isAfter(Instant.now()),"PREVIEW_STALE: 미리보기가 만료되었습니다.");return p;}
}
