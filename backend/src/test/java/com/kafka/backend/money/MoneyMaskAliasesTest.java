package com.kafka.backend.money;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.kafka.backend.money.MoneyTypes.*;

class MoneyMaskAliasesTest {
    private static final String FIRST="123-******-45-678",SECOND="123-0123**-45-***",THIRD="***-01****-45-678";
    private static final Instant NOW=Instant.parse("2026-09-15T01:00:00Z");
    private final MoneyAccount base=account("IBK",FIRST,false);
    private final MoneyAccount linked=base.withVerifiedMasks(List.of(SECOND,THIRD));
    private final MoneyAccountResolver resolver=new MoneyAccountResolver();

    private MoneyAccount account(String bank,String primary,boolean archived){
        return new MoneyAccount(UUID.randomUUID(),bank,"계좌",AccountRole.SPENDING,primary,"5678",archived,0);
    }
    private ParseAttempt parse(String mask,String direction){
        UUID id=UUID.randomUUID();
        var raw=new MoneyRawNotification(id,"com.ibk.android.ionebank",null,null,"입출금내역 알림",
            "["+direction+"] 1,200원 합성 카페 "+mask+" 09/15 10:00 / 잔액 15,000원",null,
            NOW,NOW,Map.of(),"test",ProcessingState.RECEIVED,0);
        var parser=new IbkNotificationParserV1();
        return new ParseAttempt(UUID.randomUUID(),id,parser.key(),parser.version(),"PARSED",null,parser.parse(raw),NOW);
    }
    private List<MoneyTransferMatcher.Proposal> proposals(MoneyAccount a,ParseAttempt... attempts){
        return new VerifiedMoneyTransferMatcher(Clock.fixed(NOW.plusSeconds(30),ZoneOffset.UTC))
            .propose(new MoneyTransferMatcher.Context(List.of(a),List.of(attempts),List.of()));
    }
    @Test void onlyExactVerifiedMasksPostBothDirections(){
        for(String mask:List.of(FIRST,SECOND,THIRD))for(String direction:List.of("입금","출금")){
            var attempt=parse(mask,direction);
            var tx=proposals(linked,attempt).getFirst().transaction();
            assertNotNull(tx);
            assertEquals(base.id(),direction.equals("입금")?tx.toAccountId():tx.fromAccountId());
            assertEquals(1,tx.sources().size());
            assertEquals(mask,tx.sources().getFirst().evidence().get(direction.equals("입금")?"destinationAccountHint":"sourceAccountHint"));
        }
        assertEquals("ACCOUNT_RESOLUTION_REQUIRED",proposals(base,parse(SECOND,"입금")).getFirst().evidence().get("reason"));
        assertFalse(resolver.resolve(List.of(linked),"IBK","123-0124**-45-***").resolved());
    }
    @Test void partialAgreementIsOnlyAnOfferAndConflictsAreRejected(){
        assertTrue(MoneyMaskAliases.canOffer(base,List.of(base),SECOND));
        assertFalse(resolver.resolve(List.of(base),"IBK",SECOND).resolved());
        for(String invalid:List.of(FIRST,"123-012345-45-678","999-0123**-45-***","***-******-**-***","12-**","12A**","","123-****-45-678"))
            assertFalse(MoneyMaskAliases.canOffer(base,List.of(base),invalid));
        assertFalse(MoneyMaskAliases.canOffer(linked,List.of(linked),"123-11****-45-678"));
        assertFalse(MoneyMaskAliases.canOffer(base,List.of(base,account("IBK",SECOND,true)),SECOND));
    }
    @Test void ambiguityArchiveAndProviderIsolation(){
        assertFalse(resolver.resolve(List.of(linked),"WOORI",SECOND).resolved());
        assertFalse(resolver.resolve(List.of(account("IBK",FIRST,true).withVerifiedMasks(List.of(SECOND))),"IBK",SECOND).resolved());
        assertEquals("AMBIGUOUS_ACCOUNT",resolver.resolve(List.of(linked,account("IBK",SECOND,false)),"IBK",SECOND).reason());
        assertEquals("AMBIGUOUS_ACCOUNT",resolver.resolve(List.of(linked,account("IBK",FIRST,false).withVerifiedMasks(List.of(SECOND))),"IBK",SECOND).reason());
        assertEquals(base.id(),resolver.resolve(List.of(linked,account("WOORI",SECOND,false)),"IBK",SECOND).account().id());
        assertEquals("PROVIDER_SUFFIX",resolver.resolve(List.of(linked),"IBK","통장(5678)").reason());
    }
    @Test void twoMasksForOneMovementCannotProduceTwoTransactions(){
        var results=proposals(linked,parse(FIRST,"출금"),parse(SECOND,"출금"));
        assertEquals(2,results.size());
        for(var result:results){
            assertNull(result.transaction());
            assertEquals("INDISTINGUISHABLE_TRANSFER_EVIDENCE",result.evidence().get("reason"));
        }
    }
}
