package com.kafka.backend.money;
import com.kafka.backend.common.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.math.BigDecimal;
import java.util.*;
import static com.kafka.backend.money.MoneyTypes.*;
import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DEV_DB_URL",matches=".+")
@EnabledIfEnvironmentVariable(named="APP_DEV_USER_ID",matches=".+")
class MoneyReviewBatchPostgresTest {
 final MoneyRecommendationPostgresTest fixture=new MoneyRecommendationPostgresTest();
 MoneyReviewBatchService service;MoneyAiService ai;
 @BeforeEach void setup()throws Exception{fixture.create();var meaning=new MoneyMeaningService(fixture.db,()->fixture.owner,fixture.json);var review=new MoneyReviewService(fixture.db,()->fixture.owner,fixture.web,fixture.product,meaning,fixture.json);ai=new MoneyAiService(fixture.db,()->fixture.owner,fixture.json,review,fixture.web,fixture.product,fixture.money,meaning);service=new MoneyReviewBatchService(fixture.db,()->fixture.owner,ai,fixture.money,fixture.json,fixture.manager);}
 @AfterEach void cleanup(){fixture.cleanup();}
 UUID raw(String title,String reason){return new TransactionTemplate(fixture.manager).execute(status->{var r=fixture.money.ingest(Map.of("title",title,"text","Synthetic notification evidence","postedAt",Instant.now().toString(),"idempotencyKey",UUID.randomUUID().toString())).notification();fixture.money.finishProcessing(r.id(),ProcessingState.REVIEW_REQUIRED,reason);return r.id();});}
 MoneyReviewBatchService.Preview selected(String action,UUID...ids){return new MoneyReviewBatchService.Preview("SELECTED",Arrays.stream(ids).map(id->new MoneyReviewBatchService.Target(id,"RAW")).toList(),"PENDING",null,null,null,null,action);}
 List<Map<String,Object>> items(Map<String,Object> value){return (List<Map<String,Object>>)value.get("items");}
 UUID merchantRaw(String merchant,String mask){return bankRaw("출금",merchant,mask);}
 UUID bankRaw(String direction,String merchant,String mask){return new TransactionTemplate(fixture.manager).execute(status->{
  fixture.db.update("update money_accounts set masked_reference='975-******-01-014' where user_id=? and id=?",fixture.owner,fixture.account);
  Instant at=Instant.now().minusSeconds(600);String minute=at.atZone(ZoneId.of("Asia/Seoul")).format(DateTimeFormatter.ofPattern("MM/dd HH:mm"));
  var raw=fixture.money.ingest(Map.of("sourcePackage","com.ibk.android.ionebank","title","Synthetic "+UUID.randomUUID(),"text","["+direction+"] 5,800원 "+merchant+" "+mask+" "+minute+" / 잔액 50,000원","postedAt",at.toString(),"idempotencyKey",UUID.randomUUID().toString())).notification();
  fixture.money.process(raw.id(),new IbkNotificationParserV1());fixture.db.update("update money_parse_attempts set created_at=now()-interval '5 minutes' where user_id=? and raw_event_id=?",fixture.owner,raw.id());fixture.money.finishProcessing(raw.id(),ProcessingState.REVIEW_REQUIRED,"UNMATCHED_OR_EXTERNAL_UNPROVEN");return raw.id();
 });}
 @Test void explicitMoveRegistersExactlyOnceUncategorizedAndPreservesEvidenceAndOutcome(){
  UUID raw=merchantRaw("합성 카페","975-******-01-014");var original=fixture.money.notification(raw).rawPayload();long before=fixture.money.notification(raw).processingVersion();
  assertThat(ai.item(raw,"RAW",false)).containsEntry("moveToBookkeepingEligible",true).containsEntry("effectiveCurrency","KRW").containsEntry("accountId",fixture.account).containsEntry("type","EXPENSE");
  assertThat(fixture.money.notification(raw).processingVersion()).isEqualTo(before); // Read-only reassessment never posts a backlog.
  var preview=service.preview(selected("MOVE_TO_BOOKKEEPING",raw));assertThat(preview).containsEntry("eligibleCount",1L);var command=new MoneyReviewBatchService.Execute((UUID)preview.get("previewId"),UUID.randomUUID());
  var result=service.execute(command);assertThat(items(result)).singleElement().satisfies(r->assertThat(r).containsEntry("status","SAVED").containsEntry("canUndo",false));
  UUID transaction=UUID.fromString(items(result).getFirst().get("transactionId").toString());var fact=fixture.money.transaction(transaction);assertThat(fact.amount()).isEqualByComparingTo(new BigDecimal("5800"));assertThat(fact.type()).isEqualTo(TransactionType.EXPENSE);assertThat(fact.categoryId()).isNull();assertThat(fact.sources()).hasSize(1);assertThat(fixture.money.notification(raw).rawPayload()).isEqualTo(original);
  assertThat(fixture.db.queryForObject("select meaning_state from money_transactions where id=?",String.class,transaction)).isEqualTo("UNRESOLVED");
  assertThat(service.execute(command)).isEqualTo(service.outcome(command.requestId()));assertThat(fixture.db.queryForObject("select count(*) from money_transactions where user_id=?",Long.class,fixture.owner)).isEqualTo(1L);assertThat(ai.workbench("PENDING",null,null,null,50,0)).containsEntry("total",0L);
  var completed=ai.workbench("COMPLETED",null,null,null,50,0);assertThat(completed).containsEntry("total",1L);assertThat(items(completed)).singleElement().satisfies(r->{assertThat(r).containsEntry("id",raw).containsEntry("merchant","합성 카페").containsEntry("currency","KRW").containsEntry("accountId",fixture.account).containsEntry("canUndo",false).containsEntry("reason","MOVE_TO_BOOKKEEPING");assertThat((BigDecimal)r.get("amount")).isEqualByComparingTo("5800");});
  assertThat(service.preview(selected("NON_TRANSACTION",raw))).containsEntry("eligibleCount",0L);assertThat(fixture.calls.get()).isZero();
 }
 @Test void unknownOwnedAccountRemainsBlockedAndSourceVersionConflictRetainsPending(){
  UUID unknown=merchantRaw("합성 카페","975-******-01-999");assertThat(service.preview(selected("MOVE_TO_BOOKKEEPING",unknown))).containsEntry("eligibleCount",0L);
  UUID eligible=merchantRaw("합성 약국","975-******-01-014");var p=service.preview(selected("MOVE_TO_BOOKKEEPING",eligible));assertThat(p).containsEntry("eligibleCount",1L);
  fixture.db.update("update money_raw_notifications set processing_version=processing_version+1 where user_id=? and id=?",fixture.owner,eligible);var result=service.execute(new MoneyReviewBatchService.Execute((UUID)p.get("previewId"),UUID.randomUUID()));assertThat(items(result)).singleElement().satisfies(r->assertThat(r).containsEntry("status","CONFLICT"));assertThat(fixture.money.notification(eligible).state()).isEqualTo(ProcessingState.REVIEW_REQUIRED);assertThat(fixture.db.queryForObject("select count(*) from money_transactions where user_id=?",Long.class,fixture.owner)).isZero();
 }
 @Test void schedulerAdmitsNewStructuredMerchantExpenseWithoutExternalAi(){
  UUID raw=merchantRaw("합성 카페","975-******-01-014");fixture.db.update("update money_raw_notifications set state='PARSED',processing_due_at=now(),received_at=now()-interval '11 seconds' where user_id=? and id=?",fixture.owner,raw);
  assertThat(new MoneyProcessingService(fixture.db,fixture.json,fixture.manager).runOwner(fixture.owner)).isEqualTo(1);assertThat(fixture.money.notification(raw).state()).isEqualTo(ProcessingState.PROCESSED);assertThat(fixture.db.queryForObject("select count(*) from money_transactions where user_id=? and category_id is null",Long.class,fixture.owner)).isEqualTo(1L);assertThat(fixture.calls.get()).isZero();
 }
 @Test void moveProtectsClassificationAndStaysOutsideConfirmedBookkeeping(){
  UUID raw=merchantRaw("합성 카페","975-******-01-014");var p=service.preview(selected("MOVE_TO_BOOKKEEPING",raw));var outcome=service.execute(new MoneyReviewBatchService.Execute((UUID)p.get("previewId"),UUID.randomUUID()));UUID transaction=UUID.fromString(items(outcome).getFirst().get("transactionId").toString());
  assertThat(fixture.db.queryForObject("select status from money_classification_jobs where user_id=? and transaction_id=?",String.class,fixture.owner,transaction)).isEqualTo("PROTECTED");
  var automatic=new MoneyClassificationAutomaticService(fixture.db,fixture.json,fixture.commands,fixture.provider,fixture.manager);assertThat(automatic.run(fixture.owner,transaction,false)).isFalse();assertThat(fixture.calls.get()).isZero();
  assertThatThrownBy(()->fixture.web.bookkeepingRow(transaction)).isInstanceOf(ResourceNotFoundException.class);
  assertThat(fixture.money.transaction(transaction).categoryId()).isNull();
 }
 @Test void legacyScheduledCandidateCannotInferKrwOverExplicitForeignRawCurrency(){
  UUID raw=merchantRaw("합성 카페","975-******-01-014");fixture.db.update("update money_raw_notifications set state='PARSED',processing_due_at=now(),raw_payload=jsonb_set(raw_payload,'{currency}',cast(? as jsonb)) where user_id=? and id=?",fixture.json.writeValueAsString("USD"),fixture.owner,raw);fixture.db.update("update money_parse_attempts set candidate=candidate#-'{evidence,currency}' where user_id=? and raw_event_id=?",fixture.owner,raw);
  String original=fixture.db.queryForObject("select candidate::text from money_parse_attempts where user_id=? and raw_event_id=?",String.class,fixture.owner,raw);assertThat(new MoneyProcessingService(fixture.db,fixture.json,fixture.manager).runOwner(fixture.owner)).isZero();assertThat(fixture.money.notification(raw).state()).isEqualTo(ProcessingState.REVIEW_REQUIRED);assertThat(fixture.money.notification(raw).processingReason()).isEqualTo("UNSUPPORTED_CURRENCY_OR_SOURCE");assertThat(fixture.money.notification(raw).rawPayload()).containsEntry("currency","USD");assertThat(fixture.db.queryForObject("select candidate::text from money_parse_attempts where user_id=? and raw_event_id=?",String.class,fixture.owner,raw)).isEqualTo(original);assertThat(fixture.db.queryForObject("select count(*) from money_transactions where user_id=?",Long.class,fixture.owner)).isZero();
 }
 @Test void currentQueueProjectsOwnedAccountBeforeFilteringAndRejectsAmbiguousMaskedMatch(){
  UUID raw=merchantRaw("합성 카페","975-******-01-014");assertThat(ai.workbench("PENDING",null,null,fixture.account,50,0)).containsEntry("total",1L);assertThat(items(ai.workbench("PENDING",null,null,fixture.account,50,0))).extracting(r->r.get("id")).containsExactly(raw);
  assertThat(fixture.db.queryForObject(MoneyReviewService.REASON_CONTEXT+"select \"accountId\" from reason_context where id=?",UUID.class,fixture.owner,raw)).isNull();
  fixture.db.update("insert into money_accounts(id,user_id,provider,display_name,role,masked_reference) values(?,?,'IBK','합성 중복 계좌','SPENDING','975-******-01-014')",UUID.randomUUID(),fixture.owner);assertThat(ai.workbench("PENDING",null,null,fixture.account,50,0)).containsEntry("total",0L);assertThat(ai.item(raw,"RAW",false)).containsEntry("accountId",null).containsEntry("moveToBookkeepingEligible",false);
 }
 @Test void currentQueueProductSuffixCollisionUsesOnlyUniqueExactProductMatch(){
  UUID account=fixture.money.createAccount(new AccountInput("SHINHAN","카페통장",AccountRole.SPENDING,null,"1111")).id();fixture.money.createAccount(new AccountInput("SHINHAN","다른통장",AccountRole.SPENDING,null,"1111"));Instant at=Instant.now().minusSeconds(600);String minute=at.atZone(ZoneId.of("Asia/Seoul")).format(DateTimeFormatter.ofPattern("MM.dd HH:mm"));
  UUID raw=new TransactionTemplate(fixture.manager).execute(status->{var r=fixture.money.ingest(Map.of("sourcePackage","com.shinhan.sbanking","title","출금","text","5,800원 합성 카페 카페통장(1111) "+minute+" 잔액 50,000원","postedAt",at.toString(),"idempotencyKey",UUID.randomUUID().toString())).notification();fixture.money.process(r.id(),new ShinhanNotificationParserV1());fixture.db.update("update money_parse_attempts set created_at=now()-interval '5 minutes' where user_id=? and raw_event_id=?",fixture.owner,r.id());fixture.money.finishProcessing(r.id(),ProcessingState.REVIEW_REQUIRED,"UNMATCHED_OR_EXTERNAL_UNPROVEN");return r.id();});
  assertThat(ai.workbench("PENDING",null,null,account,50,0)).containsEntry("total",1L);assertThat(ai.item(raw,"RAW",false)).containsEntry("accountId",account).containsEntry("moveToBookkeepingEligible",true);
 }
 @Test void oppositeUnresolvedEvidenceAt120SecondsBlocksMoveAndNewAutomaticExpense(){
  UUID out=merchantRaw("합성 카페","975-******-01-014");Instant at=fixture.money.notification(out).postedAt().plusSeconds(120);String minute=at.atZone(ZoneId.of("Asia/Seoul")).format(DateTimeFormatter.ofPattern("MM/dd HH:mm"));
  new TransactionTemplate(fixture.manager).execute(status->{var raw=fixture.money.ingest(Map.of("sourcePackage","com.ibk.android.ionebank","title","Synthetic opposite","text","[입금] 5,800원 확인 필요 975-******-01-999 "+minute+" / 잔액 50,000원","postedAt",at.toString(),"idempotencyKey",UUID.randomUUID().toString())).notification();fixture.money.process(raw.id(),new IbkNotificationParserV1());fixture.money.finishProcessing(raw.id(),ProcessingState.REVIEW_REQUIRED,"ACCOUNT_RESOLUTION_REQUIRED");return null;});
  assertThat(ai.item(out,"RAW",false)).containsEntry("moveToBookkeepingEligible",false);assertThat(service.preview(selected("MOVE_TO_BOOKKEEPING",out))).containsEntry("eligibleCount",0L);
  fixture.db.update("update money_raw_notifications set state='PARSED',processing_due_at=now(),received_at=now()-interval '11 seconds' where user_id=? and id=?",fixture.owner,out);assertThat(new MoneyProcessingService(fixture.db,fixture.json,fixture.manager).runOwner(fixture.owner)).isZero();assertThat(fixture.money.notification(out).state()).isEqualTo(ProcessingState.REVIEW_REQUIRED);assertThat(fixture.db.queryForObject("select count(*) from money_transactions where user_id=?",Long.class,fixture.owner)).isZero();
 }
 @Test void explicitCandidateCurrencyIsPreservedAndForeignOrConflictingFactsStayBlocked(){
  UUID raw=merchantRaw("합성 카페","975-******-01-014");fixture.db.update("update money_parse_attempts set candidate=jsonb_set(candidate,'{currency}',cast(? as jsonb)) where user_id=? and raw_event_id=?",fixture.json.writeValueAsString("USD"),fixture.owner,raw);
  var row=ai.item(raw,"RAW",false);assertThat(row).containsEntry("effectiveCurrency","USD").containsEntry("moveToBookkeepingEligible",false);assertThat(service.preview(selected("MOVE_TO_BOOKKEEPING",raw))).containsEntry("eligibleCount",0L);
  fixture.db.update("update money_raw_notifications set raw_payload=jsonb_set(raw_payload,'{currency}',cast(? as jsonb)) where user_id=? and id=?",fixture.json.writeValueAsString("KRW"),fixture.owner,raw);assertThat(ai.item(raw,"RAW",false)).containsEntry("effectiveCurrency","KRW").containsEntry("moveToBookkeepingEligible",false);
 }
 @Test void clearsOnlyEligibleInformationPreservesRawAndRejectsFinancialException(){
  UUID notice=raw("(광고) Synthetic event","UNRECOGNIZED_SHAPE"),financial=raw("Synthetic unresolved account","ACCOUNT_RESOLUTION_REQUIRED");var original=fixture.money.notification(notice).rawPayload();var p=service.preview(selected("NON_TRANSACTION",notice,financial));
  assertThat(p).containsEntry("selectedCount",2).containsEntry("eligibleCount",1L).containsEntry("excludedCount",1L);
  assertThat(items(p).stream().filter(r->!Boolean.TRUE.equals(r.get("eligible"))).findFirst().orElseThrow()).containsEntry("id",financial).containsKey("exclusionReason").containsKey("nextAction");
  UUID request=UUID.randomUUID();var result=service.execute(new MoneyReviewBatchService.Execute((UUID)p.get("previewId"),request));assertThat(items(result)).extracting(r->r.get("status")).containsExactly("SAVED");
  assertThat(fixture.money.notification(notice).rawPayload()).isEqualTo(original);assertThat(fixture.money.notification(notice).state()).isEqualTo(ProcessingState.PROCESSED);assertThat(fixture.money.notification(financial).state()).isEqualTo(ProcessingState.REVIEW_REQUIRED);
  assertThat(fixture.db.queryForObject("select count(*) from money_transactions where user_id=?",Long.class,fixture.owner)).isZero();
  UUID event=UUID.fromString(items(result).getFirst().get("eventId").toString());new TransactionTemplate(fixture.manager).execute(status->ai.undo(event));assertThat(fixture.money.notification(notice).state()).isEqualTo(ProcessingState.REVIEW_REQUIRED);
 }
 @Test void partialConflictHasStableReplayAndOutcomeReadWithoutDuplicatedWrites(){
  UUID a=raw("(광고) First","UNRECOGNIZED_SHAPE"),b=raw("(광고) Second","UNRECOGNIZED_SHAPE");var p=service.preview(selected("NON_TRANSACTION",a,b));
  new TransactionTemplate(fixture.manager).execute(status->{fixture.db.update("update money_raw_notifications set processing_version=processing_version+1 where id=?",b);return null;});
  var input=new MoneyReviewBatchService.Execute((UUID)p.get("previewId"),UUID.randomUUID());var first=service.execute(input);assertThat(items(first)).extracting(r->r.get("status")).containsExactly("SAVED","CONFLICT");
  long events=fixture.db.queryForObject("select count(*) from money_ai_events where user_id=? and kind='NON_TRANSACTION'",Long.class,fixture.owner);assertThat(events).isEqualTo(1);
  assertThat(service.execute(input)).isEqualTo(service.outcome(input.requestId()));assertThat(fixture.db.queryForObject("select count(*) from money_ai_events where user_id=? and kind='NON_TRANSACTION'",Long.class,fixture.owner)).isEqualTo(events);assertThat(fixture.money.notification(b).state()).isEqualTo(ProcessingState.REVIEW_REQUIRED);
  var changed=service.preview(selected("NON_TRANSACTION",b));assertThatThrownBy(()->service.execute(new MoneyReviewBatchService.Execute((UUID)changed.get("previewId"),input.requestId()))).isInstanceOf(InvalidRequestException.class);
 }
 @Test void filterSnapshotIncludesAllPagesAndDoesNotExpandForNewArrival(){
  for(int i=0;i<51;i++)raw("(광고) Page "+i,"UNRECOGNIZED_SHAPE");var p=service.preview(new MoneyReviewBatchService.Preview("FILTER",null,"PENDING",null,null,null,null,"NON_TRANSACTION"));assertThat(p).containsEntry("selectedCount",51);UUID late=raw("(광고) Late","UNRECOGNIZED_SHAPE");assertThat(items(p)).extracting(r->r.get("id")).doesNotContain(late);assertThat(items(p)).allMatch(r->r.get("amount")==null);
 }
 @Test void outcomesAndPreviewAreOwnerScoped(){
  UUID a=raw("(광고) Owner","UNRECOGNIZED_SHAPE");var p=service.preview(selected("DEFER",a));var cmd=new MoneyReviewBatchService.Execute((UUID)p.get("previewId"),UUID.randomUUID());service.execute(cmd);
  var foreign=new MoneyReviewBatchService(fixture.db,UUID::randomUUID,ai,fixture.money,fixture.json,fixture.manager);assertThatThrownBy(()->foreign.outcome(cmd.requestId())).isInstanceOf(ResourceNotFoundException.class);assertThatThrownBy(()->foreign.execute(cmd)).isInstanceOf(ResourceNotFoundException.class);
 }
 @Test void unsupportedForeignCurrencyAndAccountHintsAreNotBulkInformation(){
  UUID financial=raw("Synthetic 입금 USD 100","UNRECOGNIZED_SHAPE"),hint=raw("Synthetic 계좌 1234 확인","UNRECOGNIZED_SHAPE");
  var preview=service.preview(selected("NON_TRANSACTION",financial,hint));
  assertThat(preview).containsEntry("eligibleCount",0L).containsEntry("excludedCount",2L);
 }
 @Test void reopenOutcomeDoesNotOfferUnsupportedUndo(){
  UUID notice=raw("(광고) Synthetic event","UNRECOGNIZED_SHAPE");
  var defer=service.preview(selected("DEFER",notice));
  var deferred=service.execute(new MoneyReviewBatchService.Execute((UUID)defer.get("previewId"),UUID.randomUUID()));
  assertThat(items(deferred).getFirst()).containsEntry("canUndo",true);
  var reopen=service.preview(selected("REOPEN",notice));
  var reopened=service.execute(new MoneyReviewBatchService.Execute((UUID)reopen.get("previewId"),UUID.randomUUID()));
  assertThat(items(reopened).getFirst()).containsEntry("canUndo",false);
 }
 @Test void financialDraftCannotBeSilentlyPostedByOrdinaryBatch(){UUID raw=merchantRaw("합성 카페","975-******-01-014");var preview=service.preview(new MoneyReviewBatchService.Preview("SELECTED",List.of(new MoneyReviewBatchService.Target(raw,"RAW",true,"LOAN_PAYMENT")),"PENDING",null,null,null,null,"MOVE_TO_BOOKKEEPING"));assertThat(preview).containsEntry("eligibleCount",0L);assertThat(items(preview)).singleElement().satisfies(r->{assertThat(r).containsEntry("chosenFinancialType","LOAN_PAYMENT");assertThat(r.get("exclusionReason").toString()).contains("초안");});service.execute(new MoneyReviewBatchService.Execute((UUID)preview.get("previewId"),UUID.randomUUID()));assertThat(fixture.db.queryForObject("select count(*) from money_transactions",Long.class)).isZero();}
 @Test void unresolvedMeaningBatchPublishesCashDirectionInMonthlyBookkeeping(){
  UUID raw=merchantRaw("분류와 의미가 미정인 상대","975-******-01-014");
  var preview=service.preview(selected("MOVE_TO_BOOKKEEPING",raw));
  assertThat(preview).containsEntry("eligibleCount",1L);
  assertThat(items(preview)).singleElement().satisfies(r->assertThat(r.get("financialImpact").toString()).contains("미확정"));
  var result=service.execute(new MoneyReviewBatchService.Execute((UUID)preview.get("previewId"),UUID.randomUUID()));
  assertThat(items(result)).singleElement().satisfies(r->assertThat(r).containsEntry("status","SAVED"));
  UUID transaction=UUID.fromString(items(result).getFirst().get("transactionId").toString());
  var fact=fixture.money.transaction(transaction);
  LocalDate day=fact.occurredAt().atZone(ZoneId.of("Asia/Seoul")).toLocalDate();
  var ledger=new MoneyAccountLedgerService(fixture.db,()->fixture.owner,fixture.json,fixture.money,
          null,fixture.web,fixture.commands,fixture.manager);
  var workspace=new MoneyBookkeepingWorkspace(fixture.db,()->fixture.owner,ledger,null,fixture.money,
      new MoneyV4ReadService(new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(fixture.db),()->fixture.owner));
  var filter=new MoneyBookkeepingWorkspace.Filter(day.withDayOfMonth(1),day,null,null,null,
          null,false,"KRW",null,null,50,0,false);
  assertThat(items(workspace.bookkeeping(filter))).singleElement().satisfies(r->assertThat(r)
          .containsEntry("id",transaction).containsEntry("provisionalDirection","EXPENSE")
          .containsEntry("canonicalType","UNRESOLVED").containsEntry("baseFinancialType",null));
  assertThat(items(workspace.confirmed(filter))).isEmpty();
  assertThat(fact.categoryId()).isNull();
 }

 MoneyReviewBatchService.Single single(UUID raw,String action){
  var row=ai.item(raw,"RAW",false);
  return new MoneyReviewBatchService.Single(raw,UUID.randomUUID(),action,((Number)row.get("version")).longValue(),(String)row.get("admissionFingerprint"));
 }
 @Test void incomingCashSingleChecksTicketReturnsCanonicalIdAndReplaysOnlyOriginalRequest(){
  UUID raw=bankRaw("입금","합성 급여","975-******-01-014");
  var command=single(raw,"MOVE_TO_BOOKKEEPING");
  var stale=new MoneyReviewBatchService.Single(raw,UUID.randomUUID(),command.action(),command.version(),"outdated");
  assertThat(items(service.single(stale)).getFirst()).containsEntry("status","CONFLICT");
  assertThat(service.single(stale)).isEqualTo(service.outcome(stale.requestId()));
  var result=service.single(command);
  UUID fact=UUID.fromString(items(result).getFirst().get("transactionId").toString());
  assertThat(fixture.db.queryForMap("select type,meaning_state,category_id from money_transactions where id=?",fact))
    .containsEntry("type","INCOME").containsEntry("meaning_state","UNRESOLVED").containsEntry("category_id",null);
  assertThat(service.single(command)).isEqualTo(service.outcome(command.requestId()));
  var changed=new MoneyReviewBatchService.Single(raw,command.requestId(),"DEFER",command.version(),null);
  assertThatThrownBy(()->service.single(changed)).isInstanceOf(InvalidRequestException.class);
  assertThat(items(service.single(single(raw,"MOVE_TO_BOOKKEEPING"))).getFirst()).containsEntry("status","FAILED");
  assertThat(fixture.db.queryForObject("select count(*) from money_transactions",Long.class)).isOne();
  assertThat(fixture.db.queryForObject("select transaction_id from money_transaction_sources where raw_event_id=?",UUID.class,raw)).isEqualTo(fact);
 }
 @Test void reversibleExclusionPreservesAmbiguousAndMarketingEvidenceAndSupportsLegacyRestore(){
  for(String title:List.of("(광고) 대출 상품 안내","로그인 인증번호","출금 원문 근거 부족")){
   UUID raw=raw(title,"UNRECOGNIZED_SHAPE");var original=fixture.money.notification(raw).rawPayload();
   var result=service.single(single(raw,"DEFER"));assertThat(items(result).getFirst()).containsEntry("canUndo",true);
   assertThat(items(service.single(single(raw,"REOPEN"))).getFirst()).containsEntry("status","SAVED");
   assertThat(fixture.money.notification(raw).rawPayload()).isEqualTo(original);
  }
  UUID legacy=raw("(광고) 합성","UNRECOGNIZED_SHAPE");
  var p=service.preview(selected("NON_TRANSACTION",legacy));
  service.execute(new MoneyReviewBatchService.Execute((UUID)p.get("previewId"),UUID.randomUUID()));
  fixture.db.update("update money_raw_notifications set review_deferred=true where id=?",legacy);
  assertThat(items(service.single(single(legacy,"REOPEN"))).getFirst()).containsEntry("status","SAVED");
  assertThat(fixture.money.notification(legacy).state()).isEqualTo(ProcessingState.REVIEW_REQUIRED);
  assertThat(MoneyGateZeroReview.actionable(fixture.db,fixture.owner,legacy,"DEFER")).isTrue();
  assertThat(fixture.db.queryForObject("select count(*) from money_ai_events where subject_id=? and kind='NON_TRANSACTION'",Long.class,legacy)).isOne();
  assertThat(fixture.db.queryForObject("select count(*) from money_transactions",Long.class)).isZero();
 }
 @Test void laterLedgerLinkPreventsReopenAndUndoEvenWhenRawVersionWasNotChanged(){
  UUID raw=merchantRaw("합성 카페","975-******-01-014");
  var defer=service.single(single(raw,"DEFER"));
  UUID event=UUID.fromString(items(defer).getFirst().get("eventId").toString());
  UUID fact=fixture.expense("합성 기존 거래");
  fixture.db.update("insert into money_transaction_sources(transaction_id,user_id,raw_event_id,parse_attempt_id,relationship,evidence) select ?,user_id,raw_event_id,id,'PRIMARY','{}'::jsonb from money_parse_attempts where raw_event_id=?",fact,raw);
  assertThat(items(service.single(single(raw,"REOPEN"))).getFirst()).containsEntry("status","FAILED");
  assertThatThrownBy(()->new TransactionTemplate(fixture.manager).execute(status->ai.undo(event))).isInstanceOf(InvalidRequestException.class);
  assertThat(fixture.db.queryForObject("select count(*) from money_transactions",Long.class)).isOne();
 }
 @Test void mixedSelectedScopeKeepsAvailableRawAndReportsUnavailableRows(){
  UUID valid=raw("인증번호","UNRECOGNIZED_SHAPE"),missing=UUID.randomUUID(),transaction=fixture.expense("합성 생활비");
  var selection=List.of(new MoneyReviewBatchService.Target(valid,"RAW"),new MoneyReviewBatchService.Target(missing,"RAW"),new MoneyReviewBatchService.Target(transaction,"TRANSACTION"));
  var p=service.preview(new MoneyReviewBatchService.Preview("SELECTED",selection,"PENDING",null,null,null,null,"DEFER",true));
  assertThat(p).containsEntry("eligibleCount",1L).containsEntry("excludedCount",2L);
  assertThat(items(p)).extracting(r->r.get("id")).containsExactly(valid,missing,transaction);
  assertThat(items(service.execute(new MoneyReviewBatchService.Execute((UUID)p.get("previewId"),UUID.randomUUID())))).singleElement().satisfies(result->assertThat(result).containsEntry("status","SAVED"));
 }
 @Test void postedBankStatementWithDelayedCallbackBlocksAnotherCashEffect()throws Exception{
  var db=fixture.db;
  for(String migration:List.of("V113__money_statement_reconciliation.sql","V119__money_bank_replay_closeout.sql"))
   db.execute(java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/db/migration",migration)).replace("REFERENCES auth.users","REFERENCES "+fixture.schema+".qa_fixture_users"));
  UUID raw=merchantRaw("합성 카페","975-******-01-014");UUID upload=UUID.randomUUID(),statement=UUID.randomUUID(),row=UUID.randomUUID();
  UUID existing=fixture.expense("명세서로 이미 등록된 현금");
  var earlier=java.sql.Timestamp.from(fixture.money.notification(raw).postedAt().minusSeconds(1800));
  db.update("update money_transactions set amount=5800,occurred_at=? where id=?",earlier,existing);
  db.update("insert into money_statement_uploads(id,user_id,account_id,provider,format,expected_hash,byte_length,expires_at) values(?,?,?,'IBK','CSV','synthetic',10,now())",upload,fixture.owner,fixture.account);
  db.update("insert into money_bank_statements(id,user_id,account_id,upload_id,fingerprint,normalized_fingerprint,provider,currency,verification,date_from,date_to,row_count,outflow,inflow,opening_balance,final_balance) values(?,?,?,?,'testing','testing','IBK','KRW','BANK_PDF_TABLE',current_date,current_date,1,5800,0,55800,50000)",statement,fixture.owner,fixture.account,upload);
  db.update("insert into money_statement_rows(id,user_id,statement_id,account_id,row_number,source_page,occurred_at,direction,amount,balance_after,description,cash_key) values(?,?,?,?,1,1,?,'OUT',5800,50000,'합성 명세','testing')",row,fixture.owner,statement,fixture.account,earlier);
  db.update("insert into money_statement_effects(user_id,account_id,cash_key,transaction_id,row_id) values(?,?,'testing',?,?)",fixture.owner,fixture.account,existing,row);
  var preview=service.preview(selected("MOVE_TO_BOOKKEEPING",raw));
  assertThat(preview).containsEntry("eligibleCount",0L);
  assertThat(items(preview).getFirst().get("exclusionReason").toString()).contains("명세서");
  assertThat(items(service.single(single(raw,"MOVE_TO_BOOKKEEPING"))).getFirst()).containsEntry("status","FAILED");
  assertThat(db.queryForObject("select count(*) from money_transactions",Long.class)).isOne();
 }
}
