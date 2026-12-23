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
          and t.meaning_state='UNRESOLVED' and t.type in ('INCOME','EXPENSE')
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

    public record Policy(boolean enabled,boolean confirmOrdinary,boolean publishDirection,boolean linkTransfers,LocalDate fromDate,long version,Instant lastSuccessAt) {}
    public record Change(Boolean enabled,Boolean confirmOrdinary,Boolean publishDirection,Boolean linkTransfers,LocalDate fromDate,Long expectedVersion) {}
    public record Trial(LocalDate fromDate,Boolean confirmOrdinary,Boolean publishDirection,Boolean linkTransfers) {}
    public record Undo(UUID requestId) {}
    private record Plan(String action,String reason,UUID proofRef,String fingerprint,UUID related) {
        static Plan review(String reason) { return new Plan(null,reason,null,null,null); }
    }
    private record Projection(String defaults,String evidence,long version) {}
    private record State(long version,String meaning,String direction,UUID category,String title,String memo,
            long overrideVersion,long classificationVersion,Projection projection,String sourceStamp) {}
    private record PairState(State debit,State credit) {}
    private record Cash(TransactionType type,UUID from,UUID to,BigDecimal amount,String currency,Instant occurredAt,boolean excluded,UUID merged) {}

    private UUID owner(){ return users.getCurrentUserId(); }

    private Policy policy(UUID owner) {
        return db.query("""
            select enabled,confirm_ordinary,publish_direction,link_transfers,from_date,version,last_success_at
              from money_integrity_policy where user_id=?
            """,(r,n)->new Policy(r.getBoolean(1),r.getBoolean(2),r.getBoolean(3),r.getBoolean(4),r.getObject(5,LocalDate.class),
                r.getLong(6),r.getTimestamp(7)==null?null:r.getTimestamp(7).toInstant()),owner).stream()
            .findFirst().orElse(new Policy(false,true,true,true,LocalDate.now(SEOUL),0,null));
    }

    public Map<String,Object> status() {
        UUID owner=owner();
        return Map.of("policy",policy(owner),"batchLimit",BATCH,"incrementalMinutes",15,"dailyKst","03:00",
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

    private void validate(LocalDate from,Boolean confirm,Boolean observe,Boolean transfers) {
        require(from!=null&&!from.isAfter(LocalDate.now(SEOUL))&&confirm!=null&&observe!=null&&transfers!=null&&(confirm||observe||transfers),
                "시작일과 자동 처리 범위를 확인하세요.");
    }

    public Map<String,Object> preview(Trial input) {
        require(input!=null,"검사 조건이 필요합니다.");
        validate(input.fromDate(),input.confirmOrdinary(),input.publishDirection(),input.linkTransfers());
        var owner=owner();
        return tx.execute(status->{
            var money=new MoneyService(db,()->owner,json);
            var scope=new Policy(false,input.confirmOrdinary(),input.publishDirection(),input.linkTransfers(),input.fromDate(),0,null);
            var accounts=money.accounts();
            var ids=db.queryForList("select t.id "+CANDIDATES+" order by t.occurred_at,t.id limit 1001",UUID.class,owner,start(input.fromDate()));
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
        validate(input.fromDate(),input.confirmOrdinary(),input.publishDirection(),input.linkTransfers());
        UUID owner=owner();
        return tx.execute(status->{
            lock(owner);
            Policy before=policy(owner);
            if(before.version()!=input.expectedVersion())throw new OptimisticLockConflictException("자동 처리 정책이 변경되었습니다.");
            db.update("""
                insert into money_integrity_policy(user_id,enabled,confirm_ordinary,publish_direction,link_transfers,from_date,version)
                values (?,?,?,?,?,?,1) on conflict(user_id) do update set enabled=excluded.enabled,
                   confirm_ordinary=excluded.confirm_ordinary,publish_direction=excluded.publish_direction,
                   link_transfers=excluded.link_transfers,from_date=excluded.from_date,version=money_integrity_policy.version+1,updated_at=now()
                """,owner,input.enabled(),input.confirmOrdinary(),input.publishDirection(),input.linkTransfers(),input.fromDate());
            var after=policy(owner);
            if(after.enabled())enqueue(owner,after,true);
            return after;
        });
    }

    public Map<String,Object> inspectNow() {
        UUID owner=owner();
        return tx.execute(status->{
            lock(owner);
            var p=policy(owner);
            require(p.enabled(),"자동 처리 정책이 일시정지 또는 미설정 상태입니다.");
            enqueue(owner,p,true);
            return run(owner,p,"OWNER_SCAN");
        });
    }

    void backfill(boolean daily) {
        for(UUID owner:db.queryForList("select user_id from money_integrity_policy where enabled order by user_id",UUID.class)){
            tx.executeWithoutResult(status->{
                if(!tryLock(owner))return;
                var p=policy(owner);
                if(p.enabled()){
                    enqueue(owner,p,daily);
                    run(owner,p,daily?"DAILY":"INCREMENTAL");
                }
            });
        }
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
        String onConflict=retryReview?"""
            on conflict(user_id,transaction_id) do update set status='READY',due_at=now(),attempts=0,updated_at=now()
             where money_integrity_work.status in ('REVIEW','FAILED')
            """:" on conflict(user_id,transaction_id) do nothing";
        db.update("insert into money_integrity_work(user_id,transaction_id) select t.user_id,t.id "+CANDIDATES+onConflict,
                owner,start(p.fromDate()));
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
        Direction direction=MoneyFinancialEvidence.simpleDirection(fact);
        UUID account=direction==Direction.OUT?fact.fromAccountId():fact.toAccountId();
        if(!"UNRESOLVED".equals(fact.meaningState())||direction==null||fact.excluded()||fact.mergedInto()!=null
                ||!fact.currency().equals("KRW")||fact.manual()||fact.refundOf()!=null||fact.transferDestinationStatus()!=null
                ||fact.occurredAt().isBefore(start(p.fromDate()).toInstant())||fact.occurredAt().isAfter(Instant.now()))
            return Plan.review("OUTSIDE_SCOPE");
        if(accounts.stream().noneMatch(a->a.id().equals(account)&&!a.archived())||MoneyFinancialEvidence.ownerProtected(db,owner,id))
            return Plan.review("OWNER_OR_ACCOUNT_PROTECTED");
        String conflict=MoneyFinancialEvidence.reviewConflict(db,owner,fact);
        if(conflict!=null)return Plan.review(conflict);
        var pair=MoneyFinancialEvidence.transfer(db,owner,money,fact,accounts);
        if(pair!=null){
            if(!p.linkTransfers()||pair.counterpartId()==null||"TRANSFER_COUNTERPART_PROTECTED".equals(pair.reason()))
                return Plan.review(pair.reason());
            var other=money.transaction(pair.counterpartId());
            if(!fact.occurredAt().equals(other.occurredAt())||!fact.occurrencePrecision().equals(other.occurrencePrecision())
                ||other.manual()||other.categoryId()!=null||fact.categoryId()!=null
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
            var debit=direction==Direction.OUT?fact:other;
            var credit=direction==Direction.OUT?other:fact;
            var refs=List.of(source.id(),peer.id()).stream().sorted().toList();
            return new Plan("LINK",pair.reason(),refs.getFirst(),
                    commands.fingerprint(List.of("LINK",debit.id(),credit.id(),cash(debit),cash(credit),refs)),other.id());
        }
        var proof=MoneyFinancialEvidence.ordinary(db,owner,money,fact,accounts);
        if(p.confirmOrdinary() && proof!=null){
            var rule=MoneyFinancialEvidence.approvedRule(db,owner,proof);
            if(MoneyFinancialEvidence.externalActivity(fact,proof)||rule!=null)
                return new Plan("CONFIRM",rule==null?"VERIFIED_EXTERNAL_ACTIVITY":"EXACT_OWNER_RULE_AND_SOURCE",
                        proof.attemptId(),commands.fingerprint(Arrays.asList("CONFIRM",cash(fact),proof,rule)),null);
        }
        if(p.publishDirection()){
            var directionService=new MoneyObservedDirectionService(db,()->owner,money,commands);
            var candidate=directionService.inspect(owner,fact,accounts);
            if("REGISTER_OBSERVED_DIRECTION".equals(candidate.disposition())){
                var raw=MoneyFinancialEvidence.primaryAttempt(money,fact);
                var statements=db.queryForList("""
                    select r.id from money_statement_effects e join money_statement_rows r on r.user_id=e.user_id and r.id=e.row_id
                     where e.user_id=? and e.transaction_id=? order by r.id
                    """,UUID.class,owner,id);
                UUID ref=raw!=null?raw.id():statements.isEmpty()?null:statements.getFirst();
                if(ref!=null)return new Plan("OBSERVE",candidate.disposition(),ref,
                        commands.fingerprint(Arrays.asList("OBSERVE",cash(fact),ref,statements)),null);
            }else if(!"ALREADY_REGISTERED".equals(candidate.disposition()))return Plan.review(candidate.disposition());
        }
        return Plan.review("FINANCIAL_MEANING_EVIDENCE_REQUIRED");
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
        var before=state(owner,id);
        var cash=cash(fact);
        boolean confirm="CONFIRM".equals(plan.action());
        int updated=db.update("""
            update money_transactions set version=version+1,meaning_state=?,
                observed_direction=case when ? then observed_direction else type end
             where user_id=? and id=? and version=? and meaning_state='UNRESOLVED'
              and not excluded and merged_into is null
            """,confirm?"CONFIRMED":"UNRESOLVED",confirm,owner,id,before.version());
        if(updated!=1)throw new OptimisticLockConflictException("자동 처리 중 거래가 변경되었습니다.");
        if(confirm){
            money.applyConfirmedBookkeepingRules(id);
            applyConsistentReference(owner,id);
        }
        var after=state(owner,id);
        if(!cash.equals(cash(money.transaction(id))))throw new CashInvariantViolation();
        UUID change=UUID.randomUUID();
        db.update("""
            insert into money_integrity_change(user_id,id,run_id,transaction_id,action,proof_ref,proof_fingerprint,before_value,after_value)
             values (?,?,?,?,?,?,?,cast(? as jsonb),cast(? as jsonb))
            """,owner,change,runId,id,plan.action(),plan.proofRef(),plan.fingerprint(),json.writeValueAsString(before),json.writeValueAsString(after));
        // The established V4 income projection and ledger UI already recognize this automatic audit action.
        new MoneyMeaningService(db,()->owner,json).audit(id,confirm?"FINANCIAL_ENGINE_AUTO_CONFIRM":"INTEGRITY_OBSERVED_DIRECTION",
                Map.of("version",before.version()),Map.of("origin","AUTO","type",fact.type(),"version",after.version(),
                    "runId",runId,"changeId",change,"reason",plan.reason(),"policyVersion",p.version()));
        finish(owner,id,"APPLIED",plan.reason());
        return confirm?fact.amount():BigDecimal.ZERO;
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
                         from money_statement_effects e where e.user_id=t.user_id and e.transaction_id=t.id)) as source_stamp
              from money_transactions t
              left join money_bookkeeping_overrides b on b.user_id=t.user_id and b.transaction_id=t.id and b.slot=0
              left join money_classification_state c on c.user_id=t.user_id and c.transaction_id=t.id
              left join money_rule_projections p on p.user_id=t.user_id and p.transaction_id=t.id
             where t.user_id=? and t.id=?
            """,(r,n)->new State(r.getLong(1),r.getString(2),r.getString(3),r.getObject(4,UUID.class),r.getString(5),
                    r.getString(6),r.getLong(7),r.getLong(8),r.getObject(11)==null?null:new Projection(r.getString(9),r.getString(10),r.getLong(11)),r.getString(12)),
                owner,id).stream().findFirst().orElseThrow(()->new ResourceNotFoundException("소유 거래를 찾을 수 없습니다."));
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
                if("LINK".equals(row.get("action"))){
                    undoTransfer(owner,money,id,(UUID)row.get("related_transaction_id"),
                            json.readValue((String)row.get("after_value"),PairState.class));
                    db.update("update money_integrity_change set undone_at=now() where user_id=? and id=?",owner,row.get("id"));
                    continue;
                }
                var before=json.readValue((String)row.get("before_value"),State.class);
                var after=json.readValue((String)row.get("after_value"),State.class);
                if(!after.equals(state(owner,id))||MoneyFinancialEvidence.ownerProtected(db,owner,id))
                    throw new OptimisticLockConflictException("후속 거래 수정이 있어 자동 처리 전체를 되돌릴 수 없습니다.");
                var cash=cash(money.transaction(id));
                db.update("""
                    update money_transactions set version=version+1,meaning_state=?,observed_direction=?,category_id=?,title=?,memo=?
                     where user_id=? and id=? and version=?
                    """,before.meaning(),before.direction(),before.category(),before.title(),before.memo(),owner,id,after.version());
                if(!Objects.equals(before.projection(),after.projection())){
                    if(before.projection()==null)db.update("delete from money_rule_projections where user_id=? and transaction_id=?",owner,id);
                    else db.update("""
                        update money_rule_projections set defaults=cast(? as jsonb),evidence=cast(? as jsonb),version=version+1,updated_at=now()
                         where user_id=? and transaction_id=?
                        """,before.projection().defaults(),before.projection().evidence(),owner,id);
                }
                if(!cash.equals(cash(money.transaction(id))))throw new CashInvariantViolation();
                db.update("update money_integrity_change set undone_at=now() where user_id=? and id=?",owner,row.get("id"));
                finish(owner,id,"UNDONE","OWNER_UNDID_AUTOMATIC_CHANGE");
                new MoneyMeaningService(db,()->owner,json).audit(id,"INTEGRITY_UNDO",Map.of("version",after.version()),
                        Map.of("origin","OWNER","requestId",input.requestId(),"changeId",row.get("id")));
            }
            return Map.of("undone",rows.size(),"cashDelta",BigDecimal.ZERO);
        });
    }

    private void undoTransfer(UUID owner,MoneyService money,UUID debit,UUID credit,PairState expected){
        if(!expected.debit().equals(state(owner,debit))||!expected.credit().equals(state(owner,credit))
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
