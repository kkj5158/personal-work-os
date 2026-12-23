package com.kafka.backend.money;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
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
}
