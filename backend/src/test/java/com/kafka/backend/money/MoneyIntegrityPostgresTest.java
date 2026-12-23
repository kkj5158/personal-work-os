package com.kafka.backend.money;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.sql.Timestamp;
import tools.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import static com.kafka.backend.money.MoneyTypes.*;
import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DEV_DB_URL",matches="jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/.+")
class MoneyIntegrityPostgresTest {
    private static final LocalDate FROM=LocalDate.of(2026,9,1);
    private static final Instant AT=Instant.parse("2026-09-26T01:00:00Z");
    private final MoneyUnifiedBookkeepingPostgresTest fixture=new MoneyUnifiedBookkeepingPostgresTest();

    private MoneyIntegrityService service(MoneyUnifiedBookkeepingPostgresTest.Env e,UUID owner){
        var mapper=JsonMapper.builder().findAndAddModules().build();
        var tm=new DataSourceTransactionManager(e.db().getDataSource());
        tm.setNestedTransactionAllowed(true);
        return new MoneyIntegrityService(e.db(),mapper,()->owner,new MoneyCommandService(e.db(),mapper,tm),tm);
    }

    private MoneyAccount account(MoneyService money,String suffix) {
        return money.createAccount(new AccountInput("KAKAO","합성 계좌 "+suffix,AccountRole.SPENDING,null,suffix));
    }

    private MoneyTransaction admit(MoneyService money,MoneyAccount account,boolean debit,int amount,String merchant,
            Instant at,boolean ordinary,String from,String to) {
        var raw=money.ingest(Map.of("sourcePackage","com.kakaobank.channel","idempotencyKey",UUID.randomUUID().toString(),
                "postedAt",at.toString(),"title",(debit?"출금 ":"입금 ")+amount+"원","text",from+" → "+to+" 잔액 900원")).notification();
        var attempt=money.process(raw.id(),new KakaoNotificationParserV1());
        assertThat(attempt.status()).isEqualTo("PARSED");
        var source=VerifiedMoneyTransferMatcher.source(attempt,SourceRelationship.PRIMARY,
                ordinary?"VERIFIED_ORDINARY_AFTER_WAIT":"VERIFIED_CASH_UNRESOLVED");
        var evidence=new LinkedHashMap<String,Object>(source.evidence());
        if(ordinary)evidence.put("meaningProof","VERIFIED_EXTERNAL_ACTIVITY");
        var input=new TransactionInput(debit?TransactionType.EXPENSE:TransactionType.INCOME,
                debit?account.id():null,debit?null:account.id(),attempt.candidate().amount(),"KRW",
                attempt.candidate().occurredAt(),merchant,List.of(new TransactionSource(
                    source.rawEventId(),source.parseAttemptId(),source.relationship(),evidence)));
        return money.transaction(money.recordUnresolvedTransactionId(input));
    }

    private MoneyIntegrityService.Change policy(boolean enabled,long version) {
        return new MoneyIntegrityService.Change(enabled,true,true,true,FROM,version);
    }

    private UUID nativeStatement(MoneyUnifiedBookkeepingPostgresTest.Env e,UUID owner,UUID account,int rows) {
        UUID upload=UUID.randomUUID(),statement=UUID.randomUUID();
        e.db().update("""
            insert into money_statement_uploads(id,user_id,account_id,provider,format,expected_hash,byte_length,expires_at)
            values(?,?,?,'KAKAO','NATIVE_JSON',?,16,now()+interval '1 hour')
            """,upload,owner,account,"c".repeat(64));
        e.db().update("""
            insert into money_bank_statements(id,user_id,account_id,upload_id,fingerprint,normalized_fingerprint,provider,
              currency,verification,date_from,date_to,row_count,outflow,inflow,opening_balance,final_balance,original_source_hash)
            values(?,?,?,?,?,?,'KAKAO','KRW','OWNER_ATTESTED_NATIVE_REPLAY','2026-09-01','2026-10-01',?,0,2000,0,2000,?)
            """,statement,owner,account,upload,UUID.randomUUID().toString(),"d".repeat(64),rows,"e".repeat(64));
        return statement;
    }

    private UUID bankCredit(MoneyUnifiedBookkeepingPostgresTest.Env e,UUID owner,UUID account,UUID statement,
            int order,Instant at,int amount,int balance) {
        UUID id=UUID.randomUUID();
        e.db().update("""
            insert into money_statement_rows(id,user_id,statement_id,account_id,row_number,source_page,occurred_at,
            direction,amount,balance_after,description,cash_key,bank_row_hash,time_precision)
            values(?,?,?,?,?,1,?,'IN',?,?,'합성 은행 원문',?,?,'SECOND')
            """,id,owner,statement,account,order,Timestamp.from(at),amount,balance,id.toString(),
            (order==1?"a":"b").repeat(64));
        return id;
    }

    @Test void verifiedStatementTailPostsOnceAndKeepsItsBankEvidence() {
        fixture.check(e->{
            var owner=MoneyPostgresIntegrationTest.OWNER;
            var account=account(e.money(),"9842");
            var statement=nativeStatement(e,owner,account.id(),2);
            var first=bankCredit(e,owner,account.id(),statement,2,AT,900,900);
            var next=bankCredit(e,owner,account.id(),statement,1,AT.plusSeconds(150),1100,2000);
            e.money().recordStatementCash(first);
            var sut=service(e,owner);
            sut.changePolicy(new MoneyIntegrityService.Change(true,true,true,true,FROM,0L,true));
            assertThat(sut.inspectNow()).containsEntry("statementRowsAppended",1);
            assertThat(sut.inspectNow()).containsEntry("statementRowsAppended",0);
            assertThat(e.db().queryForObject("select count(*) from money_reconciliation_changes where user_id=? and row_id=? and action='REGISTER_CASH'",
                    Integer.class,owner,next)).isEqualTo(1);
            assertThat(e.product().balance(account.id()).amount()).isEqualByComparingTo("2000");
        });
    }

    @Test void exactAnnotatedDisbursementIsNeverOrdinaryIncomeOrAnInventedLoan() {
        fixture.check(e->{
            var owner=MoneyPostgresIntegrationTest.OWNER;
            var account=account(e.money(),"9842");
            var fact=admit(e.money(),account,false,990,"합성 참조",AT,false,"합성 참조","입출금통장(9842)");
            var statement=nativeStatement(e,owner,account.id(),1);
            var row=bankCredit(e,owner,account.id(),statement,1,AT.plusSeconds(2),990,990);
            var sut=service(e,owner);
            var policy=sut.changePolicy(new MoneyIntegrityService.Change(true,true,true,true,FROM,0L,true));
            var command=new MoneyIntegrityService.AnnotateBank(UUID.randomUUID(),policy.version(),
                    List.of(new MoneyIntegrityService.BankAnnotation(row,"a".repeat(64),"e".repeat(64),"LOAN_RECEIPT")));
            assertThat(sut.annotateBank(command)).containsEntry("status","APPLIED");
            assertThat(sut.annotateBank(command)).containsEntry("status","APPLIED");
            var run=sut.inspectNow();
            assertThat(run).containsEntry("applied",1);
            assertThat(new MoneyOwnerFinancialDecision(e.db(),owner).fact(fact.id(),false))
                    .containsEntry("display_type","LOAN_RECEIPT").containsEntry("relationStatus","LOAN_LINK_PENDING")
                    .containsEntry("loan_id",null);
            assertThat(e.money().transaction(fact.id()).sources()).isEqualTo(fact.sources());
            assertThat(e.money().transaction(fact.id()).type()).isEqualTo(TransactionType.INCOME);
            assertThat(sut.undo((UUID)run.get("id"),true,new MoneyIntegrityService.Undo(UUID.randomUUID())))
                    .containsEntry("status","APPLIED");
            assertThat(sut.inspectNow()).containsEntry("applied",0);
        });
    }

    @Test void installmentHistoryCoveredByManualCheckpointDoesNotChangeLiveCash() {
        fixture.check(e->{
            var owner=MoneyPostgresIntegrationTest.OWNER;
            var account=account(e.money(),"9842");
            e.db().update("update money_accounts set fund_group='SAVINGS',savings_subtype='INSTALLMENT' where user_id=? and id=?",
                    owner,account.id());
            var statement=nativeStatement(e,owner,account.id(),2);
            var first=bankCredit(e,owner,account.id(),statement,2,AT,900,900);
            var second=bankCredit(e,owner,account.id(),statement,1,AT.plusSeconds(86400),1100,2000);
            e.db().update("update money_statement_rows set time_precision='DAY' where id in (?,?)",first,second);
            e.db().update("insert into money_balance_checkpoints(id,user_id,account_id,amount,verified_at) values(?,?,?,?,?)",
                    UUID.randomUUID(),owner,account.id(),2000,Timestamp.from(AT.plusSeconds(172800)));
            var sut=service(e,owner);
            sut.changePolicy(new MoneyIntegrityService.Change(true,true,true,true,FROM,0L,true));
            assertThat(sut.inspectNow()).containsEntry("statementRowsAppended",2);
            assertThat(sut.inspectNow()).containsEntry("statementRowsAppended",0);
            assertThat(e.product().balance(account.id()).amount()).isEqualByComparingTo("2000");
            assertThat(e.db().queryForObject("""
                select count(*) from money_statement_effects x join money_transactions t on t.user_id=x.user_id and t.id=x.transaction_id
                where x.user_id=? and x.account_id=? and t.occurrence_precision='DAY'
                """,Integer.class,owner,account.id())).isEqualTo(2);
        });
    }

    @Test void independentlyMatchingNotificationAcquiresOnlyOneStatementLink() {
        fixture.check(e->{
            var owner=MoneyPostgresIntegrationTest.OWNER;
            var account=account(e.money(),"9842");
            var fact=admit(e.money(),account,false,990,"합성 참조",AT,false,"합성 참조","입출금통장(9842)");
            e.money().finishProcessing(fact.sources().getFirst().rawEventId(),ProcessingState.PROCESSED,"POSTED");
            var row=bankCredit(e,owner,account.id(),nativeStatement(e,owner,account.id(),1),1,AT.plusSeconds(1),990,900);
            var sut=service(e,owner);
            sut.changePolicy(new MoneyIntegrityService.Change(true,true,true,true,FROM,0L,true));
            assertThat(sut.inspectNow()).containsEntry("statementSourcesLinked",1).containsEntry("statementRowsAppended",0);
            assertThat(sut.inspectNow()).containsEntry("statementSourcesLinked",0);
            assertThat(e.db().queryForObject("select transaction_id from money_statement_effects where user_id=? and row_id=?",
                    UUID.class,owner,row)).isEqualTo(fact.id());
            assertThat(e.money().transaction(fact.id()).occurredAt()).isEqualTo(fact.occurredAt());
        });
    }

    @Test void ownerOptInQueueUndoAndPausePreserveCashAndDoNotReplayUndoneEvidence(){
        fixture.check(e->{
            var owner=MoneyPostgresIntegrationTest.OWNER;
            var sut=service(e,owner);
            var spending=account(e.money(),"9842");
            var admitted=admit(e.money(),spending,true,900,"합성 카페",AT,true,"입출금통장(9842)","합성 카페");
            var cash=e.product().balance(spending.id()).amount();
            assertThat(sut.preview(new MoneyIntegrityService.Trial(FROM,true,true,true))).containsEntry("examined",1);
            sut.processDue();
            assertThat(e.money().transaction(admitted.id()).meaningState()).isEqualTo("UNRESOLVED");
            sut.changePolicy(policy(true,0));
            sut.processDue();
            assertThat(e.money().transaction(admitted.id()).meaningState()).isEqualTo("CONFIRMED");
            assertThat(e.product().balance(spending.id()).amount()).isEqualByComparingTo(cash);
            assertThat(e.money().transaction(admitted.id()).sources()).isEqualTo(admitted.sources());
            UUID run=(UUID)sut.history().getFirst().get("id");
            var undo=new MoneyIntegrityService.Undo(UUID.randomUUID());
            assertThat(sut.undo(run,true,undo)).containsEntry("status","APPLIED");
            assertThat(sut.undo(run,true,undo)).containsEntry("status","APPLIED");
            e.db().update("update money_transaction_sources set parse_attempt_id=parse_attempt_id where transaction_id=?",admitted.id());
            sut.processDue();
            assertThat(e.money().transaction(admitted.id()).meaningState()).isEqualTo("UNRESOLVED");
            assertThat(sut.inspectNow()).containsEntry("applied",0);
            sut.changePolicy(policy(false,1));
            var later=admit(e.money(),spending,true,1200,"합성 편의점",AT.plusSeconds(60),true,"입출금통장(9842)","합성 편의점");
            sut.processDue();
            assertThat(e.money().transaction(later.id()).meaningState()).isEqualTo("UNRESOLVED");
            sut.changePolicy(policy(true,2));
            assertThat(sut.inspectNow()).containsEntry("applied",1);
            assertThat(e.money().transaction(later.id()).meaningState()).isEqualTo("CONFIRMED");
            var fresh=admit(e.money(),spending,true,1650,"합성 약국",AT.plusSeconds(120),true,"입출금통장(9842)","합성 약국");
            sut.processDue();
            assertThat(e.money().transaction(fresh.id()).meaningState()).isEqualTo("CONFIRMED");
            sut.changePolicy(policy(false,3));
            assertThatThrownBy(sut::inspectNow).hasMessageContaining("일시정지");
        });
    }

    @Test void verifiedSameClockOwnedTransferRetainsTwoCashLegsAndRestoresBothFacts(){
        fixture.check(e->{
            var sut=service(e,MoneyPostgresIntegrationTest.OWNER);
            var a=account(e.money(),"9842");
            var b=account(e.money(),"9843");
            var debit=admit(e.money(),a,true,2000,"입출금통장(9843)",AT,false,"입출금통장(9842)","입출금통장(9843)");
            var credit=admit(e.money(),b,false,2000,"입출금통장(9842)",AT,false,"입출금통장(9842)","입출금통장(9843)");
            var aBalance=e.product().balance(a.id()).amount();
            var bBalance=e.product().balance(b.id()).amount();
            sut.changePolicy(policy(true,0));
            var run=sut.inspectNow();
            assertThat(run).containsEntry("applied",1);
            assertThat(e.money().transaction(debit.id()).type()).isEqualTo(TransactionType.TRANSFER);
            assertThat(e.money().transaction(credit.id()).mergedInto()).isEqualTo(debit.id());
            assertThat(e.product().balance(a.id()).amount()).isEqualByComparingTo(aBalance);
            assertThat(e.product().balance(b.id()).amount()).isEqualByComparingTo(bBalance);
            assertThat(sut.undo((UUID)run.get("id"),true,new MoneyIntegrityService.Undo(UUID.randomUUID()))).containsEntry("status","APPLIED");
            assertThat(e.money().transaction(debit.id()).type()).isEqualTo(TransactionType.EXPENSE);
            assertThat(e.money().transaction(credit.id()).type()).isEqualTo(TransactionType.INCOME);
            assertThat(e.money().transaction(debit.id()).sources()).isEqualTo(debit.sources());
            assertThat(e.money().transaction(credit.id()).sources()).isEqualTo(credit.sources());
            assertThat(e.product().balance(a.id()).amount()).isEqualByComparingTo(aBalance);
            assertThat(e.product().balance(b.id()).amount()).isEqualByComparingTo(bBalance);
        });
    }

    @Test void workerCapsEachRunAndDoesNotTouchAnotherOwnerOrUnverifiedCash(){
        fixture.check(e->{
            var owner=MoneyPostgresIntegrationTest.OWNER;
            var sut=service(e,owner);
            var a=account(e.money(),"9842");
            for(int i=0;i<27;i++)fixture.tx(e,a.id(),true,10+i,true);
            var otherId=UUID.randomUUID();
            e.db().update("insert into auth.users(id) values(?)",otherId);
            var mapper=JsonMapper.builder().build();
            var other=new MoneyService(e.db(),()->otherId,mapper);
            var otherAccount=account(other,"9843");
            var otherRow=admit(other,otherAccount,true,1000,"합성 카페",AT,true,"입출금통장(9843)","합성 카페");
            sut.changePolicy(policy(true,0));
            assertThat(sut.inspectNow()).containsEntry("scanned",25).containsEntry("applied",0);
            assertThat(sut.inspectNow()).containsEntry("scanned",2).containsEntry("applied",0);
            assertThat(other.transaction(otherRow.id()).meaningState()).isEqualTo("UNRESOLVED");
            assertThat(service(e,otherId).history()).isEmpty();
        });
    }

    @Test void v6ReconsidersPreviouslyObservedCashAndSeparatesEstimateFromConfirmedTotals(){
        fixture.check(e->{
            var owner=MoneyPostgresIntegrationTest.OWNER;
            var sut=service(e,owner);
            var spending=account(e.money(),"9842");
            var admitted=admit(e.money(),spending,true,900,"합성 외부거래",AT,false,
                    "입출금통장(9842)","합성 외부거래");
            var mapper=JsonMapper.builder().findAndAddModules().build();
            var meaning=new MoneyMeaningService(e.db(),()->owner,mapper);
            meaning.saveTracking(new MoneyMeaningService.TrackingInput(List.of(spending.id()),List.of(),0L));
            var cash=e.product().balance(spending.id()).amount();
            sut.changePolicy(policy(true,0));
            sut.processDue();
            assertThat(e.money().transaction(admitted.id()).meaningState()).isEqualTo("UNRESOLVED");
            var preview=sut.preview(new MoneyIntegrityService.Trial(FROM,true,true,true,true));
            assertThat(((Map<?,?>)preview.get("counts")).containsKey("ESTIMATE")).isTrue();
            var v6=sut.changePolicy(new MoneyIntegrityService.Change(true,true,true,true,FROM,1L,true));
            assertThat(v6.estimate()).isTrue();
            sut.processDue();
            var reads=new MoneyV4ReadService(new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(e.db()),()->owner);
            assertThat(reads.summary(FROM,FROM.plusMonths(1).minusDays(1),"KRW",null).consumption()).isEqualByComparingTo("900");
            assertThat(reads.summary(FROM,FROM.plusMonths(1).minusDays(1),"KRW",null,true).consumption()).isEqualByComparingTo("0");
            assertThat(e.product().balance(spending.id()).amount()).isEqualByComparingTo(cash);
            assertThat(e.money().transaction(admitted.id()).sources()).isEqualTo(admitted.sources());
            var run=(UUID)sut.history().stream().filter(receipt->((Number)receipt.get("policy_version")).longValue()==v6.version())
                    .findFirst().orElseThrow().get("id");
            assertThat(sut.undo(run,true,new MoneyIntegrityService.Undo(UUID.randomUUID()))).containsEntry("status","APPLIED");
            assertThat(sut.inspectNow()).containsEntry("applied",0);
            assertThat(sut.undoTracking(new MoneyIntegrityService.Undo(UUID.randomUUID()))).containsEntry("status","APPLIED");
            assertThat(reads.summary(FROM,FROM.plusMonths(1).minusDays(1),"KRW",null).consumption()).isEqualByComparingTo("0");
            var firstSeen=admit(e.money(),spending,true,1200,"새로운 합성 외부거래",AT.plusSeconds(120),false,
                    "입출금통장(9842)","새로운 합성 외부거래");
            sut.processDue();
            assertThat(e.money().transaction(firstSeen.id()).meaningState()).isEqualTo("CONFIRMED");
        });
    }

    @Test void observedLoanDebitContributesTotalWithoutInventingAnAllocationOrOwnerDecision(){
        fixture.check(e->{
            var owner=MoneyPostgresIntegrationTest.OWNER;
            var sut=service(e,owner);
            var spending=account(e.money(),"9842");
            var admitted=admit(e.money(),spending,true,990,"합성 대출상환",AT,false,
                    "입출금통장(9842)","합성 대출상환");
            var mapper=JsonMapper.builder().findAndAddModules().build();
            new MoneyMeaningService(e.db(),()->owner,mapper).saveTracking(
                    new MoneyMeaningService.TrackingInput(List.of(spending.id()),List.of(),0L));
            var cash=e.product().balance(spending.id()).amount();
            sut.changePolicy(new MoneyIntegrityService.Change(true,true,true,true,FROM,0L,true));
            var run=sut.inspectNow();
            assertThat(run).containsEntry("applied",1);
            assertThat(new MoneyOwnerFinancialDecision(e.db(),owner).fact(admitted.id(),false))
                    .containsEntry("display_type","LOAN_PAYMENT").containsEntry("relationStatus","LOAN_SPLIT_PENDING")
                    .containsEntry("decisionActorId",null).containsEntry("loan_id",null).containsEntry("principal",null);
            var reads=new MoneyV4ReadService(new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(e.db()),()->owner);
            var actual=reads.summary(FROM,FROM.plusMonths(1).minusDays(1),"KRW",null);
            assertThat(actual.loanRepayment()).isEqualByComparingTo("990");
            assertThat(actual.consumption()).isEqualByComparingTo("0");
            assertThat(reads.summary(FROM,FROM.plusMonths(1).minusDays(1),"KRW",null,true).loanRepayment()).isEqualByComparingTo("0");
            assertThat(e.product().balance(spending.id()).amount()).isEqualByComparingTo(cash);
            assertThat(e.money().transaction(admitted.id()).sources()).isEqualTo(admitted.sources());
            assertThat(sut.undo((UUID)run.get("id"),true,new MoneyIntegrityService.Undo(UUID.randomUUID())))
                    .containsEntry("status","APPLIED");
            assertThat(new MoneyOwnerFinancialDecision(e.db(),owner).fact(admitted.id(),false))
                    .containsEntry("display_type","UNRESOLVED");
            assertThat(sut.inspectNow()).containsEntry("applied",0);
        });
    }

    @Test void matchingAtmCashLegsKeepTheirOwnTimesAndUndoTogether(){
        fixture.check(e->{
            var owner=MoneyPostgresIntegrationTest.OWNER;
            var sut=service(e,owner);
            var account=account(e.money(),"9842");
            var credit=admit(e.money(),account,false,33000,"합성 ATM입금",AT,false,"합성 ATM입금","입출금통장(9842)");
            var debit=admit(e.money(),account,true,33000,"합성 ATM출금",AT.plusSeconds(120),false,"입출금통장(9842)","합성 ATM출금");
            e.db().update("update money_transactions set observed_direction=type where user_id=? and id in (?,?)",owner,credit.id(),debit.id());
            var cash=e.product().balance(account.id()).amount();
            sut.changePolicy(new MoneyIntegrityService.Change(true,true,true,true,FROM,0L,true));
            var run=sut.inspectNow();
            assertThat(run).containsEntry("applied",1).containsEntry("failed",0);
            assertThat(e.money().transaction(credit.id()).occurredAt()).isEqualTo(credit.occurredAt());
            assertThat(e.money().transaction(debit.id()).occurredAt()).isEqualTo(debit.occurredAt());
            assertThat(e.money().transaction(credit.id()).type()).isEqualTo(TransactionType.INCOME);
            assertThat(e.money().transaction(debit.id()).type()).isEqualTo(TransactionType.EXPENSE);
            assertThat(e.product().balance(account.id()).amount()).isEqualByComparingTo(cash);
            assertThat(new MoneyOwnerFinancialDecision(e.db(),owner).fact(debit.id(),false)).containsEntry("display_type","TRANSFER");
            assertThat(sut.undo((UUID)run.get("id"),true,new MoneyIntegrityService.Undo(UUID.randomUUID()))).containsEntry("status","APPLIED");
            assertThat(e.money().transaction(credit.id()).meaningState()).isEqualTo("UNRESOLVED");
            assertThat(e.money().transaction(debit.id()).meaningState()).isEqualTo("UNRESOLVED");
        });
    }

    @Test void auditedAutomaticClassificationKeptExistingCashPairOutOfIncomeAndConsumption() {
        fixture.check(e->{
            var owner=MoneyPostgresIntegrationTest.OWNER;
            var sut=service(e,owner);
            var account=account(e.money(),"9842");
            var credit=admit(e.money(),account,false,33000,"합성 ATM입금",AT,false,"합성 ATM입금","입출금통장(9842)");
            var debit=admit(e.money(),account,true,33000,"합성 ATM출금",AT.plusSeconds(120),false,"입출금통장(9842)","합성 ATM출금");
            e.db().update("update money_transactions set observed_direction=type where user_id=? and id in (?,?)",owner,credit.id(),debit.id());
            sut.changePolicy(new MoneyIntegrityService.Change(true,true,true,true,FROM,0L,true));
            var run=sut.inspectNow();
            assertThat(run).containsEntry("applied",1);
            var paired=e.money().transaction(credit.id());
            e.db().update("update money_transactions set version=version+1 where user_id=? and id=?",owner,credit.id());
            e.db().update("""
                insert into money_integrity_change(user_id,id,run_id,transaction_id,action,proof_ref,proof_fingerprint,before_value,after_value)
                values (?,gen_random_uuid(),?,?,'CATEGORY',?,repeat('c',64),
                  jsonb_build_object('version',?::bigint,'type','INCOME','meaning','CONFIRMED'),
                  jsonb_build_object('version',?::bigint,'type','INCOME','meaning','CONFIRMED'))
                """,owner,run.get("id"),credit.id(),credit.id(),paired.version(),paired.version()+1);
            var read=new MoneyOwnerFinancialDecision(e.db(),owner);
            assertThat(read.fact(credit.id(),false)).containsEntry("display_type","TRANSFER");
            assertThat(read.fact(debit.id(),false)).containsEntry("display_type","TRANSFER");
            sut.changePolicy(new MoneyIntegrityService.Change(true,true,true,true,FROM,1L,true));
            assertThat(sut.inspectNow()).containsEntry("applied",0).containsEntry("review",0).containsEntry("failed",0);
            e.db().update("update money_transactions set version=version+1 where user_id=? and id=?",owner,credit.id());
            assertThat(read.fact(credit.id(),false)).containsEntry("display_type","INCOME");
            assertThat(read.fact(debit.id(),false)).containsEntry("display_type","EXPENSE");
        });
    }
}
