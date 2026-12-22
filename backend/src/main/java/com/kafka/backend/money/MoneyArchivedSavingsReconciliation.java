package com.kafka.backend.money;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

import org.springframework.jdbc.core.JdbcTemplate;

import static com.kafka.backend.money.MoneyService.require;
import static com.kafka.backend.money.MoneyStatementReconciliationService.Item;
import static com.kafka.backend.money.MoneyTypes.*;

/** Admits a closed batch of bank-proved movements to an already registered Kakao savings pocket. */
final class MoneyArchivedSavingsReconciliation {
    static final String ACTION = "REGISTER_ARCHIVED_SAVINGS_TRANSFER";

    private final JdbcTemplate db;
    private final MoneyService money;
    private final UUID owner;

    MoneyArchivedSavingsReconciliation(JdbcTemplate db, MoneyService money, UUID owner) {
        this.db = db;
        this.money = money;
        this.owner = owner;
    }

    static boolean requested(List<Item> items) {
        return items.stream().anyMatch(item -> ACTION.equals(item.action()));
    }

    static void validateBatch(List<Item> items, UUID statementId, int statementCount,
                              Function<UUID, Map<String, Object>> findRow) {
        if (!requested(items)) return;
        require(statementCount == 1 && items.stream().allMatch(item -> ACTION.equals(item.action())),
                "ARCHIVED_SAVINGS_REQUIRES_OWN_STATEMENT_BATCH");
        UUID savingsId = items.getFirst().otherAccountId();
        var rawIds = new HashSet<UUID>();
        var cashKeys = new HashSet<Object>();
        BigDecimal total = BigDecimal.ZERO;
        for (Item item : items) {
            var row = findRow.apply(item.rowId());
            require(statementId.equals(row.get("statement_id")) && savingsId != null
                            && savingsId.equals(item.otherAccountId()) && item.rawId() != null
                            && rawIds.add(item.rawId()) && cashKeys.add(row.get("cash_key")),
                    "ARCHIVED_SAVINGS_REQUIRES_ONE_ROUTE_AND_UNIQUE_EVIDENCE");
            total = total.add(signedGatewayAmount(row));
        }
        require(total.signum() == 0, "ARCHIVED_SAVINGS_BATCH_MUST_BE_CASH_NEUTRAL");
    }

    private record Evidence(UUID gateway, UUID savings, ParseAttempt parse, String pocketHint) {}

    private Evidence evidence(Item item, Map<String, Object> row, Map<String, Object> candidate) {
        MoneyService.text(item.reason(), 500, true, "Bank-backed archived savings reason");
        require(item.rawId() != null && item.rawVersion() != null
                        && item.otherAccountId() != null && item.expectedVersion() != null
                        && item.transactionId() == null && item.type() == null && item.partnerId() == null
                        && item.loanId() == null && item.loanVersion() == null && item.principal() == null
                        && item.interest() == null && item.fee() == null && item.refundOf() == null && item.refundVersion() == null,
                "EXACT_ARCHIVED_SAVINGS_ACCOUNT_AND_SOURCE_REQUIRED");
        var gateway = money.account((UUID) row.get("account_id"));
        var savings = money.account(item.otherAccountId());
        MoneyMeaningService.version(savings.version(), item.expectedVersion());
        MoneyService.requireArchivedSavingsRoute(gateway, savings);
        require("SECOND".equals(row.get("time_precision"))
                        && "AFTER_LEDGER_ANCHOR".equals(candidate.get("ledgerCoverage"))
                        && Boolean.TRUE.equals(candidate.get("newCashAllowed")),
                "NEW_GATEWAY_CASH_AFTER_ANCHOR_REQUIRED");

        var raw = money.notification(item.rawId());
        MoneyMeaningService.version(raw.processingVersion(), item.rawVersion());
        var notifications = (List<?>) candidate.get("notifications");
        require(raw.state() == ProcessingState.REVIEW_REQUIRED && notifications.size() == 1
                        && notifications.getFirst() instanceof Map<?, ?> proof && item.rawId().equals(proof.get("rawId"))
                        && proof.get("transactionId") == null && Boolean.FALSE.equals(proof.get("deferred")),
                "UNIQUE_UNHELD_GATEWAY_NOTIFICATION_REQUIRED");
        var attempts = money.attempts(raw.id());
        require(!attempts.isEmpty(), "ORIGINAL_GATEWAY_PARSE_REQUIRED");
        var parse = attempts.getLast();
        var parsed = parse.candidate();
        boolean out = "OUT".equals(row.get("direction"));
        var proof = (Map<?, ?>) notifications.getFirst();
        require(parse.id().equals(proof.get("parseId"))
                        && MoneyOrdinaryAdmission.domestic(parsed) && "KAKAO".equals(parsed.provider())
                        && "INTERNAL_ROUTE".equals(parsed.notificationSubtype())
                        && parsed.direction().name().equals(row.get("direction"))
                        && parsed.amount().compareTo((BigDecimal) row.get("amount")) == 0
                        && parsed.postBalance() != null && parsed.postBalance().compareTo((BigDecimal) row.get("balance_after")) == 0
                        && parsed.occurredAt() != null && MoneyStatementReconciliationService.near(bankAt(row), parsed.occurredAt()),
                "GATEWAY_BANK_AND_ORIGINAL_PARSE_MUST_AGREE");

        String gatewayHint = out ? parsed.sourceAccountHint() : parsed.destinationAccountHint();
        String pocketHint = out ? parsed.destinationAccountHint() : parsed.sourceAccountHint();
        var accounts = money.accounts();
        var own = new MoneyAccountResolver().resolve(accounts, "KAKAO", gatewayHint);
        var product = BankParserSupport.PRODUCT.matcher(Objects.toString(pocketHint, ""));
        require(own.resolved() && gateway.id().equals(own.account().id()) && product.matches()
                        && product.group(2).equals(savings.suffix())
                        && accounts.stream().filter(account -> "KAKAO".equals(account.provider())
                            && savings.suffix().equals(account.suffix())).count() == 1
                        && compact(row.get("description").toString()).contains(compact(pocketHint)),
                "BANK_AND_RAW_ARCHIVED_SAVINGS_IDENTITY_REQUIRED");
        String endpoint = out ? "to_account_id" : "from_account_id";
        var at = bankAt(row);
        require(!Boolean.TRUE.equals(db.queryForObject(
                "select exists(select 1 from money_transactions where user_id=? and not excluded and merged_into is null"
                     + " and currency='KRW' and amount=? and " + endpoint + "=? and occurred_at between ? and ?)",
                Boolean.class, owner, row.get("amount"), savings.id(),
                Timestamp.from(at.minusSeconds(90)), Timestamp.from(at.plusSeconds(90)))),
                "ARCHIVED_SAVINGS_LEG_ALREADY_REPRESENTED");
        return new Evidence(gateway.id(), savings.id(), parse, pocketHint);
    }

    void validate(Item item, Map<String, Object> row, Map<String, Object> candidate) {
        evidence(item, row, candidate);
    }

    UUID apply(Item item, Map<String, Object> row, Map<String, Object> candidate, UUID requestId) {
        db.queryForObject("select id from money_raw_notifications where user_id=? and id=? for update",
                UUID.class, owner, item.rawId());
        var evidence = evidence(item, row, candidate);
        boolean out = "OUT".equals(row.get("direction"));
        var source = new TransactionSource(item.rawId(), evidence.parse().id(), SourceRelationship.PRIMARY,
                Map.of("rule", ACTION, "rowId", item.rowId(), "requestId", requestId,
                       "bankOccurredAt", bankAt(row), "bankRowHash", row.get("bank_row_hash")));
        var input = new TransactionInput(TransactionType.TRANSFER, out ? evidence.gateway() : evidence.savings(),
                out ? evidence.savings() : evidence.gateway(), (BigDecimal) row.get("amount"), "KRW",
                bankAt(row), evidence.pocketHint(), List.of(source));
        return money.recordArchivedSavingsStatementTransfer(input, evidence.gateway(), evidence.savings());
    }

    static List<Map<String, Object>> gatewayCutoffs(List<Item> items, Function<UUID, Map<String, Object>> findRow,
                                                    MoneyReconciliationReadService reader) {
        var cutoffs = new ArrayList<Map<String, Object>>();
        if (!requested(items)) return cutoffs;
        for (var item : items) {
            var row = findRow.apply(item.rowId());
            var projection = reader.cutoffProjection((UUID) row.get("account_id"), bankAt(row));
            BigDecimal bank = (BigDecimal) row.get("balance_after");
            require(projection.get("ledgerBalance") instanceof BigDecimal ledger && bank.compareTo(ledger) == 0
                            && Boolean.FALSE.equals(projection.get("conflictingAnchor"))
                            && Boolean.FALSE.equals(projection.get("dayPrecisionUncertainAtCutoff")),
                    "ARCHIVED_SAVINGS_GATEWAY_ROW_BALANCE_MISMATCH");
            cutoffs.add(Map.of("rowId", item.rowId(), "bankOccurredAt", bankAt(row),
                    "bankBalance", bank, "ledgerBalance", projection.get("ledgerBalance")));
        }
        return cutoffs;
    }

    private static BigDecimal signedGatewayAmount(Map<String, Object> row) {
        var amount = (BigDecimal) row.get("amount");
        return "OUT".equals(row.get("direction")) ? amount.negate() : amount;
    }

    private static Instant bankAt(Map<String, Object> row) {
        return ((Timestamp) row.get("occurred_at")).toInstant();
    }

    private static String compact(String value) {
        return value.replaceAll("[^\\p{L}\\p{N}]", "");
    }
}
