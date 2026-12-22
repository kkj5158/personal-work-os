package com.kafka.backend.money;

import com.kafka.backend.common.ResourceNotFoundException;
import com.kafka.backend.common.InvalidRequestException;
import com.kafka.backend.common.OptimisticLockConflictException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.support.TransactionTemplate;
import static com.kafka.backend.money.MoneyTypes.*;
import static org.assertj.core.api.Assertions.*;

@EnabledIf("com.kafka.backend.money.MoneyPostgresIntegrationTest#contractFixture")
class MoneyNotificationAccountResolutionPostgresTest {
    private static final String IBK = "com.ibk.android.ionebank";
    private static final String OLD_MASK = "836-******-02-058";
    private static final String NEW_MASK = "836-0712**-02-***";
    private static final Instant START = Instant.parse("2026-09-15T01:00:00Z");
    private final MoneyRecommendationPostgresTest fixture = new MoneyRecommendationPostgresTest();

    @BeforeEach void setUp() throws Exception {
        fixture.create();
        fixture.db.execute(Files.readString(Path.of("src/main/resources/db/migration/R__money_financial_evidence_engine.sql")));
    }
    @AfterEach void tearDown() { fixture.cleanup(); }

    @Test void changedIbkMaskNeedsExactAccountEvidenceForBothDirections() {
        var legacy = account("IBK", "Synthetic legacy IBK", OLD_MASK, "2058");
        var legacyIn = ibk("입금", OLD_MASK, 0);
        var legacyOut = ibk("출금", OLD_MASK, 2);
        var unboundIn = ibk("입금", NEW_MASK, 4);
        var unboundOut = ibk("출금", NEW_MASK, 6);

        assertThat(worker().runOwner(fixture.owner)).isEqualTo(2);
        assertThat(fixture.money.notification(legacyIn).state()).isEqualTo(ProcessingState.PROCESSED);
        assertThat(fixture.money.notification(legacyOut).state()).isEqualTo(ProcessingState.PROCESSED);

        var diag = diagnostic();
        for (UUID id : List.of(unboundIn, unboundOut)) {
            var result = diag.reparseDiagnostic(id);
            assertThat(result).containsEntry("reason", "ACCOUNT_RESOLUTION_REQUIRED")
                .containsEntry("sourceHistoryWrites", 0).containsEntry("financialWrites", 0)
                .containsEntry("executionSupported", false).containsEntry("existingSourceLinks", 0L);
            assertThat(section(result, "previousAttempt")).containsEntry("ownedAccountResolutionReason", "UNKNOWN_ACCOUNT");
            assertThat(section(result, "currentParser")).containsEntry("ownedAccountResolutionReason", "UNKNOWN_ACCOUNT")
                .containsEntry("oppositeAccountResolutionReason", "MISSING_HINT").containsEntry("resolvedAccountId", null);
            assertThat(result.toString()).doesNotContain(NEW_MASK, OLD_MASK);
            assertThat(fixture.money.attempts(id)).hasSize(1);
        }

        // A synthetic registry with an independently established exact reference can admit the new shape.
        var newAccount = account("IBK", "Synthetic registered IBK reference", NEW_MASK, null);
        assertThat(section(diag.reparseDiagnostic(unboundIn), "currentParser")).containsEntry("resolvedAccountId", newAccount.id());
        assertThat(section(diag.reparseDiagnostic(legacyIn), "currentParser")).containsEntry("resolvedAccountId", legacy.id());
        var newIn = ibk("입금", NEW_MASK, 12);
        var newOut = ibk("출금", NEW_MASK, 14);
        assertThat(ibk("출금", NEW_MASK, 14)).isEqualTo(newOut);
        assertThat(worker().runOwner(fixture.owner)).isEqualTo(2);
        assertThat(worker().runOwner(fixture.owner)).isZero();

        for (UUID id : List.of(legacyIn, legacyOut, newIn, newOut)) {
            var links = fixture.db.queryForList("select transaction_id from money_transaction_sources where raw_event_id=?", UUID.class, id);
            assertThat(links).hasSize(1);
            assertThat(fixture.web.bookkeepingRow(links.getFirst())).containsEntry("categoryId", null);
        }
        assertThat(fixture.db.queryForObject("select count(*) from money_transactions", Long.class)).isEqualTo(4L);
        assertThat(pending()).extracting(row -> row.get("id")).containsExactlyInAnyOrder(unboundIn, unboundOut);
    }

    @Test void verifiedAliasPreservesReviewAndSupportsRevocationWithoutReposting() {
        var original=account("IBK","Synthetic verified alias",OLD_MASK,"2058");
        var first=ibk("입금",NEW_MASK,0);
        var second=ibk("출금",NEW_MASK,2);
        assertThat(worker().runOwner(fixture.owner)).isZero();
        var options=fixture.money.maskOptions(original.id());
        assertThat(options).hasSize(1);
        var option=options.getFirst();
        assertThat(option.count()).isEqualTo(2);
        assertThat(option.mask()).isEqualTo(NEW_MASK);
        var command=new MoneyMaskAliases.Change(original.version(),option.attemptId(),true,true);
        var other=MoneyPostgresIntegrationTest.service(fixture.db,UUID.randomUUID());
        assertThatThrownBy(()->other.changeMask(original.id(),command)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(()->fixture.money.changeMask(original.id(),
            new MoneyMaskAliases.Change(original.version(),option.attemptId(),true,false)))
            .isInstanceOf(com.kafka.backend.common.InvalidRequestException.class);

        var tx=new org.springframework.transaction.support.TransactionTemplate(fixture.manager);
        var linked=tx.execute(status->fixture.money.changeMask(original.id(),command));
        assertThat(linked.verifiedMasks()).containsExactly(NEW_MASK);
        assertThat(linked.maskedReference()).isEqualTo(OLD_MASK);
        assertThat(fixture.json.writeValueAsString(linked)).doesNotContain("verifiedMasks",NEW_MASK);
        assertThatThrownBy(()->fixture.money.changeMask(original.id(),command))
            .isInstanceOf(com.kafka.backend.common.OptimisticLockConflictException.class);
        assertThat(pending()).hasSize(2).allSatisfy(row->assertThat(row).containsEntry("accountId",original.id()));
        assertThat(worker().runOwner(fixture.owner)).isZero();
        assertThat(fixture.db.queryForObject("select count(*) from money_transactions",Long.class)).isZero();
        for(UUID raw:List.of(first,second)){
            assertThat(fixture.money.notification(raw).state()).isEqualTo(ProcessingState.REVIEW_REQUIRED);
            assertThat(fixture.money.attempts(raw)).hasSize(1);
        }

        var incoming=ibk("입금",NEW_MASK,20);
        var outgoing=ibk("출금",OLD_MASK,22);
        assertThat(ibk("입금",NEW_MASK,20)).isEqualTo(incoming);
        assertThat(worker().runOwner(fixture.owner)).isEqualTo(2);
        var unlinked=tx.execute(status->fixture.money.changeMask(original.id(),
            new MoneyMaskAliases.Change(linked.version(),option.attemptId(),false,false)));
        assertThat(unlinked.verifiedMasks()).isEmpty();
        assertThat(unlinked.maskedReference()).isEqualTo(OLD_MASK);
        assertThat(pending()).hasSize(2).allSatisfy(row->assertThat(row).containsEntry("accountId",null));
        var blocked=ibk("출금",NEW_MASK,40);
        assertThat(worker().runOwner(fixture.owner)).isZero();
        assertThat(fixture.money.notification(blocked).state()).isEqualTo(ProcessingState.REVIEW_REQUIRED);
        for(UUID raw:List.of(incoming,outgoing)){
            assertThat(fixture.db.queryForList("select transaction_id from money_transaction_sources where raw_event_id=?",UUID.class,raw)).hasSize(1);
        }
        assertThat(fixture.db.queryForObject("select count(*) from money_transactions",Long.class)).isEqualTo(2L);
    }

    @Test void kakaoKnownOwnAccountAndUnboundOtherSideAreVisibleInBothAttempts() {
        var own = account("KAKAO", "Synthetic Kakao", null, "0042");
        var raw = ingest("com.kakaobank.channel", "입금 8,000원", "적금(0073) → 입출금통장(0042) 잔액 80,000원", START);
        assertThat(worker().runOwner(fixture.owner)).isZero();
        var result = diagnostic().reparseDiagnostic(raw);
        assertThat(result).containsEntry("reason", "ACCOUNT_RESOLUTION_REQUIRED");
        assertThat(section(result, "previousAttempt")).containsEntry("ownedAccountResolutionReason", "PROVIDER_SUFFIX")
            .containsEntry("oppositeAccountResolutionReason", "UNKNOWN_ACCOUNT");
        assertThat(section(result, "currentParser")).containsEntry("resolvedAccountId", own.id())
            .containsEntry("oppositeAccountResolutionReason", "UNKNOWN_ACCOUNT");
        assertThat(pending()).singleElement().satisfies(row -> assertThat(row)
            .containsEntry("id", raw).containsEntry("accountId", own.id()));
        assertThat(result.toString()).doesNotContain("0073", "0042");
        assertThat(fixture.money.attempts(raw)).hasSize(1);
        assertThat(fixture.db.queryForObject("select count(*) from money_transactions", Long.class)).isZero();
    }

    @Test void verifiedAliasReservesItsIdentityAcrossLaterAccountOperations() throws Exception {
        var original=account("IBK","Synthetic reserved alias",OLD_MASK,"2058");
        var other=account("IBK","Synthetic unrelated account",null,null);
        var crossBank=account("WOORI","Synthetic other bank",NEW_MASK,null);
        ibk("입금",NEW_MASK,0);
        assertThat(worker().runOwner(fixture.owner)).isZero();
        var option=fixture.money.maskOptions(original.id()).getFirst();
        var change=new MoneyMaskAliases.Change(original.version(),option.attemptId(),true,true);
        var tx=new TransactionTemplate(fixture.manager);
        try(var executor=Executors.newFixedThreadPool(2)){
            var attempts=List.of(executor.submit(()->registerOrConflict(tx,original.id(),change)),
                executor.submit(()->registerOrConflict(tx,original.id(),change)));
            assertThat(List.of(attempts.get(0).get(15,TimeUnit.SECONDS),attempts.get(1).get(15,TimeUnit.SECONDS)))
                .containsExactlyInAnyOrder(true,false);
        }
        var linked=fixture.money.account(original.id());
        assertThat(linked.verifiedMasks()).containsExactly(NEW_MASK);
        assertThatThrownBy(()->tx.execute(status->account("IBK","Synthetic new conflicting",NEW_MASK,null)))
            .isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(()->tx.execute(status->fixture.money.updateAccount(other.id(),
            new AccountUpdate(other.version(),new AccountInput("IBK",other.displayName(),AccountRole.SPENDING,NEW_MASK,null)))))
            .isInstanceOf(InvalidRequestException.class);
        assertThat(fixture.money.providerImpact(crossBank.id(),"IBK").collision()).isTrue();
        assertThatThrownBy(()->fixture.money.providerImpact(linked.id(),"WOORI")).isInstanceOf(InvalidRequestException.class);

        var archived=tx.execute(status->fixture.money.archiveAccount(linked.id(),new ArchiveAccount(linked.version(),true)));
        assertThatThrownBy(()->tx.execute(status->account("IBK","Synthetic archived conflict",NEW_MASK,null)))
            .isInstanceOf(InvalidRequestException.class);
        var restored=tx.execute(status->fixture.money.archiveAccount(archived.id(),new ArchiveAccount(archived.version(),false)));
        assertThat(restored.verifiedMasks()).containsExactly(NEW_MASK);
        assertThat(new MoneyAccountManagementService(fixture.db,()->fixture.owner,fixture.money).eligibility(restored.id()).reasons())
            .contains("은행 알림 마스킹 연결 이력");
    }

    @Test void registrationRevalidatesTheLatestEligibleParseAndCurrency() {
        var original=account("IBK","Synthetic latest alias",OLD_MASK,"2058");
        UUID id=ibk("입금",NEW_MASK,0);
        assertThat(worker().runOwner(fixture.owner)).isZero();
        var prior=fixture.money.maskOptions(original.id()).getFirst();
        var tx=new TransactionTemplate(fixture.manager);
        var latest=tx.execute(status->fixture.money.process(id,new IbkNotificationParserV1()));
        fixture.money.finishProcessing(id,ProcessingState.REVIEW_REQUIRED,"ACCOUNT_RESOLUTION_REQUIRED");
        assertThat(fixture.money.maskOptions(original.id())).singleElement()
            .satisfies(option->assertThat(option.attemptId()).isEqualTo(latest.id()));
        assertThatThrownBy(()->tx.execute(status->fixture.money.changeMask(original.id(),
            new MoneyMaskAliases.Change(original.version(),prior.attemptId(),true,true)))).isInstanceOf(InvalidRequestException.class);
        fixture.db.update("update money_raw_notifications set review_deferred=true where id=?",id);
        var command=new MoneyMaskAliases.Change(original.version(),latest.id(),true,true);
        assertThatThrownBy(()->tx.execute(status->fixture.money.changeMask(original.id(),command))).isInstanceOf(InvalidRequestException.class);
        UUID foreignCurrency=fixture.money.ingest(Map.of("sourcePackage",IBK,"title","입출금내역 알림",
            "text","[입금] 700원 합성 거래처 "+NEW_MASK+" 09/15 10:02 / 잔액 30000원",
            "postedAt",START.plusSeconds(120).toString(),"currency","USD")).notification().id();
        assertThat(worker().runOwner(fixture.owner)).isZero();
        assertThat(fixture.money.notification(foreignCurrency).processingReason()).isEqualTo("UNSUPPORTED_CURRENCY_OR_SOURCE");
        assertThat(fixture.money.maskOptions(original.id())).isEmpty();
        assertThatThrownBy(()->tx.execute(status->fixture.money.changeMask(original.id(),command))).isInstanceOf(InvalidRequestException.class);
        assertThat(fixture.money.account(original.id()).version()).isEqualTo(original.version());
    }

    private boolean registerOrConflict(TransactionTemplate tx,UUID id,MoneyMaskAliases.Change change) {
        try {
            tx.executeWithoutResult(status->fixture.money.changeMask(id,change));
            return true;
        } catch(OptimisticLockConflictException conflict) {
            return false;
        }
    }

    @Test void verifiedCashKeepsUnresolvedMeaningAndAppearsOnceInUnifiedBookkeeping() {
        account("IBK", "Synthetic verified account", NEW_MASK, null);
        UUID in = ibk("입금", NEW_MASK, 20, "합성 지급처");
        UUID out = ibk("출금", NEW_MASK, 22, "합성 이용처");
        UUID special = ibk("입금", NEW_MASK, 24, "합성 취소");

        assertThat(worker().runOwner(fixture.owner)).isEqualTo(3);
        assertThat(worker().runOwner(fixture.owner)).isZero();
        for (UUID id : List.of(in, out)) {
            var links = fixture.db.queryForList("select transaction_id from money_transaction_sources where raw_event_id=?", UUID.class, id);
            assertThat(links).hasSize(1);
            UUID fact = links.getFirst();
            assertThat(fixture.money.transaction(fact).meaningState()).isEqualTo("UNRESOLVED");
            assertThat(fixture.web.v4Book(fact, false))
                .containsEntry("interpretationStatus", "PROVISIONAL").containsEntry("categoryId", null)
                .containsEntry("financialType", id.equals(in) ? "INCOME" : "EXPENSE");
        }
        var unified = new MoneyUnifiedBookkeepingService(fixture.db, () -> fixture.owner, fixture.json,
            fixture.money, fixture.product, fixture.web, null, fixture.commands);
        var ledger = new MoneyAccountLedgerService(fixture.db, () -> fixture.owner, fixture.json, fixture.money,
            unified, fixture.web, fixture.commands, fixture.manager);
        var workspace = new MoneyBookkeepingWorkspace(fixture.db, () -> fixture.owner, ledger, null, fixture.money,
                new MoneyV4ReadService(new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(fixture.db), () -> fixture.owner));
        var controller = new MoneyBookkeepingWorkspaceController(workspace, null);
        var day = LocalDate.of(2026, 9, 15);
        var filter = new MoneyBookkeepingWorkspace.Filter(day, day, null, null, null, null, null, null, null, null, 25, 0, false);
        assertThat(controller.confirmed(filter)).containsEntry("total", 2L);
        assertThat(workspace.confirmed(filter)).containsEntry("total", 0L);
        assertThat(fixture.db.queryForObject("""
            select t.observed_direction from money_transactions t
            join money_transaction_sources s on s.user_id=t.user_id and s.transaction_id=t.id
            where s.raw_event_id=?
            """, String.class, special)).isNull();
        assertThat(pending()).isEmpty();
    }

    @Test void ambiguousMaskedReferencesCannotUseDisplayNameAsATieBreaker() {
        var first = account("IBK", OLD_MASK, OLD_MASK, null);
        var second = account("IBK", "Synthetic collision", OLD_MASK, null);
        UUID raw = ibk("출금", OLD_MASK, 0);
        assertThat(worker().runOwner(fixture.owner)).isZero();
        assertThat(pending()).singleElement().satisfies(row -> assertThat(row)
            .containsEntry("id", raw).containsEntry("accountId", null));
        assertThat(section(diagnostic().reparseDiagnostic(raw), "currentParser"))
            .containsEntry("ownedAccountResolutionReason", "AMBIGUOUS_ACCOUNT");
        fixture.money.archiveAccount(second.id(), new ArchiveAccount(second.version(), true));
        assertThat(section(diagnostic().reparseDiagnostic(raw), "currentParser")).containsEntry("resolvedAccountId", first.id());
        assertThat(pending()).singleElement().satisfies(row -> assertThat(row).containsEntry("accountId", first.id()));
        UUID outsider = UUID.randomUUID();
        var ownerService = MoneyPostgresIntegrationTest.service(fixture.db, outsider);
        assertThatThrownBy(() -> new MoneyReconciliationReadService(fixture.db, () -> outsider, ownerService,
            fixture.product, fixture.json).reparseDiagnostic(raw)).isInstanceOf(ResourceNotFoundException.class);
    }

    private MoneyAccount account(String provider, String label, String reference, String suffix) {
        return fixture.money.createAccount(new AccountInput(provider, label, AccountRole.SPENDING, reference, suffix));
    }

    private UUID ibk(String direction, String mask, int minute) {
        String party = direction.equals("입금") ? "합성 급여 지급" : "합성 카페";
        return ibk(direction, mask, minute, party);
    }

    private UUID ibk(String direction, String mask, int minute, String party) {
        String body = "[%s] %d원 %s %s 09/15 10:%02d / 잔액 15,000원"
            .formatted(direction, 1000 + minute * 17, party, mask, minute);
        return ingest(IBK, "입출금내역 알림", body, START.plusSeconds(minute * 60L));
    }

    private UUID ingest(String source, String title, String body, Instant posted) {
        return fixture.money.ingest(Map.of("sourcePackage", source, "title", title, "text", body,
            "postedAt", posted.toString(), "deviceId", "synthetic-notification-account")).notification().id();
    }

    private MoneyProcessingService worker() {
        return new MoneyProcessingService(fixture.db, fixture.json, fixture.manager,
            Clock.fixed(Instant.now().plusSeconds(30), ZoneOffset.UTC));
    }

    private MoneyReconciliationReadService diagnostic() {
        return new MoneyReconciliationReadService(fixture.db, () -> fixture.owner, fixture.money, fixture.product, fixture.json);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> pending() {
        return (List<Map<String, Object>>) fixture.review().queue(null, null, null, "PENDING", null, null, 25, 0).get("items");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> diagnostic, String name) {
        return (Map<String, Object>) diagnostic.get(name);
    }
}
