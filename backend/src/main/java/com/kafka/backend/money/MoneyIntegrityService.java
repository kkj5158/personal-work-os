package com.kafka.backend.money;

import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.common.OptimisticLockConflictException;
import com.kafka.backend.common.ResourceNotFoundException;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import static com.kafka.backend.money.MoneyService.require;
import static com.kafka.backend.money.MoneyTypes.*;

@Service
public class MoneyIntegrityService {
    private static final ZoneId SEOUL=ZoneId.of("Asia/Seoul");
    private static final int BATCH=25;
    private static final String CANDIDATES="""
        from money_transactions t where t.user_id=? and t.occurred_at>=? and t.occurred_at<=now()
          and (t.meaning_state='UNRESOLVED' and t.type in ('INCOME','EXPENSE')
               or ? and t.meaning_state='CONFIRMED' and
                   (t.type in ('INCOME','EXPENSE') and t.category_id is null or t.type='REFUND' and t.refund_of is null
                    or t.type='INCOME' and t.counterparty_text ~ '긴급출금|적금[[:space:]]*해지|세이프박스[[:space:]]*출금'
                    or t.type='INCOME' and t.refund_of is null and exists(select 1 from money_owner_financial_decisions d
                          where d.user_id=t.user_id and d.transaction_id=t.id and d.declared_type='REFUND')))
          and not t.excluded and t.merged_into is null
        """;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final CurrentUserProvider users;
    private final MoneyCommandService commands;
    private final TransactionTemplate tx;
    private final TransactionTemplate itemTx;

    public MoneyIntegrityService(JdbcTemplate db,ObjectMapper json,CurrentUserProvider users,
            MoneyCommandService commands,PlatformTransactionManager manager) {
        this.db=db;this.json=json;this.users=users;this.commands=commands;
        tx=new TransactionTemplate(manager);
        itemTx=new TransactionTemplate(manager);
        itemTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    public record Policy(boolean enabled,boolean confirmOrdinary,boolean publishDirection,boolean linkTransfers,LocalDate fromDate,long version,Instant lastSuccessAt,boolean estimate) {}
    public record Change(Boolean enabled,Boolean confirmOrdinary,Boolean publishDirection,Boolean linkTransfers,LocalDate fromDate,Long expectedVersion,Boolean estimate) {
        public Change(Boolean enabled,Boolean confirm,Boolean direction,Boolean transfers,LocalDate from,Long version) {
            this(enabled,confirm,direction,transfers,from,version,null);
        }
    }
    public record Trial(LocalDate fromDate,Boolean confirmOrdinary,Boolean publishDirection,Boolean linkTransfers,Boolean estimate) {
        public Trial(LocalDate from,Boolean confirm,Boolean direction,Boolean transfers) {this(from,confirm,direction,transfers,false);}
    }
    public record Undo(UUID requestId) {}
    public record BankAnnotation(UUID rowId,String rowHash,String originalHash,String kind) {}
    public record AnnotateBank(UUID requestId,Long policyVersion,List<BankAnnotation> rows) {}
    private record Plan(String action,String reason,UUID proofRef,String fingerprint,UUID related) {
        static Plan review(String reason) { return new Plan(null,reason,null,null,null); }
    }
    private record Projection(String defaults,String evidence,long version) {}
    private record State(long version,String meaning,String direction,UUID category,String title,String memo,
            long overrideVersion,long classificationVersion,Projection projection,String sourceStamp,String type,UUID refundOf) {}
    private record PairState(State debit,State credit) {}
    private record Cash(TransactionType type,UUID from,UUID to,BigDecimal amount,String currency,Instant occurredAt,boolean excluded,UUID merged) {}

    private UUID owner(){ return users.getCurrentUserId(); }

    private Policy policy(UUID owner) {
        return db.query("""
            select enabled,confirm_ordinary,publish_direction,link_transfers,from_date,version,last_success_at,estimate
              from money_integrity_policy where user_id=?
            """,(r,n)->new Policy(r.getBoolean(1),r.getBoolean(2),r.getBoolean(3),r.getBoolean(4),r.getObject(5,LocalDate.class),
                r.getLong(6),r.getTimestamp(7)==null?null:r.getTimestamp(7).toInstant(),r.getBoolean(8)),owner).stream()
            .findFirst().orElse(new Policy(false,true,true,true,LocalDate.now(SEOUL),0,null,false));
    }

    public Map<String,Object> status() {
        UUID owner=owner();
        return Map.of("policy",policy(owner),"batchLimit",BATCH,"incrementalMinutes",15,"dailyKst","03:00",
                "trackingEstimates",db.queryForList("""
                    select account_id,kind,valid_from,valid_until,selected,policy_version
                     from money_integrity_tracking_estimates where user_id=? and undone_at is null order by kind,account_id
                    """,owner),
                "counts",db.queryForList("""
                    select status,count(*) as count from money_integrity_work where user_id=? group by status
                    """,owner));
    }

    public List<Map<String,Object>> history() {
        return db.queryForList("""
            select r.id,r.policy_version,r.trigger,r.started_at,r.completed_at,r.scanned,r.applied,
                   r.review,r.failed,r.confirmed_amount,r.cash_delta,
                   coalesce((select jsonb_agg(jsonb_build_object('id',c.id,'transactionId',c.transaction_id,
                       'action',c.action,'undone',c.undone_at is not null) order by c.created_at,c.id)
                   from money_integrity_change c where c.user_id=r.user_id and c.run_id=r.id),'[]'::jsonb)::text as changes
              from money_integrity_run r where r.user_id=? order by r.started_at desc,r.id desc limit 20
            """,owner());
    }

    public List<Map<String,Object>> exceptions() {
        return db.queryForList("""
            select transaction_id as id,status,reason,attempts,updated_at
              from money_integrity_work where user_id=? and status in ('REVIEW','FAILED')
              order by updated_at desc,transaction_id limit 50
            """,owner());
    }

    private static Timestamp start(LocalDate date){ return Timestamp.from(date.atStartOfDay(SEOUL).toInstant()); }

    private void validate(LocalDate from,Boolean confirm,Boolean observe,Boolean transfers,boolean estimate) {
        require(from!=null&&!from.isAfter(LocalDate.now(SEOUL))&&confirm!=null&&observe!=null&&transfers!=null&&(confirm||observe||transfers||estimate),
                "시작일과 자동 처리 범위를 확인하세요.");
    }

    public Map<String,Object> preview(Trial input) {
        require(input!=null,"검사 조건이 필요합니다.");
        boolean estimate=Boolean.TRUE.equals(input.estimate());
        validate(input.fromDate(),input.confirmOrdinary(),input.publishDirection(),input.linkTransfers(),estimate);
        var owner=owner();
        return tx.execute(status->{
            var money=new MoneyService(db,()->owner,json);
            var scope=new Policy(false,input.confirmOrdinary(),input.publishDirection(),input.linkTransfers(),input.fromDate(),0,null,estimate);
            var accounts=money.accounts();
            var ids=db.queryForList("select t.id "+CANDIDATES+" order by t.occurred_at,t.id limit 1001",UUID.class,owner,start(input.fromDate()),estimate);
            var counts=new TreeMap<String,Integer>();
            var amounts=new TreeMap<String,BigDecimal>();
            var examples=new ArrayList<Map<String,Object>>();
            for(UUID id:ids.stream().limit(1000).toList()){
                var fact=money.transaction(id);
                var result=plan(owner,scope,money,fact,accounts);
                String key=result.action()==null?result.reason():result.action();
                counts.merge(key,1,Integer::sum);
                if(result.action()!=null){
                    amounts.merge(fact.type().name()+"_"+result.action(),fact.amount(),BigDecimal::add);
                    if(examples.size()<BATCH)examples.add(Map.of("id",id,"version",fact.version(),"action",result.action(),"reason",result.reason(),"amount",fact.amount()));
                }
            }
            return Map.of("examined",Math.min(ids.size(),1000),"partial",ids.size()>1000,"counts",counts,"amounts",amounts,"examples",examples);
        });
    }

    public Policy changePolicy(Change input) {
        require(input!=null&&input.enabled()!=null&&input.expectedVersion()!=null,"정책 상태와 버전이 필요합니다.");
        UUID owner=owner();
        return tx.execute(status->{
            lock(owner);
            Policy before=policy(owner);
            if(before.version()!=input.expectedVersion())throw new OptimisticLockConflictException("자동 처리 정책이 변경되었습니다.");
            boolean estimate=input.estimate()==null?before.estimate():input.estimate();
            validate(input.fromDate(),input.confirmOrdinary(),input.publishDirection(),input.linkTransfers(),estimate);
            db.update("""
                insert into money_integrity_policy(user_id,enabled,confirm_ordinary,publish_direction,link_transfers,from_date,estimate,version)
                values (?,?,?,?,?,?,?,1) on conflict(user_id) do update set enabled=excluded.enabled,estimate=excluded.estimate,
                   confirm_ordinary=excluded.confirm_ordinary,publish_direction=excluded.publish_direction,
                   link_transfers=excluded.link_transfers,from_date=excluded.from_date,version=money_integrity_policy.version+1,updated_at=now()
                """,owner,input.enabled(),input.confirmOrdinary(),input.publishDirection(),input.linkTransfers(),input.fromDate(),estimate);
            var after=policy(owner);
            if(after.enabled()){
                if(after.estimate()) {
                    new MoneyIntegrityEstimation(db,owner).fillTracking(start(after.fromDate()),after.version());
                    db.update("update money_integrity_work set status='READY',due_at=now(),attempts=0 where user_id=? and status in ('APPLIED','NO_CHANGE') and transaction_id in (select t.id "+CANDIDATES+")",
                            owner,owner,start(after.fromDate()),true);
                }
                enqueue(owner,after,true);
            }
            return after;
        });
    }

    public Map<String,Object> inspectNow() {
        UUID owner=owner();
        return tx.execute(status->{
            lock(owner);
            var p=policy(owner);
            require(p.enabled(),"자동 처리 정책이 일시정지 또는 미설정 상태입니다.");
            int linked=linkStatements(owner,p);
            int appended=appendStatements(owner,p);
            if(p.estimate()) new MoneyIntegrityEstimation(db,owner).fillTracking(start(p.fromDate()),p.version());
            enqueue(owner,p,true);
            var result=new LinkedHashMap<>(run(owner,p,"OWNER_SCAN"));
            result.put("statementRowsAppended",appended);
            result.put("statementSourcesLinked",linked);
            return result;
        });
    }

    public Map<String,Object> annotateBank(AnnotateBank input) {
        require(input!=null&&input.requestId()!=null&&input.policyVersion()!=null&&input.rows()!=null
                && !input.rows().isEmpty()&&input.rows().size()<=BATCH,"원본 행과 실행 버전을 확인하세요.");
        UUID owner=owner();
        return commands.execute(owner,input.requestId(),"MONEY_INTEGRITY_BANK_ANNOTATION",input,()->{
            var current=policy(owner);
            require(current.enabled()&&current.estimate(),"자동 추정 정책을 확인하세요.");
            MoneyMeaningService.version(current.version(),input.policyVersion());
            var distinct=new HashSet<UUID>();
            int imported=0;
            for(var row:input.rows()){
                require(row!=null&&row.rowId()!=null&&distinct.add(row.rowId())
                        && Set.of("LOAN_RECEIPT","SAVINGS_WITHDRAWAL","PAYROLL").contains(Objects.toString(row.kind(),""))
                        && row.rowHash()!=null&&row.originalHash()!=null,"유효한 원본 행 해석을 확인하세요.");
                require(Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select 1 from money_statement_rows r join money_bank_statements s
                      on s.user_id=r.user_id and s.id=r.statement_id and s.account_id=r.account_id
                      where r.user_id=? and r.id=? and r.direction='IN' and r.amount>0
                        and r.bank_row_hash=? and s.original_source_hash=?
                        and s.verification='OWNER_ATTESTED_NATIVE_REPLAY')
                    """,Boolean.class,owner,row.rowId(),row.rowHash(),row.originalHash())),"검증된 동일 원본 행이 필요합니다.");
                imported+=db.update("""
                    insert into money_integrity_bank_annotations(user_id,row_id,kind,request_id,policy_version)
                      values(?,?,?,?,?) on conflict(user_id,row_id) do nothing
                    """,owner,row.rowId(),row.kind(),input.requestId(),current.version());
                require(row.kind().equals(db.queryForObject("select kind from money_integrity_bank_annotations where user_id=? and row_id=?",
                        String.class,owner,row.rowId())),"동일 원본 행에 다른 해석이 기록돼 있습니다.");
                db.update("""
                    insert into money_integrity_work(user_id,transaction_id)
                    select t.user_id,t.id from money_statement_rows r join money_transactions t on t.user_id=r.user_id
                      and t.to_account_id=r.account_id and t.amount=r.amount and t.currency='KRW'
                      and t.occurred_at between r.occurred_at-interval '59 seconds' and r.occurred_at+interval '59 seconds'
                      and t.type='INCOME' and not t.excluded and t.merged_into is null
                    where r.user_id=? and r.id=? and t.occurred_at>=?
                    on conflict(user_id,transaction_id) do update set status='READY',due_at=now(),attempts=0,updated_at=now()
                      where money_integrity_work.status<>'UNDONE'
                    """,owner,row.rowId(),start(current.fromDate()));
            }
            return Map.of("annotated",imported,"cashDelta",BigDecimal.ZERO);
        });
    }

    public Map<String,Object> undoTracking(Undo input) {
        require(input!=null&&input.requestId()!=null,"되돌리기 요청 ID가 필요합니다.");
        UUID owner=owner();
        return commands.execute(owner,input.requestId(),"MONEY_INTEGRITY_TRACKING_UNDO",List.of("TRACKING_ESTIMATES"),()->{
            int undone=db.update("update money_integrity_tracking_estimates set undone_at=now() where user_id=? and undone_at is null",owner);
            undone+=db.update("update money_integrity_membership_estimates set undone_at=now() where user_id=? and undone_at is null",owner);
            return Map.of("undone",undone,"cashDelta",BigDecimal.ZERO);
        });
    }

    void backfill(boolean daily) {
        for(UUID owner:db.queryForList("select user_id from money_integrity_policy where enabled order by user_id",UUID.class)){
            tx.executeWithoutResult(status->{
                if(!tryLock(owner))return;
                var p=policy(owner);
                if(p.enabled()){
                    linkStatements(owner,p);
                    appendStatements(owner,p);
                    if(p.estimate()) new MoneyIntegrityEstimation(db,owner).fillTracking(start(p.fromDate()),p.version());
                    enqueue(owner,p,daily);
                    run(owner,p,daily?"DAILY":"INCREMENTAL");
                }
            });
        }
    }

    private int appendStatements(UUID owner,Policy p) {
        return p.estimate()?MoneyStatementAutoAdmission.append(db,json,new MoneyService(db,()->owner,json),
                owner,start(p.fromDate()).toInstant(),BATCH):0;
    }

    private int linkStatements(UUID owner,Policy p) {
        return p.estimate()?MoneyStatementAutoAdmission.linkVerifiedNotifications(db,json,new MoneyService(db,()->owner,json),
                owner,start(p.fromDate()).toInstant(),BATCH):0;
    }

    void processDue() {
        for(UUID owner:db.queryForList("""
            select w.user_id from money_integrity_work w join money_integrity_policy p on p.user_id=w.user_id
             where p.enabled and w.status='READY' and w.due_at<=now()
             group by w.user_id order by min(w.due_at),w.user_id limit 10
            """,UUID.class)){
            tx.executeWithoutResult(status->{
                if(!tryLock(owner))return;
                var p=policy(owner);
                if(p.enabled())run(owner,p,"QUEUED");
            });
        }
    }

    private void enqueue(UUID owner,Policy p,boolean retryReview) {
        String reconsider=p.estimate()?"""
            or money_integrity_work.status='APPLIED' and exists(select 1 from money_transactions r
                 where r.user_id=excluded.user_id and r.id=excluded.transaction_id
                   and r.type='REFUND' and r.refund_of is null)
            """:"";
        String onConflict=retryReview?"""
            on conflict(user_id,transaction_id) do update set status='READY',due_at=now(),attempts=0,updated_at=now()
             where money_integrity_work.status in ('REVIEW','FAILED')
            """+reconsider:" on conflict(user_id,transaction_id) do nothing";
        db.update("insert into money_integrity_work(user_id,transaction_id) select t.user_id,t.id "+CANDIDATES+onConflict,
                owner,start(p.fromDate()),p.estimate());
    }

    private void lock(UUID id) {
        db.queryForObject("select pg_advisory_xact_lock(hashtextextended(?,0))",Object.class,"money:"+id);
    }

    private boolean tryLock(UUID id) {
        return Boolean.TRUE.equals(db.queryForObject("select pg_try_advisory_xact_lock(hashtextextended(?,0))",Boolean.class,"money:"+id));
    }

    private Map<String,Object> run(UUID owner,Policy p,String trigger) {
        UUID runId=UUID.randomUUID();
        var candidates=db.queryForList("""
            select transaction_id from money_integrity_work where user_id=? and status='READY' and due_at<=now()
              order by due_at,transaction_id limit ?
            """,UUID.class,owner,BATCH);
        db.update("insert into money_integrity_run(user_id,id,policy_version,trigger) values(?,?,?,?)",owner,runId,p.version(),trigger);
        var money=new MoneyService(db,()->owner,json);
        var accounts=money.accounts();
        int applied=0,review=0,failed=0;
        BigDecimal confirmedAmount=BigDecimal.ZERO;
        int scanned=0;
        for(UUID id:candidates){
            if(!"READY".equals(db.queryForObject("select status from money_integrity_work where user_id=? and transaction_id=?",String.class,owner,id)))continue;
            scanned++;
            try{
                var result=itemTx.execute(status->process(owner,p,runId,money,accounts,id));
                if(result!=null){
                    applied++;
                    confirmedAmount=confirmedAmount.add(result);
                }else if("REVIEW".equals(db.queryForObject("select status from money_integrity_work where user_id=? and transaction_id=?",String.class,owner,id)))review++;
            }catch(CashInvariantViolation error){
                finish(owner,id,"FAILED","CASH_INVARIANT");
                db.update("update money_integrity_policy set enabled=false,version=version+1,updated_at=now() where user_id=?",owner);
                failed++;
                break;
            }catch(RuntimeException error){
                failed++;
                Throwable cause=error;
                while(cause.getCause()!=null&&cause.getCause()!=cause)cause=cause.getCause();
                LoggerFactory.getLogger(MoneyIntegrityService.class).warn(
                    "Money integrity item rolled back: {} SQL state {}",cause.getClass().getSimpleName(),
                    cause instanceof SQLException sql?sql.getSQLState():"none");
                db.update("""
                    update money_integrity_work set attempts=attempts+1,
                       status=case when attempts>=2 then 'FAILED' else 'READY' end,
                       due_at=now()+interval '2 minutes'*(attempts+1),reason='RETRYABLE_FAILURE',updated_at=now()
                       where user_id=? and transaction_id=?
                    """,owner,id);
            }
        }
        db.update("""
            update money_integrity_run set completed_at=now(),scanned=?,applied=?,review=?,failed=?,confirmed_amount=?
             where user_id=? and id=?
            """,scanned,applied,review,failed,confirmedAmount,owner,runId);
        if(failed==0)db.update("update money_integrity_policy set last_success_at=now() where user_id=?",owner);
        return Map.of("id",runId,"scanned",scanned,"applied",applied,"review",review,"failed",failed,
                "confirmedAmount",confirmedAmount,"cashDelta",BigDecimal.ZERO);
    }

    private Plan plan(UUID owner,Policy p,MoneyService money,MoneyTransaction fact,List<MoneyAccount> accounts) {
        UUID id=fact.id();
        var estimation=new MoneyIntegrityEstimation(db,owner);
        Direction direction=MoneyFinancialEvidence.simpleDirection(fact);
        UUID account=direction==Direction.OUT?fact.fromAccountId():fact.toAccountId();
        if(fact.excluded()||fact.mergedInto()!=null||!fact.currency().equals("KRW")
                ||fact.occurredAt().isBefore(start(p.fromDate()).toInstant())||fact.occurredAt().isAfter(Instant.now()))
            return Plan.review("OUTSIDE_SCOPE");
        var activeAccount=accounts.stream().filter(a->a.id().equals(account)&&!a.archived()).findFirst().orElse(null);
        if(p.estimate()&&direction==Direction.IN&&activeAccount!=null&&!fact.manual()
                && !estimation.existingRelation(id)&&!MoneyFinancialEvidence.ownerProtected(db,owner,id)) {
            var bankRelation=estimation.statementCreditRelation(fact,activeAccount);
            if(bankRelation!=null)return new Plan("RELATION_ESTIMATE",bankRelation.kind(),bankRelation.row(),
                    commands.fingerprint(List.of("STATEMENT_CREDIT_RELATION",bankRelation,cash(fact))),id);
        }
        boolean declaredRefund=p.estimate()&&fact.toAccountId()!=null&&fact.refundOf()==null&&estimation.declaredRefund(id);
        if(p.estimate()&&fact.refundOf()==null&&fact.toAccountId()!=null
                && (declaredRefund||fact.type()==TransactionType.REFUND||direction==Direction.IN&&estimation.refundHint(fact))){
            UUID purchase=estimation.refundOriginal(fact);
            if(purchase!=null && (declaredRefund||fact.type()==TransactionType.REFUND||
                    !fact.manual()&&!MoneyFinancialEvidence.ownerProtected(db,owner,id)&&estimation.cashBacked(fact,direction)))
                return new Plan("REFUND_LINK","UNIQUE_MERCHANT_PURCHASE",purchase,
                        commands.fingerprint(List.of("REFUND_LINK",cash(fact),purchase)),purchase);
            if(fact.type()==TransactionType.REFUND&&!estimation.estimatedRefund(id))
                return new Plan("REFUND_ESTIMATE","KNOWN_REFUND_ORIGINAL_PENDING",id,
                        commands.fingerprint(List.of("REFUND_ESTIMATE",cash(fact))),null);
            return Plan.review("REFUND_ORIGINAL_PENDING");
        }
        if("CONFIRMED".equals(fact.meaningState())&&p.estimate()&&direction!=null) {
            if(estimation.cashPair(fact))return Plan.review("ALREADY_CASH_PAIRED");
            boolean estimatedIncome=direction==Direction.IN&&fact.categoryId()==null&&estimation.estimatedIncome(id);
            UUID category=estimation.category(fact,estimatedIncome);
            if(category!=null)return new Plan("CATEGORY","CATEGORY_REFERENCE_OR_FALLBACK",category,
                   commands.fingerprint(List.of("CATEGORY",cash(fact),category)),category);
            if(direction==Direction.IN&&activeAccount!=null&&!fact.manual()&&fact.categoryId()==null
                    && !estimation.existingRelation(id)&&!estimatedIncome&&!estimation.reserved(fact)
                    && !MoneyFinancialEvidence.ownerProtected(db,owner,id)
                    && MoneyFinancialEvidence.reviewConflict(db,owner,fact)==null
                    && MoneyFinancialEvidence.transfer(db,owner,money,fact,accounts)==null
                    && (estimation.cashBacked(fact,direction)||MoneyFinancialEvidence.primaryAttempt(money,fact)!=null))
                return new Plan("ESTIMATE","OBSERVED_EXTERNAL_RECEIPT",id,
                        commands.fingerprint(List.of("INCOME_ESTIMATE",cash(fact))),null);
            return Plan.review("OUTSIDE_SCOPE");
        }
        if(!"UNRESOLVED".equals(fact.meaningState())||direction==null||fact.manual()
                ||fact.refundOf()!=null||fact.transferDestinationStatus()!=null)
            return Plan.review("OUTSIDE_SCOPE");
        String ownerRelation=p.estimate()?estimation.ownerRelation(id,direction):null;
        if(ownerRelation!=null)return new Plan("RELATION_ESTIMATE",ownerRelation,id,
                commands.fingerprint(List.of("RELATION_ESTIMATE",ownerRelation,cash(fact))),null);
        if(activeAccount==null||MoneyFinancialEvidence.ownerProtected(db,owner,id))
            return Plan.review("OWNER_OR_ACCOUNT_PROTECTED");
        String conflict=MoneyFinancialEvidence.reviewConflict(db,owner,fact);
        if(conflict!=null)return Plan.review(conflict);
        if(p.estimate()&&p.linkTransfers()&&fact.categoryId()==null){
            UUID atm=estimation.atmCounterpart(money,fact,direction);
            if(atm!=null)return cashPairPlan(fact,money.transaction(atm),"UNIQUE_ATM_ROUND_TRIP");
        }
        var pair=MoneyFinancialEvidence.transfer(db,owner,money,fact,accounts);
        if(pair!=null){
            if(!p.linkTransfers()||pair.counterpartId()==null||"TRANSFER_COUNTERPART_PROTECTED".equals(pair.reason()))
                return Plan.review(pair.reason());
            var other=money.transaction(pair.counterpartId());
            boolean sameClock=fact.occurredAt().equals(other.occurredAt())&&fact.occurrencePrecision().equals(other.occurrencePrecision());
            if(!sameClock&&!p.estimate()||other.manual()||other.categoryId()!=null||fact.categoryId()!=null
                ||MoneyStatementProtection.hasSource(db,owner,id)||MoneyStatementProtection.hasSource(db,owner,other.id())
                ||MoneyFinancialEvidence.reviewConflict(db,owner,other)!=null)
                return Plan.review("TRANSFER_CLOCK_OR_SOURCE_REVIEW");
            var source=MoneyFinancialEvidence.primaryAttempt(money,fact);
            var peer=MoneyFinancialEvidence.primaryAttempt(money,other);
            var a=state(owner,id);
            var b=state(owner,other.id());
            if(source==null||peer==null||a.overrideVersion()!=0||b.overrideVersion()!=0
                ||a.classificationVersion()!=0||b.classificationVersion()!=0||a.projection()!=null||b.projection()!=null)
                return Plan.review("TRANSFER_METADATA_PROTECTED");
            if(!sameClock)return cashPairPlan(fact,other,"RECIPROCAL_SOURCE_CLOCKS_PRESERVED");
            var debit=direction==Direction.OUT?fact:other;
            var credit=direction==Direction.OUT?other:fact;
            var refs=List.of(source.id(),peer.id()).stream().sorted().toList();
            return new Plan("LINK",pair.reason(),refs.getFirst(),
                    commands.fingerprint(List.of("LINK",debit.id(),credit.id(),cash(debit),cash(credit),refs)),other.id());
        }
        var proof=MoneyFinancialEvidence.ordinary(db,owner,money,fact,accounts);
        if(p.confirmOrdinary() && proof!=null&&(!p.estimate()||!estimation.reserved(fact))){
            var rule=MoneyFinancialEvidence.approvedRule(db,owner,proof);
            if(MoneyFinancialEvidence.externalActivity(fact,proof)||rule!=null)
                return new Plan("CONFIRM",rule==null?"VERIFIED_EXTERNAL_ACTIVITY":"EXACT_OWNER_RULE_AND_SOURCE",
                        proof.attemptId(),commands.fingerprint(Arrays.asList("CONFIRM",cash(fact),proof,rule)),null);
        }
        if(p.estimate()||p.publishDirection()){
            var directionService=new MoneyObservedDirectionService(db,()->owner,money,commands);
            var candidate=directionService.inspect(owner,fact,accounts);
            boolean registered="REGISTER_OBSERVED_DIRECTION".equals(candidate.disposition());
            boolean cashObserved=registered||"ALREADY_REGISTERED".equals(candidate.disposition())&&estimation.cashBacked(fact,direction);
            String inferred=p.estimate()?estimation.inferredRelation(fact,direction,activeAccount,cashObserved):null;
            if(inferred!=null)return new Plan("RELATION_ESTIMATE",inferred,id,
                    commands.fingerprint(List.of("INFERRED_RELATION",inferred,cash(fact))),id);
            if(p.estimate()&&cashObserved){
                if(estimation.reserved(fact))return Plan.review("SPECIAL_RELATION_PENDING");
                return new Plan("ESTIMATE","OBSERVED_CASH_DIRECTION",id,
                        commands.fingerprint(List.of("ESTIMATE",cash(fact))),null);
            }
            if(registered&&p.publishDirection()){
                var raw=MoneyFinancialEvidence.primaryAttempt(money,fact);
                var statements=db.queryForList("""
                    select r.id from money_statement_effects e join money_statement_rows r on r.user_id=e.user_id and r.id=e.row_id
                     where e.user_id=? and e.transaction_id=? order by r.id
                    """,UUID.class,owner,id);
                UUID ref=raw!=null?raw.id():statements.isEmpty()?null:statements.getFirst();
                if(ref!=null)return new Plan("OBSERVE",candidate.disposition(),ref,
                        commands.fingerprint(Arrays.asList("OBSERVE",cash(fact),ref,statements)),null);
            }else if(!registered&&!"ALREADY_REGISTERED".equals(candidate.disposition()))return Plan.review(candidate.disposition());
        }
        return Plan.review("FINANCIAL_MEANING_EVIDENCE_REQUIRED");
    }

    private Plan cashPairPlan(MoneyTransaction first,MoneyTransaction second,String reason) {
        var rows=List.of(first,second).stream().sorted(Comparator.comparing(MoneyTransaction::id)).toList();
        return new Plan("CASH_PAIR",reason,rows.getFirst().id(),commands.fingerprint(
                List.of("CASH_PAIR",rows.getFirst().id(),cash(rows.getFirst()),rows.getLast().id(),cash(rows.getLast()))),second.id());
    }

    private BigDecimal process(UUID owner,Policy p,UUID runId,MoneyService money,List<MoneyAccount> accounts,UUID id) {
        var fact=money.transaction(id);
        var plan=plan(owner,p,money,fact,accounts);
        if(plan.action()==null){
            finish(owner,id,"OUTSIDE_SCOPE".equals(plan.reason())?"NO_CHANGE":"REVIEW",plan.reason());
            return null;
        }
        if(Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from money_integrity_change where user_id=? and (transaction_id=? or related_transaction_id=?)
                and proof_fingerprint=? and undone_at is not null)
            """,Boolean.class,owner,id,id,plan.fingerprint()))){
            finish(owner,id,"UNDONE","PROOF_PREVIOUSLY_UNDONE");
            return null;
        }
        if("LINK".equals(plan.action())){
            applyTransfer(owner,runId,money,fact,money.transaction(plan.related()),plan);
            return BigDecimal.ZERO;
        }
        if("CASH_PAIR".equals(plan.action())){
            applyCashPair(owner,p,runId,money,fact,money.transaction(plan.related()),plan);
            return BigDecimal.ZERO;
        }
        var before=state(owner,id);
        var cash=cash(fact);
        boolean categoryOnly="CATEGORY".equals(plan.action());
        boolean displayedIncome="ESTIMATE".equals(plan.action())&&"OBSERVED_EXTERNAL_RECEIPT".equals(plan.reason());
        boolean estimate="ESTIMATE".equals(plan.action())||displayedIncome;
        boolean refund="REFUND_LINK".equals(plan.action());
        boolean refundEstimate="REFUND_ESTIMATE".equals(plan.action());
        boolean relationEstimate="RELATION_ESTIMATE".equals(plan.action());
        boolean confirm="CONFIRM".equals(plan.action())||estimate||relationEstimate;
        int updated;
        if(categoryOnly){
            updated=db.update("""
               update money_transactions set category_id=?,version=version+1
               where user_id=? and id=? and version=? and category_id is null and meaning_state='CONFIRMED'
               """,plan.related(),owner,id,before.version());
        }else if(refund){
            updated=db.update("""
               update money_transactions set type='REFUND',refund_of=?,meaning_state='CONFIRMED',version=version+1
               where user_id=? and id=? and version=? and refund_of is null
               """,plan.related(),owner,id,before.version());
        }else if(refundEstimate){
            updated=db.update("""
               update money_transactions set version=version+1
                where user_id=? and id=? and version=? and type='REFUND' and refund_of is null
               """,owner,id,before.version());
        }else{
            updated=db.update("""
                update money_transactions set version=version+1,meaning_state=?,
                    observed_direction=case when ? then observed_direction else type end
                 where user_id=? and id=? and version=? and meaning_state=?
                  and not excluded and merged_into is null
                """,confirm?"CONFIRMED":"UNRESOLVED",confirm&&!estimate,owner,id,before.version(),
                displayedIncome||relationEstimate&&"CONFIRMED".equals(before.meaning())?"CONFIRMED":"UNRESOLVED");
        }
        if(updated!=1)throw new OptimisticLockConflictException("자동 처리 중 거래가 변경되었습니다.");
        if(confirm&&!relationEstimate&&!displayedIncome){
            money.applyConfirmedBookkeepingRules(id);
            if(estimate){
                UUID category=new MoneyIntegrityEstimation(db,owner).category(money.transaction(id),true);
                if(category!=null)db.update("update money_transactions set category_id=? where user_id=? and id=? and category_id is null",category,owner,id);
            }else applyConsistentReference(owner,id);
        }
        var after=state(owner,id);
        if(refund?!flow(fact,fact).equals(flow(money.transaction(id),money.transaction(id))):!cash.equals(cash(money.transaction(id))))throw new CashInvariantViolation();
        UUID change=UUID.randomUUID();
        db.update("""
            insert into money_integrity_change(user_id,id,run_id,transaction_id,action,proof_ref,proof_fingerprint,before_value,after_value)
             values (?,?,?,?,?,?,?,cast(? as jsonb),cast(? as jsonb))
            """,owner,change,runId,id,plan.action(),plan.proofRef(),plan.fingerprint(),json.writeValueAsString(before),json.writeValueAsString(after));
        // The established V4 income projection and ledger UI already recognize this automatic audit action.
        String auditAction=switch(plan.action()){
            case "ESTIMATE" -> "INTEGRITY_ESTIMATE";
            case "CATEGORY" -> "INTEGRITY_CATEGORY_ESTIMATE";
            case "REFUND_LINK" -> "INTEGRITY_REFUND_LINK";
            case "REFUND_ESTIMATE" -> "INTEGRITY_REFUND_ESTIMATE";
            case "RELATION_ESTIMATE" -> "INTEGRITY_RELATION_ESTIMATE";
            case "CONFIRM" -> "FINANCIAL_ENGINE_AUTO_CONFIRM";
            default -> "INTEGRITY_OBSERVED_DIRECTION";
        };
        new MoneyMeaningService(db,()->owner,json).audit(id,auditAction,
                Map.of("version",before.version()),Map.of("origin",estimate||categoryOnly||refundEstimate||relationEstimate?"ESTIMATE":"AUTO",
                    "type",fact.type(),"version",after.version(),
                    "runId",runId,"changeId",change,"reason",plan.reason(),"policyVersion",p.version(),
                    "inferredRelation",relationEstimate&&id.equals(plan.related())));
        finish(owner,id,"APPLIED",plan.reason());
        return confirm&&!relationEstimate?fact.amount():BigDecimal.ZERO;
    }

    private void applyConsistentReference(UUID owner,UUID id){
        // Rules and direct overrides have priority. Ignore mixed merchants and conflicting history.
        var options=db.queryForList("""
            select s.category_id, count(*) as examples, bool_or(prior.amount=t.amount) as exact_amount
            from money_transactions t
            join money_transactions prior on prior.user_id=t.user_id and prior.id<>t.id
                and prior.type=t.type and prior.currency=t.currency and prior.meaning_state='CONFIRMED'
                and not prior.excluded and prior.merged_into is null
                and prior.occurred_at<t.occurred_at and prior.occurred_at>=t.occurred_at-interval '180 days'
                and coalesce(prior.from_account_id,prior.to_account_id)=coalesce(t.from_account_id,t.to_account_id)
                and lower(trim(prior.counterparty_text))=lower(trim(t.counterparty_text))
            join money_classification_state s on s.user_id=t.user_id and s.transaction_id=prior.id
                and s.direct_protected and not s.future_reference_excluded
            join money_categories c on c.user_id=t.user_id and c.id=s.category_id and c.kind=t.type and not c.archived
            where t.user_id=? and t.id=? and t.category_id is null and length(trim(t.counterparty_text))>=3
              and lower(t.counterparty_text) !~ '(쿠팡|coupang|네이버|naver|11번가|옥션|마트|백화점|market|페이)'
              and not exists(select 1 from money_rule_projections p where p.user_id=t.user_id and p.transaction_id=t.id
                  and jsonb_exists(p.defaults,'categoryId'))
              and not exists(select 1 from money_bookkeeping_overrides b where b.user_id=t.user_id and b.transaction_id=t.id
                  and b.slot=0 and jsonb_exists(b.overrides,'categoryId'))
              and not exists(select 1 from money_classification_state own where own.user_id=t.user_id
                  and own.transaction_id=t.id and own.direct_protected)
              and not exists(select 1 from money_categories parent where parent.user_id=t.user_id and parent.id=c.parent_id and parent.archived)
              and (t.type='EXPENSE' or exists(select 1 from money_v4_income_categories policy
                    where policy.user_id=t.user_id and policy.category_id in (c.id,c.parent_id) and policy.basis='QUALIFIED'))
            group by s.category_id
            """,owner,id);
        if(options.size()==1){
            var option=options.getFirst();
            if(Boolean.TRUE.equals(option.get("exact_amount"))||((Number)option.get("examples")).longValue()>=2)
                db.update("update money_transactions set category_id=? where user_id=? and id=? and category_id is null",
                        option.get("category_id"),owner,id);
        }
    }

    private void applyTransfer(UUID owner,UUID run,MoneyService money,MoneyTransaction a,MoneyTransaction b,Plan plan) {
        var debit=a.fromAccountId()!=null?a:b;
        var credit=debit.id().equals(a.id())?b:a;
        var before=new PairState(state(owner,debit.id()),state(owner,credit.id()));
        var previous=flow(debit,credit);
        transferEditor(owner,money).linkForIntegrity(debit.id(),credit.id(),debit.version(),credit.version());
        if(!previous.equals(flow(money.transaction(debit.id()),money.transaction(credit.id()))))throw new CashInvariantViolation();
        var after=new PairState(state(owner,debit.id()),state(owner,credit.id()));
        db.update("""
            insert into money_integrity_change(user_id,id,run_id,transaction_id,related_transaction_id,action,proof_ref,
                proof_fingerprint,before_value,after_value) values(?,?,?,?,?,'LINK',?,?,cast(? as jsonb),cast(? as jsonb))
            """,owner,UUID.randomUUID(),run,debit.id(),credit.id(),plan.proofRef(),plan.fingerprint(),
                json.writeValueAsString(before),json.writeValueAsString(after));
        finish(owner,debit.id(),"APPLIED",plan.reason());
        finish(owner,credit.id(),"APPLIED",plan.reason());
    }

    private record Leg(UUID account,BigDecimal signed,Instant occurredAt,String currency) {}

    private void applyCashPair(UUID owner,Policy policy,UUID run,MoneyService money,MoneyTransaction a,MoneyTransaction b,Plan plan){
        var before=new PairState(state(owner,a.id()),state(owner,b.id()));
        for(var fact:List.of(a,b)){
            if(db.update("""
                update money_transactions set meaning_state='CONFIRMED',version=version+1
                 where user_id=? and id=? and version=? and meaning_state='UNRESOLVED'
                """,owner,fact.id(),fact.version())!=1)throw new OptimisticLockConflictException("양쪽 거래가 변경되었습니다.");
            if(!cash(fact).equals(cash(money.transaction(fact.id()))))throw new CashInvariantViolation();
        }
        var after=new PairState(state(owner,a.id()),state(owner,b.id()));
        UUID change=UUID.randomUUID();
        db.update("""
            insert into money_integrity_change(user_id,id,run_id,transaction_id,related_transaction_id,action,proof_ref,
                proof_fingerprint,before_value,after_value) values(?,?,?,?,?,'CASH_PAIR',?,?,cast(? as jsonb),cast(? as jsonb))
            """,owner,change,run,a.id(),b.id(),plan.proofRef(),plan.fingerprint(),
                json.writeValueAsString(before),json.writeValueAsString(after));
        var audit=new MoneyMeaningService(db,()->owner,json);
        for(var fact:List.of(a,b)){
            var peer=fact.id().equals(a.id())?b:a;
            audit.audit(fact.id(),"INTEGRITY_CASH_PAIR",Map.of("version",fact.version()),
                    Map.of("origin","AUTO","version",fact.version()+1,"peerId",peer.id(),"peerVersion",peer.version()+1,
                        "runId",run,"changeId",change,"reason",plan.reason(),"policyVersion",policy.version()));
            finish(owner,fact.id(),"APPLIED",plan.reason());
        }
    }
    private static Set<Leg> flow(MoneyTransaction first,MoneyTransaction second){
        var effects=new HashSet<Leg>();
        for(var fact:List.of(first,second)){
            if(fact.excluded()||fact.mergedInto()!=null)continue;
            if(fact.fromAccountId()!=null)effects.add(new Leg(fact.fromAccountId(),fact.amount().negate(),fact.occurredAt(),fact.currency()));
            if(fact.toAccountId()!=null)effects.add(new Leg(fact.toAccountId(),fact.amount(),fact.occurredAt(),fact.currency()));
        }
        return effects;
    }

    private MoneyUnifiedBookkeepingService transferEditor(UUID owner,MoneyService money){
        var product=new MoneyProductService(db,()->owner,money,json);
        var web=new MoneyWebService(db,()->owner,money,product,json);
        var financial=new MoneyFinancialService(db,()->owner,money,product,web,json);
        return new MoneyUnifiedBookkeepingService(db,()->owner,json,money,product,web,financial,commands);
    }

    private void finish(UUID owner,UUID id,String status,String reason) {
        db.update("""
            update money_integrity_work set status=?,reason=?,updated_at=now() where user_id=? and transaction_id=?
            """,status,reason,owner,id);
    }

    private static Cash cash(MoneyTransaction fact) {
        return new Cash(fact.type(),fact.fromAccountId(),fact.toAccountId(),fact.amount(),fact.currency(),fact.occurredAt(),fact.excluded(),fact.mergedInto());
    }

    private State state(UUID owner,UUID id) {
        return db.query("""
            select t.version,t.meaning_state,t.observed_direction,t.category_id,t.title,t.memo,
                  coalesce(b.version,0) as override_version,coalesce(c.version,0) as classification_version,
                  p.defaults::text,p.evidence::text,p.version as projection_version,
                  concat_ws('|',
                      (select string_agg(concat_ws(':',s.raw_event_id,s.parse_attempt_id,s.relationship),',' order by s.raw_event_id)
                         from money_transaction_sources s where s.user_id=t.user_id and s.transaction_id=t.id),
                      (select string_agg(e.row_id::text,',' order by e.row_id)
                         from money_statement_effects e where e.user_id=t.user_id and e.transaction_id=t.id)) as source_stamp,
                  t.type,t.refund_of
              from money_transactions t
              left join money_bookkeeping_overrides b on b.user_id=t.user_id and b.transaction_id=t.id and b.slot=0
              left join money_classification_state c on c.user_id=t.user_id and c.transaction_id=t.id
              left join money_rule_projections p on p.user_id=t.user_id and p.transaction_id=t.id
             where t.user_id=? and t.id=?
            """,(r,n)->new State(r.getLong(1),r.getString(2),r.getString(3),r.getObject(4,UUID.class),r.getString(5),
                    r.getString(6),r.getLong(7),r.getLong(8),r.getObject(11)==null?null:new Projection(r.getString(9),r.getString(10),r.getLong(11)),
                    r.getString(12),r.getString(13),r.getObject(14,UUID.class)),
                owner,id).stream().findFirst().orElseThrow(()->new ResourceNotFoundException("소유 거래를 찾을 수 없습니다."));
    }

    private boolean sameState(State expected, State actual) {
        return expected.equals(actual)||expected.type()==null&&expected.equals(new State(actual.version(),actual.meaning(),
                actual.direction(),actual.category(),actual.title(),actual.memo(),actual.overrideVersion(),
                actual.classificationVersion(),actual.projection(),actual.sourceStamp(),null,null));
    }

    public Map<String,Object> undo(UUID target,boolean run,Undo input) {
        require(input!=null&&input.requestId()!=null,"되돌리기 요청 ID가 필요합니다.");
        UUID owner=owner();
        return commands.execute(owner,input.requestId(),"MONEY_INTEGRITY_UNDO",List.of(target,run),()->{
            var rows=db.queryForList("""
                select id,transaction_id,related_transaction_id,action,before_value::text,after_value::text from money_integrity_change
                 where user_id=? and undone_at is null and
                """+(run?" run_id=?":" id=?")+" order by created_at desc,id desc",owner,target);
            require(!rows.isEmpty(),"되돌릴 자동 처리가 없습니다.");
            var money=new MoneyService(db,()->owner,json);
            for(var row:rows){
                UUID id=(UUID)row.get("transaction_id");
                if("CASH_PAIR".equals(row.get("action"))){
                    var other=(UUID)row.get("related_transaction_id");
                    var before=json.readValue((String)row.get("before_value"),PairState.class);
                    var after=json.readValue((String)row.get("after_value"),PairState.class);
                    undoCashPairRow(owner,money,id,before.debit(),after.debit());
                    undoCashPairRow(owner,money,other,before.credit(),after.credit());
                    db.update("update money_integrity_change set undone_at=now() where user_id=? and id=?",owner,row.get("id"));
                    continue;
                }
                if("LINK".equals(row.get("action"))){
                    undoTransfer(owner,money,id,(UUID)row.get("related_transaction_id"),
                            json.readValue((String)row.get("after_value"),PairState.class));
                    db.update("update money_integrity_change set undone_at=now() where user_id=? and id=?",owner,row.get("id"));
                    continue;
                }
                var before=json.readValue((String)row.get("before_value"),State.class);
                var after=json.readValue((String)row.get("after_value"),State.class);
                String action=(String)row.get("action");
                if(!sameState(after,state(owner,id))||MoneyFinancialEvidence.ownerProtected(db,owner,id)&&
                       !Set.of("CATEGORY","REFUND_LINK","REFUND_ESTIMATE","RELATION_ESTIMATE").contains(action))
                    throw new OptimisticLockConflictException("후속 거래 수정이 있어 자동 처리 전체를 되돌릴 수 없습니다.");
                var current=money.transaction(id);
                var cash=cash(current);
                db.update("""
                    update money_transactions set version=version+1,meaning_state=?,observed_direction=?,category_id=?,title=?,memo=?,
                       type=coalesce(?,type),refund_of=case when ? then ? else refund_of end
                     where user_id=? and id=? and version=?
                    """,before.meaning(),before.direction(),before.category(),before.title(),before.memo(),before.type(),
                        "REFUND_LINK".equals(action),before.refundOf(),owner,id,after.version());
                if(!Objects.equals(before.projection(),after.projection())){
                    if(before.projection()==null)db.update("delete from money_rule_projections where user_id=? and transaction_id=?",owner,id);
                    else db.update("""
                        update money_rule_projections set defaults=cast(? as jsonb),evidence=cast(? as jsonb),version=version+1,updated_at=now()
                         where user_id=? and transaction_id=?
                        """,before.projection().defaults(),before.projection().evidence(),owner,id);
                }
                var restored=money.transaction(id);
                if("REFUND_LINK".equals(action)?!flow(current,current).equals(flow(restored,restored)):!cash.equals(cash(restored)))
                    throw new CashInvariantViolation();
                db.update("update money_integrity_change set undone_at=now() where user_id=? and id=?",owner,row.get("id"));
                finish(owner,id,"UNDONE","OWNER_UNDID_AUTOMATIC_CHANGE");
                new MoneyMeaningService(db,()->owner,json).audit(id,"INTEGRITY_UNDO",Map.of("version",after.version()),
                        Map.of("origin","OWNER","requestId",input.requestId(),"changeId",row.get("id")));
            }
            return Map.of("undone",rows.size(),"cashDelta",BigDecimal.ZERO);
        });
    }

    private void undoCashPairRow(UUID owner,MoneyService money,UUID id,State before,State after){
        if(!after.equals(state(owner,id))||MoneyFinancialEvidence.ownerProtected(db,owner,id))
            throw new OptimisticLockConflictException("연결 후 변경된 거래를 먼저 확인하세요.");
        var cash=cash(money.transaction(id));
        db.update("update money_transactions set meaning_state=?,version=version+1 where user_id=? and id=? and version=?",
                before.meaning(),owner,id,after.version());
        if(!cash.equals(cash(money.transaction(id))))throw new CashInvariantViolation();
        finish(owner,id,"UNDONE","OWNER_UNDID_AUTOMATIC_CHANGE");
    }

    private void undoTransfer(UUID owner,MoneyService money,UUID debit,UUID credit,PairState expected){
        if(!sameState(expected.debit(),state(owner,debit))||!sameState(expected.credit(),state(owner,credit))
                ||MoneyFinancialEvidence.ownerProtected(db,owner,debit)||MoneyFinancialEvidence.ownerProtected(db,owner,credit))
            throw new OptimisticLockConflictException("이체에 후속 수정이 있어 되돌릴 수 없습니다.");
        var before=flow(money.transaction(debit),money.transaction(credit));
        transferEditor(owner,money).unlinkForIntegrity(debit);
        if(!before.equals(flow(money.transaction(debit),money.transaction(credit))))throw new CashInvariantViolation();
        finish(owner,debit,"UNDONE","OWNER_UNDID_AUTOMATIC_CHANGE");
        finish(owner,credit,"UNDONE","OWNER_UNDID_AUTOMATIC_CHANGE");
    }

    private static final class CashInvariantViolation extends RuntimeException {}
}
