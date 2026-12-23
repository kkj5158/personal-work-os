package com.kafka.backend.money;

import com.kafka.backend.common.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import static com.kafka.backend.money.MoneyTypes.*;

@Service
@Transactional
public class MoneyService {
    private final JdbcTemplate db;
    private final CurrentUserProvider users;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private org.springframework.context.ApplicationEventPublisher events;
    public MoneyService(JdbcTemplate db, CurrentUserProvider users, ObjectMapper json) {
        this.db = db; this.users = users; this.json = json;
    }
    private UUID owner() { return users.getCurrentUserId(); }
    private static Instant instant(ResultSet row, String key) throws SQLException { return row.getTimestamp(key).toInstant(); }
    @SuppressWarnings("unchecked")
    private Map<String,Object> object(String value) { return json.readValue(value, Map.class); }
    private static <T> T found(List<T> rows) {
        if (rows.isEmpty()) throw new ResourceNotFoundException("Money record not found");
        return rows.getFirst();
    }
    static void require(boolean condition, String message) { if (!condition) throw new InvalidRequestException(message); }
    static void text(String value, int max, boolean required, String field) {
        require(!required || (value != null && !value.isBlank()), field + " is required");
        require(value == null || value.length() <= max, field + " is too long");
    }
    static void amount(BigDecimal value) {
        require(value != null && value.signum() > 0 && value.stripTrailingZeros().scale() <= 2
                && value.compareTo(new BigDecimal("100000000000000000")) < 0, "Amount must be positive with at most two decimal places");
    }
    static void currencyAmount(BigDecimal value,String currency) {
        java.util.Currency unit;
        try { unit=java.util.Currency.getInstance(Objects.toString(currency,"")); }
        catch(IllegalArgumentException e) { throw new InvalidRequestException("유효한 원 통화를 입력하세요."); }
        int precision="KRW".equals(currency)?2:unit.getDefaultFractionDigits();
        require(precision>=0&&precision<=6&&value!=null&&value.signum()>0&&value.stripTrailingZeros().scale()<=precision&&value.compareTo(new BigDecimal("100000000000000000"))<0,"원 통화의 금액 자릿수를 확인하세요.");
    }
    private static void changed(int count) {
        if (count != 1) throw new OptimisticLockConflictException("This money record changed. Reload before saving.");
    }
    private static void accountInput(AccountInput input) {
        require(input != null, "Account is required");
        text(input.provider(), 40, true, "Provider");
        require(input.provider().matches("[A-Z][A-Z0-9_]{0,39}"), "Provider must be an uppercase identifier");
        text(input.displayName(), 120, true, "Display name");
        require(input.role() != null, "Account role is required");
        text(input.maskedReference(), 100, false, "Masked reference");text(input.memo(),2000,false,"Account note");
        require(input.maskedReference() == null || (input.maskedReference().contains("*")
                && !input.maskedReference().matches(".*[0-9]{5,}.*")), "Use a masked reference, never a full account number");
        require(input.suffix() == null || input.suffix().matches("[0-9]{1,4}"), "Suffix must contain one to four digits");
    }
    private void presentation(AccountInput a,UUID id) {
        text(a.emoji(),32,false,"Emoji");
        if(a.role()==AccountRole.CASH) require("CASH".equals(a.provider())&&a.suffix()==null&&a.maskedReference()==null,"Cash wallets have no bank identity");
        else require(!"CASH".equals(a.provider()),"CASH provider requires CASH role");
        if(a.imageData()!=null) {
            require(a.imageData().length()<=350000&&a.imageData().startsWith("data:image/"),"Use a small square image (maximum 256 KiB)");
            try {var comma=a.imageData().indexOf(',');require(comma>0,"Invalid image");var image=RasterMedia.decode(a.imageData().substring(comma+1));
                require(a.imageData().substring(0,comma).equals("data:"+image.mimeType()+";base64"),"Image type mismatch");
            } catch(java.io.IOException e){throw new InvalidRequestException("Invalid image");}
        }
        Set<UUID> seen=new HashSet<>();if(id!=null)seen.add(id);
        UUID parent=a.fundingAccountId();while(parent!=null){require(seen.add(parent),"Account structure cannot contain cycles");var p=account(parent);require(!p.archived(),"Funding account is archived");parent=p.fundingAccountId();}
    }
    private MoneyAccount accountRow(ResultSet r, int n) throws SQLException {
        return new MoneyAccount(r.getObject("id", UUID.class), r.getString("provider"), r.getString("display_name"),
                AccountRole.valueOf(r.getString("role")), r.getString("masked_reference"), r.getString("suffix"),
                r.getBoolean("archived"), r.getLong("version"),r.getString("emoji"),r.getString("image_data"),r.getObject("funding_account_id",UUID.class),r.getBoolean("include_in_assets"),r.getBoolean("include_in_statistics"),r.getString("memo"),r.getString("fund_group"),r.getString("savings_subtype"),r.getInt("fund_order"),
                Arrays.asList((String[])r.getArray("verified_masks").getArray()));
    }
    @Transactional(readOnly = true)
    public List<MoneyAccount> accounts() {
        return db.query(MoneyMaskAliases.ACCOUNTS+" order by created_at,id", this::accountRow, owner());
    }
    @Transactional(readOnly = true)
    public MoneyAccount account(UUID id) {
        return found(db.query(MoneyMaskAliases.ACCOUNTS+" and id=?", this::accountRow, owner(), id));
    }
    private void ownerLock(){db.queryForObject("select pg_advisory_xact_lock(hashtextextended(?,0))",Object.class,"money:"+owner());}
    @Transactional(readOnly=true)
    public List<MoneyMaskAliases.Option> maskOptions(UUID id) {
        return new MoneyMaskAliases(db,owner()).options(account(id),accounts());
    }

    public MoneyAccount changeMask(UUID id,MoneyMaskAliases.Change input) {
        ownerLock();
        var current=account(id);
        require(input!=null && input.attemptId()!=null && input.register()!=null,"변경할 알림을 선택하세요.");
        MoneyMeaningService.version(current.version(),input.expectedVersion());
        var registry=new MoneyMaskAliases(db,owner());
        if(input.register()){
            require(Boolean.TRUE.equals(input.bankVerified()),"은행 앱에서 동일 계좌인지 확인하세요.");
            registry.lockSource(input.attemptId());
        }
        var all=accounts();
        var option=registry.options(current,all).stream()
            .filter(o->o.attemptId().equals(input.attemptId()) && o.registered()!=input.register())
            .findFirst().orElseThrow(()->new InvalidRequestException("연결 상태가 바뀌었습니다. 다시 확인하세요."));
        var masks=new ArrayList<>(current.verifiedMasks());
        if(input.register())masks.add(option.mask());else masks.remove(option.mask());
        var history=new MoneyAccountProviderChange(db,json,owner());
        history.preserve(history.inspect(current,current.withVerifiedMasks(masks),all));
        changed(registry.apply(id,option));
        changed(db.update("update money_accounts set version=version+1,updated_at=now() where user_id=? and id=? and version=?",
            owner(),id,input.expectedVersion()));
        return account(id);
    }
    public MoneyAccount createAccount(AccountInput input) {
        return createAccount(input,null,null);
    }
    /** Initial owner-selected group is inserted atomically, before the history baseline trigger. */
    MoneyAccount createAccount(AccountInput input,String fundGroup,String savingsSubtype) {
        accountInput(input); ownerLock(); presentation(input,null);
        if(input.maskedReference()!=null)new MoneyMaskAliases(db,owner())
            .requireNoAliasConflict(accounts(),null,input.provider(),input.maskedReference(),List.of());
        UUID id = UUID.randomUUID();
        db.update("insert into money_accounts(id,user_id,provider,display_name,role,masked_reference,suffix,emoji,image_data,funding_account_id,fund_group,savings_subtype) values(?,?,?,?,?,?,?,?,?,?,?,?)",
                id, owner(), input.provider(), input.displayName(), input.role().name(), input.maskedReference(), input.suffix(),input.emoji(),input.imageData(),input.fundingAccountId(),fundGroup,savingsSubtype);
        db.update("update money_accounts set memo=?,include_in_assets=?,include_in_statistics=? where user_id=? and id=?",input.memo(),input.includeInAssets()==null||input.includeInAssets(),input.includeInStatistics()==null||input.includeInStatistics(),owner(),id);
        return account(id);
    }
    private MoneyAccount withProvider(MoneyAccount a,String provider) {
        require(!a.archived()&&a.role()!=AccountRole.CASH,"사용 중인 은행 계좌만 금융기관을 변경할 수 있습니다.");
        require(Set.of("SHINHAN","IBK","WOORI","KAKAO","OTHER").contains(Objects.toString(provider,""))
            &&!provider.equals(a.provider()),"현재와 다른 금융기관을 선택하세요.");
        return new MoneyAccount(a.id(),provider,a.displayName(),a.role(),a.maskedReference(),a.suffix(),false,a.version(),
            a.emoji(),a.imageData(),a.fundingAccountId(),a.includeInAssets(),a.includeInStatistics(),a.memo(),a.fundGroup(),a.savingsSubtype(),a.fundOrder());
    }

    @Transactional(readOnly=true,isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public MoneyAccountProviderChange.Impact providerImpact(UUID id,String provider) {
        var current=account(id);
        require(current.verifiedMasks().isEmpty(),"추가 마스킹 연결을 먼저 해제하세요.");
        return new MoneyAccountProviderChange(db,json,owner()).inspect(current,withProvider(current,provider),accounts()).impact();
    }

    public MoneyAccount changeProvider(UUID id,MoneyAccountProviderChange.Request request) {
        ownerLock();
        var current=account(id);
        require(request!=null&&request.fingerprint()!=null,"금융기관 변경 영향을 먼저 확인하세요.");
        MoneyMeaningService.version(current.version(),request.expectedVersion());
        require(current.verifiedMasks().isEmpty(),"추가 마스킹 연결을 먼저 해제하세요.");
        var target=withProvider(current,request.provider());
        var changes=new MoneyAccountProviderChange(db,json,owner());
        var plan=changes.inspect(current,target,accounts());
        require(plan.impact().fingerprint().equals(request.fingerprint()),"계좌 또는 알림 상태가 바뀌었습니다. 변경 영향을 다시 확인하세요.");
        changes.preserve(plan);
        changed(db.update("update money_accounts set provider=?,version=version+1,updated_at=now() where user_id=? and id=? and version=?",
            target.provider(),owner(),id,current.version()));
        return account(id);
    }

    public MoneyAccount updateAccount(UUID id, AccountUpdate input) {
        ownerLock();
        var current=account(id);
        require(input != null && input.expectedVersion() != null && input.expectedVersion() >= 0, "Expected version is required");
        accountInput(input.account());
        var a = input.account(); presentation(a,id);
        require(current.verifiedMasks().isEmpty() || (current.provider().equals(a.provider())
            && Objects.equals(current.maskedReference(),a.maskedReference()) && Objects.equals(current.suffix(),a.suffix())),
            "은행이나 계좌 식별 정보를 변경하려면 추가 마스킹 연결을 먼저 해제하세요.");
        if(a.maskedReference()!=null&&(!current.provider().equals(a.provider())
            || !Objects.equals(current.maskedReference(),a.maskedReference())))
            new MoneyMaskAliases(db,owner()).requireNoAliasConflict(accounts(),id,a.provider(),a.maskedReference(),List.of());
        if(!current.provider().equals(a.provider())){
            MoneyMeaningService.version(current.version(),input.expectedVersion());
            var next=new MoneyAccount(id,a.provider(),a.displayName(),a.role(),a.maskedReference(),a.suffix(),
                current.archived(),current.version(),a.emoji(),a.imageData(),a.fundingAccountId());
            var changes=new MoneyAccountProviderChange(db,json,owner());
            changes.preserve(changes.inspect(current,next,accounts()));
        }
        changed(db.update("update money_accounts set provider=?,display_name=?,role=?,masked_reference=?,suffix=?,emoji=?,image_data=?,funding_account_id=?,version=version+1,updated_at=now() where user_id=? and id=? and version=?",
                a.provider(), a.displayName(), a.role().name(), a.maskedReference(), a.suffix(),a.emoji(),a.imageData(),a.fundingAccountId(), owner(), id, input.expectedVersion()));
        db.update("update money_accounts set memo=coalesce(?,memo),include_in_assets=coalesce(?,include_in_assets),include_in_statistics=coalesce(?,include_in_statistics) where user_id=? and id=?",a.memo(),a.includeInAssets(),a.includeInStatistics(),owner(),id);
        return account(id);
    }
    public MoneyAccount archiveAccount(UUID id, ArchiveAccount input) {
        ownerLock();
        var current=account(id);
        require(input != null && input.expectedVersion() != null && input.expectedVersion() >= 0 && input.archived() != null,
                "Expected version and archive state are required");
        MoneyMeaningService.version(current.version(),input.expectedVersion());
        if(current.archived()!=input.archived()){
            var all=accounts();
            if(!input.archived())new MoneyMaskAliases(db,owner())
                .requireNoAliasConflict(all,id,current.provider(),current.maskedReference(),current.verifiedMasks());
            if(!current.verifiedMasks().isEmpty()){
                var history=new MoneyAccountProviderChange(db,json,owner());
                history.preserve(history.inspect(current,current.withArchived(input.archived()),all));
            }
        }
        changed(db.update("update money_accounts set archived=?,version=version+1,updated_at=now() where user_id=? and id=? and version=?",
                input.archived(), owner(), id, input.expectedVersion()));
        return account(id);
    }

    MoneyRawNotification rawRow(ResultSet r, int n) throws SQLException {
        return new MoneyRawNotification(r.getObject("id", UUID.class), r.getString("source_package"), r.getString("notification_key"),
                r.getString("device_id"), r.getString("title"), r.getString("body"), r.getString("big_text"),
                instant(r,"posted_at"), instant(r,"received_at"), object(r.getString("raw_payload")), r.getString("dedupe_key"),
                ProcessingState.valueOf(r.getString("state")), r.getLong("processing_version"), r.getString("processing_reason"));
    }
    @Transactional(readOnly = true)
    public MoneyRawNotification notification(UUID id) {
        return found(db.query("select * from money_raw_notifications where user_id=? and id=?", this::rawRow, owner(), id));
    }
    private MoneyRawNotification lockNotification(UUID id) {
        return found(db.query("select * from money_raw_notifications where user_id=? and id=? for update", this::rawRow, owner(), id));
    }
    static void page(int limit, int offset) { require(limit >= 1 && limit <= 200 && offset >= 0, "Use limit 1..200 and nonnegative offset"); }
    @Transactional(readOnly = true)
    public List<MoneyRawNotification> notifications(ProcessingState state, int limit, int offset) {
        page(limit, offset);
        if (state == null) return db.query("select * from money_raw_notifications where user_id=? order by received_at desc,id limit ? offset ?", this::rawRow, owner(), limit, offset);
        return db.query("select * from money_raw_notifications where user_id=? and state=? order by received_at desc,id limit ? offset ?", this::rawRow, owner(), state.name(), limit, offset);
    }
    private static String field(Map<String,Object> payload, String key, int max, boolean required) {
        Object value = payload.get(key);
        require(value == null || value instanceof String, key + " must be text");
        text((String)value, max, required, key);
        return (String)value;
    }
    private static Object canonical(Object value) {
        if (value instanceof Map<?,?> map) {
            var sorted = new TreeMap<String,Object>();
            map.forEach((k,v) -> sorted.put(k.toString(), canonical(v))); return sorted;
        }
        if (value instanceof List<?> list) return list.stream().map(MoneyService::canonical).toList();
        return value;
    }
    private String hash(Map<String,Object> payload, Instant postedAt) {
        var copy = new LinkedHashMap<>(payload);
        copy.remove("idempotencyKey"); copy.put("postedAt", postedAt.toString());
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(json.writeValueAsString(canonical(copy)).getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public IngestResult ingest(Map<String,Object> payload) {
        require(payload != null, "Notification object is required");
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof BridgeAuthentication bridge) {
            require(bridge.installId().toString().equals(payload.get("deviceId")), "Bridge installation does not match credential");
            require(payload.get("sourcePackage") instanceof String pkg && MoneyBridgeService.BANK_PACKAGES.contains(pkg), "Unsupported Bridge package");
            require(payload.get("idempotencyKey") instanceof String k && k.matches("money-bridge:[0-9a-f-]{36}"), "Stable Bridge delivery identity required");
        }
        String raw = json.writeValueAsString(payload);
        require(raw.getBytes(StandardCharsets.UTF_8).length <= 131072, "Notification payload exceeds 128 KiB");
        String source = field(payload,"sourcePackage",255,false), key = field(payload,"notificationKey",512,false),
                device = field(payload,"deviceId",255,false), title = field(payload,"title",10000,false),
                body = field(payload,"text",30000,false), big = field(payload,"bigText",60000,false),
                suppliedKey = field(payload,"idempotencyKey",180,false);
        require(List.of(title == null ? "" : title, body == null ? "" : body, big == null ? "" : big)
                .stream().anyMatch(s -> !s.isBlank()), "At least one notification text field is required");
        Instant posted;
        try { posted = Instant.parse(field(payload,"postedAt",60,true)); }
        catch (java.time.DateTimeException e) { throw new InvalidRequestException("postedAt must be an ISO-8601 instant"); }
        String fingerprint = hash(payload, posted);
        String dedupe = suppliedKey == null || suppliedKey.isBlank() ? "sha256:" + fingerprint : "client:" + suppliedKey;
        UUID id = UUID.randomUUID();
        ownerLock();
        int inserted = db.update("""
                insert into money_raw_notifications(id,user_id,source_package,notification_key,device_id,title,body,big_text,posted_at,raw_payload,dedupe_key,content_hash)
                values(?,?,?,?,?,?,?,?,?,cast(? as jsonb),?,?) on conflict do nothing
                """, id, owner(), source, key, device, title, body, big, Timestamp.from(posted), raw, dedupe, fingerprint);
        var rows = db.query("select * from money_raw_notifications where user_id=? and (dedupe_key=? or content_hash=?) order by received_at,id",
                this::rawRow, owner(), dedupe, fingerprint);
        var saved = found(rows);
        // A reused explicit key must not silently discard a different captured notification.
        if (rows.size() != 1 || !hash(saved.rawPayload(), Instant.parse((String)saved.rawPayload().get("postedAt"))).equals(fingerprint))
            throw new OptimisticLockConflictException("Idempotency key already belongs to a different notification");
        if(inserted==1&&events!=null)events.publishEvent(new MoneyEvidenceDispatcher.Arrived(owner()));
        return new IngestResult(inserted == 1, saved);
    }

    private ParseAttempt attemptRow(ResultSet r, int n) throws SQLException {
        String candidate = r.getString("candidate");
        return new ParseAttempt(r.getObject("id",UUID.class), r.getObject("raw_event_id",UUID.class), r.getString("parser_key"),
                r.getString("parser_version"), r.getString("status"), r.getString("failure_code"),
                candidate == null ? null : json.readValue(candidate, ParsedCandidate.class), instant(r,"created_at"));
    }
    @Transactional(readOnly = true)
    public List<ParseAttempt> attempts(UUID rawId) {
        notification(rawId);
        return db.query("select * from money_parse_attempts where user_id=? and raw_event_id=? order by created_at,id", this::attemptRow, owner(), rawId);
    }
    /** Trusted server extension point; parsing exceptions are recorded without logging raw financial text. */
    public ParseAttempt process(UUID rawId, MoneyNotificationParser parser) {
        var raw = lockNotification(rawId);
        require(parser != null, "Parser is required");
        String key = parser.key(), version = parser.version();
        text(key,100,true,"Parser key"); text(version,60,true,"Parser version");
        ParsedCandidate candidate = null;
        String status, failure = null;
        try {
            if (!parser.supports(raw)) {
                candidate = new ParsedCandidate(rawId,null,null,null,null,null,null,null,List.of(),null,null,"UNSUPPORTED",ParseStatus.REVIEW_REQUIRED);
            } else {
                candidate = parser.parse(raw);
                require(candidate != null && rawId.equals(candidate.rawEventId()) && candidate.parseStatus() != null, "Invalid parser result");
                text(candidate.provider(),40,candidate.parseStatus()==ParseStatus.PARSED,"Candidate provider");
                if (candidate.amount() != null || candidate.parseStatus()==ParseStatus.PARSED) amount(candidate.amount());
                require(candidate.parseStatus()!=ParseStatus.PARSED || candidate.direction()!=null, "Parsed direction is required");
            }
            status = candidate.parseStatus().name();
        } catch (RuntimeException e) {
            candidate = null; status = "FAILED"; failure = "PARSER_ERROR";
        }
        UUID id = UUID.randomUUID();
        var saved=found(db.query("insert into money_parse_attempts(id,user_id,raw_event_id,parser_key,parser_version,status,failure_code,provider,direction,amount,candidate) values(?,?,?,?,?,?,?,?,?,?,cast(? as jsonb)) returning *",
                this::attemptRow,id,owner(),rawId,key,version,status,failure,candidate==null?null:candidate.provider(),
                candidate==null || candidate.direction()==null?null:candidate.direction().name(), candidate==null?null:candidate.amount(),
                candidate==null?null:json.writeValueAsString(candidate)));
        // Reparsing a posted observation cannot un-post or modify its existing ledger entry.
        db.update("update money_raw_notifications set state=case when state='PROCESSED' then state else ? end,processing_version=processing_version+1 where user_id=? and id=?",
                status,owner(),rawId);
        return saved;
    }

    /** Server-only ledger persistence; no public manual transaction mutation API. */
    public MoneyTransaction recordTransaction(TransactionInput input) {return transaction(recordTransactionId(input));}
    /** Same financial guards and writes; admission only consumes the generated identity. */
    UUID recordTransactionId(TransactionInput input) {
        return recordTransactionId(input,false);
    }
    UUID recordReviewTransactionId(TransactionInput input) {
        return recordTransactionId(input,true);
    }

    static void requireArchivedSavingsRoute(MoneyAccount gateway, MoneyAccount savings) {
        require(!gateway.archived() && gateway.role()==AccountRole.SAVINGS_GATEWAY
                && "KAKAO".equals(gateway.provider()) && "KAKAO".equals(savings.provider())
                && savings.archived() && !savings.includeInAssets()
                && savings.role()==AccountRole.PURPOSE_SAVINGS && gateway.id().equals(savings.fundingAccountId()),
                "ARCHIVED_KAKAO_SAVINGS_FUNDING_ROUTE_REQUIRED");
    }

    /** The statement reconciliation batch has already proved the route and original RAW. */
    UUID recordArchivedSavingsStatementTransfer(TransactionInput input, UUID gatewayId, UUID savingsId) {
        require(input.type()==TransactionType.TRANSFER && "KRW".equals(input.currency())
                && input.sources().size()==1
                && (gatewayId.equals(input.fromAccountId()) && savingsId.equals(input.toAccountId())
                    || savingsId.equals(input.fromAccountId()) && gatewayId.equals(input.toAccountId())),
                "EXACT_ARCHIVED_SAVINGS_TRANSFER_REQUIRED");
        requireArchivedSavingsRoute(account(gatewayId),account(savingsId));
        return recordTransactionId(input,true,savingsId);
    }
    /** Cash admission and unresolved meaning must be committed together; no semantic rules run here. */
    UUID recordUnresolvedTransactionId(TransactionInput input) {
        UUID id=recordReviewTransactionId(input);
        db.update("update money_transactions set meaning_state='UNRESOLVED' where user_id=? and id=?",owner(),id);
        protectUnresolvedJobs(id);
        return id;
    }
    private UUID recordTransactionId(TransactionInput input,boolean admissionOnly) {
        return recordTransactionId(input,admissionOnly,null);
    }

    private UUID recordTransactionId(TransactionInput input,boolean admissionOnly,UUID provedArchivedSavings) {
        require(input != null && input.type()!=null && input.occurredAt()!=null, "Type and occurredAt are required");
        if(admissionOnly)currencyAmount(input.amount(),input.currency());else amount(input.amount());
        require(input.currency()!=null && input.currency().matches("[A-Z]{3}"), "Currency must be a three-letter code");
        text(input.counterpartyText(),500,false,"Counterparty");
        UUID from=input.fromAccountId(), to=input.toAccountId();
        boolean shape = switch(input.type()) {
            case INCOME, REFUND -> from==null && to!=null;
            case EXPENSE -> from!=null && to==null;
            case TRANSFER -> from!=null && to!=null && !from.equals(to);
            default -> false; // Special financial facts require their audited product operation.
        };
        require(shape,"Transaction accounts do not match its type");

        require(input.sources()!=null && !input.sources().isEmpty() && input.sources().size()<=100, "One to 100 provenance sources are required");
        Set<UUID> seen = new HashSet<>();
        for (var source: input.sources()) {
            require(source!=null && source.rawEventId()!=null && source.relationship()!=null && seen.add(source.rawEventId()), "Invalid or duplicate source");
            require(source.evidence()==null || json.writeValueAsString(source.evidence()).length()<=30000,"Evidence is too large");
        }
        require(input.sources().stream().anyMatch(s -> s.relationship()==SourceRelationship.PRIMARY), "A primary source is required");
        // Lock the complete source set in deterministic order with one owner-scoped round trip.
        String sourceSlots=String.join(",",Collections.nCopies(seen.size(),"?"));
        List<Object> sourceArgs=new ArrayList<>();sourceArgs.add(owner());sourceArgs.addAll(seen);
        var lockArgs=new ArrayList<Object>();Collections.addAll(lockArgs,owner(),from,owner(),to);lockArgs.addAll(sourceArgs);
        var locked=db.queryForList("select r.id,(select archived from money_accounts where user_id=? and id=?) as from_archived,(select archived from money_accounts where user_id=? and id=?) as to_archived from money_raw_notifications r where r.user_id=? and r.id in ("+sourceSlots+") order by r.id for update of r",lockArgs.toArray());
        if(locked.size()!=seen.size())throw new ResourceNotFoundException("Money record not found");
        var accountStatus=locked.getFirst();
        for (String side:List.of("from","to")) {
            UUID endpoint=side.equals("from")?from:to;
            if (endpoint==null) continue;
            Object archived=accountStatus.get(side+"_archived");
            if (archived==null) throw new ResourceNotFoundException("Money record not found");
            require(!Boolean.TRUE.equals(archived) || endpoint.equals(provedArchivedSavings),
                    side.equals("from")?"Source account is archived":"Destination account is archived");
        }
        var sourceAttempts=db.query("select * from money_parse_attempts where user_id=? and raw_event_id in ("+sourceSlots+")",this::attemptRow,sourceArgs.toArray());
        for (var source: input.sources()) {
            if (source.parseAttemptId()!=null) {
                var attempt=found(sourceAttempts.stream().filter(a->a.id().equals(source.parseAttemptId())&&a.rawEventId().equals(source.rawEventId())).toList());
                require(!"FAILED".equals(attempt.status()),"Failed parse cannot support a ledger transaction");
            }
        }
        if(Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from money_transaction_sources where user_id=? and raw_event_id in ("+sourceSlots+"))",Boolean.class,sourceArgs.toArray())))
            throw new OptimisticLockConflictException("Notification is already linked to a transaction");
        UUID id=UUID.randomUUID();
        db.update("insert into money_transactions(id,user_id,type,from_account_id,to_account_id,amount,currency,occurred_at,counterparty_text) values(?,?,?,?,?,?,?,?,?)",
                id,owner(),input.type().name(),from,to,input.amount(),input.currency(),Timestamp.from(input.occurredAt()),input.counterpartyText());
        List<Object> insertArgs=new ArrayList<>();
        for(var source:input.sources())Collections.addAll(insertArgs,id,owner(),source.rawEventId(),source.parseAttemptId(),source.relationship().name(),json.writeValueAsString(source.evidence()==null?Map.of():source.evidence()));
        db.update("insert into money_transaction_sources(transaction_id,user_id,raw_event_id,parse_attempt_id,relationship,evidence) values "+String.join(",",Collections.nCopies(input.sources().size(),"(?,?,?,?,?,cast(? as jsonb))")),insertArgs.toArray());
        db.update("update money_raw_notifications set state='PROCESSED',processing_version=processing_version+1 where user_id=? and id in ("+sourceSlots+")",sourceArgs.toArray());
        if(!admissionOnly) {
            if(input.type()==TransactionType.EXPENSE)applyCategoryRule(id);
            applyMeaningRules(id);
        }
        return id;
    }
    private void protectUnresolvedJobs(UUID id) { db.update("update money_classification_jobs set status='PROTECTED',result='{}'::jsonb,updated_at=now() where user_id=? and transaction_id=? and not requested and status='QUEUED'",owner(),id); }
    /** Canonical statement admission; caller holds the owner lock and exact approved row snapshot.
     * No synthetic notification, balance checkpoint, owner title/category or loan allocation is created.
     */
    UUID recordStatementCash(UUID rowId) { return recordStatementCash(rowId,false,true); }
    UUID recordHistoricalStatementCash(UUID rowId) { return recordStatementCash(rowId,true,true); }
    private UUID recordStatementCash(UUID rowId,boolean historical,boolean standalone) {
        var row=found(db.queryForList("select r.*,s.currency from money_statement_rows r join money_bank_statements s on s.user_id=r.user_id and s.id=r.statement_id where r.user_id=? and r.id=? for update of r",owner(),rowId));
        require(!"MINUTE".equals(row.get("time_precision")),"MINUTE_ONLY_CASH_REQUIRES_CORROBORATING_BANK_TIME");
        UUID account=(UUID)row.get("account_id");require(!account(account).archived(),"Statement account is archived");
        require(!Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from money_statement_effects where user_id=? and account_id=? and cash_key=?)",Boolean.class,owner(),account,row.get("cash_key"))),"Statement cash movement is already represented");
        boolean out="OUT".equals(row.get("direction"));UUID id=UUID.randomUUID();
        db.update("insert into money_transactions(id,user_id,type,meaning_state,from_account_id,to_account_id,amount,currency,occurred_at,counterparty_text) values(?,?,?,'UNRESOLVED',?,?,?,?,?,?)",id,owner(),out?"EXPENSE":"INCOME",out?account:null,out?null:account,row.get("amount"),row.get("currency"),row.get("occurred_at"),row.get("description").toString().substring(0,Math.min(500,row.get("description").toString().length())));
        if(historical&&"DAY".equals(row.get("time_precision")))db.update("update money_transactions set occurrence_precision='DAY',occurred_at=? where user_id=? and id=?",Timestamp.from(MoneyOccurrencePrecision.endOfDay(((Timestamp)row.get("occurred_at")).toInstant())),owner(),id);
        protectUnresolvedJobs(id);
        db.update("insert into money_statement_effects(user_id,account_id,cash_key,transaction_id,row_id) values(?,?,?,?,?)",owner(),account,row.get("cash_key"),id,rowId);
        if(standalone){
            var fact=transaction(id);
            var direction=MoneyFinancialEvidence.simpleDirection(fact);
            if(direction!=null && MoneyObservedDirectionService.statementVerified(db,owner(),fact,direction))
                MoneyObservedDirectionService.publishNew(db,owner(),fact);
        }
        db.update("insert into money_meaning_audit(id,user_id,subject_id,action,previous_value,next_value) values(gen_random_uuid(),?,?,'STATEMENT_CASH_ADMITTED','{}'::jsonb,cast(? as jsonb))",owner(),id,json.writeValueAsString(Map.of("rowId",rowId,"cashKey",row.get("cash_key"),"confidence","BANK_CONFIRMED_CASH","meaning","UNRESOLVED")));
        return id;
    }
    UUID recordHistoricalStatementTransfer(UUID first,UUID second) {
        var a=found(db.queryForList("select * from money_statement_rows where user_id=? and id=?",owner(),first));
        var b=found(db.queryForList("select * from money_statement_rows where user_id=? and id=?",owner(),second));
        require(!a.get("account_id").equals(b.get("account_id"))&&!a.get("direction").equals(b.get("direction"))&&((BigDecimal)a.get("amount")).compareTo((BigDecimal)b.get("amount"))==0,"OPPOSITE_OWNED_BANK_CASH_REQUIRED");
        // DAY uses a day-end ordering boundary, not an invented bank second.
        if("DAY".equals(b.get("time_precision"))){var swap=a;a=b;b=swap;}
        UUID id=recordStatementCash((UUID)a.get("id"),true,false);
        require(!account((UUID)b.get("account_id")).archived(),"Statement account is archived");
        var debit="OUT".equals(a.get("direction"))?a:b;var credit=debit==a?b:a;
        db.update("update money_transactions set type='TRANSFER',meaning_state='CONFIRMED',from_account_id=?,to_account_id=? where user_id=? and id=?",debit.get("account_id"),credit.get("account_id"),owner(),id);
        db.update("insert into money_statement_effects(user_id,account_id,cash_key,transaction_id,row_id)values(?,?,?,?,?)",owner(),b.get("account_id"),b.get("cash_key"),id,b.get("id"));
        UUID clockRequest=UUID.randomUUID();for(var row:List.of(a,b))if(!"DAY".equals(row.get("time_precision")))MoneyStatementClock.link(db,json,owner(),id,row,clockRequest);
        return id;
    }
    void applyCategoryRule(UUID id) {
        var rules=db.queryForList("select r.id,r.version from money_transactions t join money_category_rules r on r.user_id=t.user_id and r.merchant=lower(trim(t.counterparty_text)) join money_categories c on c.id=r.category_id and c.user_id=r.user_id where t.user_id=? and t.id=? and t.type='EXPENSE' and t.category_id is null and r.enabled and r.conditions is null and r.status='ACTIVE' and not c.archived and not exists(select 1 from money_categories parent where parent.id=c.parent_id and parent.user_id=c.user_id and parent.archived) order by r.priority,r.id",owner(),id);
        for(var rule:rules){
            UUID ruleId=(UUID)rule.get("id");long version=((Number)rule.get("version")).longValue();
            if(!MoneyApprovedRuleGuard.current(db,json,owner(),ruleId,version,id))continue;
            db.update("update money_transactions t set category_id=r.category_id,title=coalesce(t.title,r.title_default),memo=coalesce(t.memo,r.memo_default) from money_category_rules r where t.user_id=? and t.id=? and t.category_id is null and r.user_id=t.user_id and r.id=? and r.version=?",owner(),id,ruleId,version);break;
        }
    }
    void applyConfirmedBookkeepingRules(UUID id) {
        var facts=db.queryForList("""
            select t.type from money_transactions t
            where t.user_id=? and t.id=? and t.meaning_state='CONFIRMED'
              and t.type in ('INCOME','EXPENSE') and not t.excluded and t.merged_into is null and t.category_id is null
              and not exists(select 1 from money_classification_state c where c.user_id=t.user_id
                  and c.transaction_id=t.id and c.direct_protected)
              and not exists(select 1 from money_bookkeeping_overrides b where b.user_id=t.user_id
                  and b.transaction_id=t.id and b.slot=0 and jsonb_exists(b.overrides,'categoryId'))
            """,String.class,owner(),id);
        if(facts.isEmpty())return;
        if("EXPENSE".equals(facts.getFirst()))applyCategoryRule(id);
        applyMeaningRules(id);
    }
    void applyMeaningRules(UUID id) { new MoneyMeaningService(db,users,json).applyFuture(id); }
    private List<TransactionSource> sources(UUID id) {
        return db.query("select * from money_transaction_sources where user_id=? and transaction_id=? order by raw_event_id",(r,n) ->
                new TransactionSource(r.getObject("raw_event_id",UUID.class),r.getObject("parse_attempt_id",UUID.class),
                        SourceRelationship.valueOf(r.getString("relationship")),object(r.getString("evidence"))),owner(),id);
    }
    MoneyTransaction transactionListRow(ResultSet r,int n) throws SQLException {
        UUID id=r.getObject("id",UUID.class);
        return new MoneyTransaction(id,TransactionType.valueOf(r.getString("type")),r.getObject("from_account_id",UUID.class),
                r.getObject("to_account_id",UUID.class),r.getBigDecimal("amount"),r.getString("currency"),instant(r,"occurred_at"),r.getString("counterparty_text"),List.of(),r.getObject("category_id",UUID.class),r.getString("memo"),r.getBoolean("excluded"),r.getLong("version"),r.getBoolean("manual"),r.getObject("refund_of",UUID.class),r.getObject("merged_into",UUID.class),r.getString("title"),0,r.getString("meaning_state"),MoneyOccurrencePrecision.read(r),MoneyOccurrencePrecision.destination(r));
    }
    private MoneyTransaction transactionRow(ResultSet r,int n) throws SQLException {
        var t=transactionListRow(r,n);var provenance=sources(t.id());
        return new MoneyTransaction(t.id(),t.type(),t.fromAccountId(),t.toAccountId(),t.amount(),t.currency(),t.occurredAt(),t.counterpartyText(),provenance,t.categoryId(),t.memo(),t.excluded(),t.version(),t.manual(),t.refundOf(),t.mergedInto(),t.title(),provenance.size(),t.meaningState(),t.occurrencePrecision(),t.transferDestinationStatus());
    }
    @Transactional(readOnly=true)
    public MoneyTransaction transaction(UUID id) {
        return found(db.query("select * from money_transactions where user_id=? and id=?",this::transactionRow,owner(),id));
    }
    @Transactional(readOnly=true)
    public List<MoneyTransaction> transactions(int limit,int offset) {
        page(limit,offset);
        return db.query("select * from money_transactions where user_id=? order by occurred_at desc,id limit ? offset ?",this::transactionRow,owner(),limit,offset);
    }

    /** Server-only auxiliary linking. Same owner and raw exclusivity are checked again under locks. */
    public void attachAuxiliary(UUID transactionId, TransactionSource source) {
        var transaction=transaction(transactionId);
        require(source.relationship()==SourceRelationship.AUXILIARY && source.parseAttemptId()!=null,"Auxiliary parse evidence is required");
        lockNotification(source.rawEventId());
        var attempt=found(db.query("select * from money_parse_attempts where user_id=? and raw_event_id=? and id=? and status='PARSED'",
                this::attemptRow,owner(),source.rawEventId(),source.parseAttemptId()));
        require("SAVINGS_SUCCESS".equals(attempt.candidate().notificationSubtype()),"Unsupported auxiliary subtype");
        var candidate=attempt.candidate();
        var destination=new MoneyAccountResolver().resolve(accounts(),candidate.provider(),candidate.destinationAccountHint());
        require(destination.resolved()&&destination.account().id().equals(transaction.toAccountId())
                &&transaction.type()==TransactionType.TRANSFER&&"KRW".equals(transaction.currency())
                &&"KAKAO".equals(candidate.provider())&&transaction.amount().compareTo(candidate.amount())==0
                &&java.time.Duration.between(transaction.occurredAt(),candidate.occurredAt()).abs().compareTo(VerifiedMoneyTransferMatcher.POST_WINDOW)<=0
                &&transaction.sources().stream().anyMatch(s->s.relationship()==SourceRelationship.PRIMARY
                    &&"EXPLICIT_SINGLE_RAW_ROUTE".equals(s.evidence().get("rule"))),"Auxiliary evidence does not match the transaction");
        var existing=db.queryForList("select transaction_id from money_transaction_sources where user_id=? and raw_event_id=?",UUID.class,owner(),source.rawEventId());
        if(!existing.isEmpty()){
            require(existing.getFirst().equals(transactionId),"Source already linked elsewhere");return;
        }
        db.update("insert into money_transaction_sources(transaction_id,user_id,raw_event_id,parse_attempt_id,relationship,evidence) values(?,?,?,?, 'AUXILIARY',cast(? as jsonb))",
                transactionId,owner(),source.rawEventId(),source.parseAttemptId(),json.writeValueAsString(source.evidence()));
        finishProcessing(source.rawEventId(),ProcessingState.PROCESSED,"AUXILIARY_LINKED");
    }
    List<MoneyRawNotification> scheduledNotifications() {
        return db.query("select * from money_raw_notifications where user_id=? and processing_due_at is not null order by received_at,id limit 501",
                this::rawRow,owner());
    }
    Map<UUID,ParseAttempt> latestScheduledAttempts() {
        Map<UUID,ParseAttempt> result=new HashMap<>();
        for(var a:db.query("select distinct on (a.raw_event_id) a.* from money_parse_attempts a join money_raw_notifications r on r.id=a.raw_event_id and r.user_id=a.user_id where a.user_id=? and r.processing_due_at is not null and r.state<>'RECEIVED' order by a.raw_event_id,a.created_at desc,a.id desc",this::attemptRow,owner()))result.put(a.rawEventId(),a);
        return result;
    }
    List<MoneyTransaction> recentTransactions(Instant since) {
        // Automatic admission must preserve cancelled and merged source facts too.
        var rows=db.query("select * from money_transactions where user_id=? and occurred_at>=? order by occurred_at,id limit 501",this::transactionListRow,owner(),Timestamp.from(since));
        if(rows.isEmpty())return rows;
        Map<UUID,List<TransactionSource>> sources=new HashMap<>();
        db.query("select * from money_transaction_sources where user_id=? and transaction_id in (select id from money_transactions where user_id=? and occurred_at>=? order by occurred_at,id limit 501) order by raw_event_id",r->{
            sources.computeIfAbsent(r.getObject("transaction_id",UUID.class),id->new ArrayList<>()).add(new TransactionSource(r.getObject("raw_event_id",UUID.class),r.getObject("parse_attempt_id",UUID.class),SourceRelationship.valueOf(r.getString("relationship")),object(r.getString("evidence"))));
        },owner(),owner(),Timestamp.from(since));
        return rows.stream().map(t->new MoneyTransaction(t.id(),t.type(),t.fromAccountId(),t.toAccountId(),t.amount(),t.currency(),t.occurredAt(),t.counterpartyText(),sources.getOrDefault(t.id(),List.of()),t.categoryId(),t.memo(),t.excluded(),t.version(),t.manual(),t.refundOf(),t.mergedInto(),t.title())).toList();
    }
    /** Selected-account investigation must not inherit a global recent-fact cap. */
    List<MoneyTransaction> recentTransactions(Instant since,Instant cutoff,UUID accountId) {
        var rows=db.query("select * from money_transactions where user_id=? and not excluded and occurred_at>=? and occurred_at<=? and (?::uuid is null or from_account_id=? or to_account_id=?) order by occurred_at,id",this::transactionListRow,owner(),Timestamp.from(since),Timestamp.from(cutoff),accountId,accountId,accountId);
        if(rows.isEmpty())return rows;
        var ids=rows.stream().map(MoneyTransaction::id).toArray(UUID[]::new);Map<UUID,List<TransactionSource>> sources=new HashMap<>();
        db.query("select * from money_transaction_sources where user_id=? and transaction_id=any(?) order by raw_event_id",r->{sources.computeIfAbsent(r.getObject("transaction_id",UUID.class),id->new ArrayList<>()).add(new TransactionSource(r.getObject("raw_event_id",UUID.class),r.getObject("parse_attempt_id",UUID.class),SourceRelationship.valueOf(r.getString("relationship")),object(r.getString("evidence"))));},owner(),ids);
        return rows.stream().map(t->new MoneyTransaction(t.id(),t.type(),t.fromAccountId(),t.toAccountId(),t.amount(),t.currency(),t.occurredAt(),t.counterpartyText(),sources.getOrDefault(t.id(),List.of()),t.categoryId(),t.memo(),t.excluded(),t.version(),t.manual(),t.refundOf(),t.mergedInto(),t.title())).toList();
    }
    long finishProcessingVersion(UUID rawId,ProcessingState state,String reason){return db.queryForObject("update money_raw_notifications set state=?,processing_reason=?,processing_due_at=null,processing_version=processing_version+1 where user_id=? and id=? returning processing_version",Long.class,state.name(),reason,owner(),rawId);}
    void finishProcessing(UUID rawId,ProcessingState state,String reason) {
        db.update("update money_raw_notifications set state=?,processing_reason=?,processing_due_at=null,processing_version=processing_version+1 where user_id=? and id=?",
                state.name(),reason,owner(),rawId);
    }
    void deferProcessing(UUID rawId,Instant due) {
        db.update("update money_raw_notifications set processing_due_at=? where user_id=? and id=?",Timestamp.from(due),owner(),rawId);
    }
    /** Deliberate owner-scoped retry; posted sources are immutable. No bulk historical backfill. */
    public void requestReprocessing(UUID rawId) {
        var raw=lockNotification(rawId);
        require(raw.state()!=ProcessingState.PROCESSED&&!Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from money_transaction_sources where user_id=? and raw_event_id=?)",Boolean.class,owner(),rawId)),"Posted sources cannot be automatically reinterpreted");
        db.update("update money_raw_notifications set state='RECEIVED',processing_reason=null,processing_due_at=now(),processing_version=processing_version+1 where user_id=? and id=?",owner(),rawId);
    }
}
