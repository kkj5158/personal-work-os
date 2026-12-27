package com.kafka.backend.study;

import static com.kafka.backend.study.LearningInput.*;
import static com.kafka.backend.study.LearningRecords.*;
import static com.kafka.backend.study.StudyException.*;
import static com.kafka.backend.study.StudyValidation.JSON;
import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.log.LogService;
import com.kafka.backend.orbit.OrbitMoneyProofFilter;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@Service
class LearningCommands {
    final LearningRecords records;
    final CurrentUserProvider users;
    final Clock clock;
    final LogService log;
    private LearningContextOutbox contextOutbox;

    @Autowired(required=false) void setContextOutbox(LearningContextOutbox outbox) { this.contextOutbox = outbox; }
    @Autowired LearningCommands(LearningRecords r,CurrentUserProvider u,LogService log){this(r,u,log,Clock.systemUTC());}
    LearningCommands(LearningRecords r,CurrentUserProvider u,LogService log,Clock clock){
        records=r;users=u;this.log=log;this.clock=clock;
    }

    public UUID owner(){return users.getCurrentUserId();}
    public long now(){return clock.instant().getEpochSecond();}

    @Transactional
    public JsonNode execute(String action,UUID target,JsonNode body,boolean delegated) {
        if(action.equals("finish") && !delegated)
            throw new StudyException(403,"FORBIDDEN","스터디 LOG 저장은 승인된 ORBIT 연결이 필요합니다.");
        bounded(body);
        UUID owner=users.getCurrentUserId(),key=uuid(body,"operationKey");
        records.lock(owner);
        String canonical=records.db.queryForObject("select (?::jsonb)::text",String.class,body.toString());
        String hash=OrbitMoneyProofFilter.digest(action+"/"+target+"/"+canonical);
        var replay=records.db.query("select request_hash,response from study_learning_operation where owner_id=? and operation_key=?",
            (r,i)->Map.entry(r.getString(1),r.getString(2)),owner,key);
        if(!replay.isEmpty()){
            if(!replay.getFirst().getKey().equals(hash))throw conflict();
            return JSON.readTree(replay.getFirst().getValue());
        }
        long now=clock.instant().getEpochSecond();
        if(now<records.latest(owner))throw new StudyException(503,"CLOCK_REGRESSION","서버 시계 복구 후 같은 요청으로 재시도하세요.");
        UUID id=target;
        String startDisposition=null;
        if(action.equals("start")) {
            fields(body,"operationKey","title","topics","timeMode");
            String timeMode=body.has("timeMode")?string(body,"timeMode",20):"OBSERVATION";
            require(Set.of("OBSERVATION","CHAT_TIMER").contains(timeMode));
            var init=JSON.createObjectNode();
            if(body.has("title"))init.put("title",string(body,"title",200));
            if(body.has("topics")){
                var topics=body.path("topics");require(topics.isArray()&&topics.size()<=30);
                for(var item:topics)require(item.isString() && item.asString().length()<=500);
                init.set("topics",topics);
            }
            var open=records.open(owner);
            startDisposition=open.isPresent()?"EXISTING_OPEN":"CREATED";
            if(open.isPresent())id=open.get().id();
            else {
                id=UUID.randomUUID();
                records.db.update("insert into study_learning_session(id,owner_id,status,source,started,effective_start,summary,provenance,time_mode) values (?,?,'ACTIVE',?,?,?,?::jsonb,?,?)",
                    id,owner,delegated?"CHATGPT_MCP":"WEB",now,now,init.toString(),delegated?"AI_GENERATED":"USER_EDITED",timeMode);
            }
        } else if(action.equals("manual")) {
            fields(body,"operationKey","effectiveStart","effectiveEnd","allocations","reason","summary");
            string(body,"reason",500);
            long start=instant(body,"effectiveStart"),end=instant(body,"effectiveEnd");
            require(end<=now && start>=0 && end>=start && end-start<=93L*86400);
            var days=allocations(body.path("allocations"),start,end);
            var summary=summary(body.path("summary"));
            id=UUID.randomUUID();records.checkSpan(owner,id,start,end);
            var original=JSON.createObjectNode().put("measurementCoverage","MANUAL").put("receiptId",key.toString());
            original.set("summary",summary);original.set("allocations",body.path("allocations"));
            records.db.update("""
                insert into study_learning_session(id,owner_id,status,source,started,ended,effective_start,effective_end,summary,original,provenance)
                values (?,?,'COMPLETED','MANUAL',?,?,?,?,?::jsonb,?::jsonb,'USER_MANUAL')
                """,id,owner,start,end,start,end,summary.toString(),original.toString());
            records.writeDays(owner,id,days,end);
        } else {
            var s=records.session(owner,id);
            if(number(body,"expectedRevision")!=s.revision())throw conflict();
            transition(owner,s,action,body,key,now,delegated);
            records.db.update("update study_learning_session set revision=revision+1 where id=? and owner_id=?",id,owner);
        }
        var saved = records.session(owner,id);
        if (contextOutbox != null) contextOutbox.register(owner, saved, action, body,
            body.path("indexCheckpoint").asBoolean(false) ? records.checkpoint(owner,id) : JSON.nullNode());
        var result=records.detail(owner,saved,now);
        if(startDisposition!=null)result.put("startDisposition",startDisposition);
        result.put("receiptId",key.toString()).put("operationKey",key.toString());
        records.db.update("""
            insert into study_learning_operation(owner_id,session_id,operation_key,at_second,action,request_hash,reason,response)
            values (?,?,?,?,?,?,?,?::jsonb)
            """,owner,id,key,now,action,hash,body.path("reason").asString(null),result.toString());
        return records.receipt(owner,key);
    }
    private void transition(UUID owner,Session s,String action,JsonNode body,UUID key,long now,boolean delegated) {
        UUID id=s.id();
        if(Set.of("update","delete","restore").contains(action)){
            if(!s.status().equals("COMPLETED") || s.deleted()!=action.equals("restore"))throw conflict();
            string(body,"reason",500);
            if(action.equals("update")){
                fields(body,"operationKey","expectedRevision","summary","allocations","effectiveStart","effectiveEnd","reason","indexLearningContext","indexCheckpoint","indexDecisions","indexNarrative");
                LearningContextOutbox.validateSelection(body);
                require(body.has("summary") || body.has("allocations") ||
                    body.has("indexLearningContext") && contextOutbox != null && contextOutbox.enabled());
                require(body.has("allocations")||(!body.has("effectiveStart")&&!body.has("effectiveEnd")));
                if(body.has("summary"))records.db.update("update study_learning_session set summary=?::jsonb,provenance='USER_EDITED' where id=? and owner_id=?",
                    summary(body.path("summary")).toString(),id,owner);
                if(body.has("allocations")){
                    long start=body.has("effectiveStart")?instant(body,"effectiveStart"):s.effectiveStart(),
                         end=body.has("effectiveEnd")?instant(body,"effectiveEnd"):s.effectiveEnd();
                    require(start>=0&&end<=now&&end>=start);
                    var days=allocations(body.path("allocations"),start,end);records.checkSpan(owner,id,start,end);
                    records.writeDays(owner,id,days,end);
                    records.db.update("update study_learning_session set effective_start=?,effective_end=? where id=? and owner_id=?",start,end,id,owner);
                }
            } else {
                fields(body,"operationKey","expectedRevision","reason");
                if(action.equals("restore"))records.checkSpan(owner,id,s.effectiveStart(),s.effectiveEnd());
                records.db.update("update study_learning_session set deleted=? where id=? and owner_id=?",action.equals("delete"),id,owner);
            }
            return;
        }
        if(s.ended()!=null)throw conflict();
        switch(action){
            case "pause","resume" -> {
                fields(body,"operationKey","expectedRevision");
                boolean pause=action.equals("pause");
                if(pause!=s.status().equals("ACTIVE"))throw conflict();
                if(pause)records.db.update("insert into study_learning_pause values (?,?,?,?,null)",owner,id,s.revision()+1,now);
                else endPause(owner,id,now);
                records.db.update("update study_learning_session set status=? where id=? and owner_id=?",pause?"PAUSED":"ACTIVE",id,owner);
            }
            case "checkpoints" -> {
                fields(body,"operationKey","expectedRevision","summary","lastQuestion");
                var cp=JSON.createObjectNode().put("revision",s.revision()+1).put("at",iso(now));
                cp.set("summary",summary(body.path("summary")));
                if(body.hasNonNull("lastQuestion"))cp.put("lastQuestion",string(body,"lastQuestion",2000));
                records.db.update("insert into study_learning_checkpoint values (?,?,?,?,?::jsonb)",owner,id,s.revision()+1,now,cp.toString());
            }
            case "complete","finish","cancel" -> {
                boolean finish=action.equals("finish"), complete=!action.equals("cancel");
                if(finish)fields(body,"operationKey","expectedRevision","summary","logText","indexLearningContext","indexCheckpoint","indexDecisions","indexNarrative");
                else if(complete) fields(body,"operationKey","expectedRevision","summary","indexLearningContext","indexCheckpoint","indexDecisions","indexNarrative");
                else fields(body,"operationKey","expectedRevision","reason");
                if(complete) LearningContextOutbox.validateSelection(body);
                if(!complete)string(body,"reason",500);
                if(complete)complete(owner,s,body,key,now,delegated,finish);
                endPause(owner,id,now);
                records.db.update("update study_learning_session set status=?,ended=?,effective_end=? where id=? and owner_id=?",
                    complete?"COMPLETED":"CANCELLED",now,now,id,owner);
                records.db.update("update study_learning_binding set token_hash=null,challenge_hash=null,lease_until=null where session_id=? and owner_id=?",id,owner);
            }
            default -> throw invalid();
        }
    }
    private void complete(UUID owner,Session s,JsonNode body,UUID key,long now,boolean delegated,boolean finish) {
        var sum=summary(body.path("summary"));
        String logText=finish?string(body,"logText",8000):null;
        if(s.chatTimer() && now-s.started()>LearningTime.MAX_TIMER_SECONDS)
            throw new StudyException(409,"CHAT_TIMER_STALE","시작 후 8시간이 지났습니다. 실제 학습 구간을 확인하세요.");
        if(s.chatTimer() || finish)records.checkSpan(owner,s.id(),s.started(),now);
        var measured=records.time(owner,s,now);
        var days=s.chatTimer()?records.timerDays(owner,s,now):measured.measuredDays();
        if((s.chatTimer() || finish) && days.isEmpty())
            throw new StudyException(409,"NO_EFFECTIVE_TIME","저장할 유효 학습 시간이 없습니다.");
        ObjectNode snapshot=breakdown(measured).put("receiptId",key.toString()).put("completedAt",iso(now))
            .put("timeMode",s.timeMode());
        snapshot.set("summary",sum);
        records.db.update("update study_learning_session set summary=?::jsonb,original=?::jsonb,provenance=? where id=? and owner_id=?",
            sum.toString(),snapshot.toString(),delegated?"AI_GENERATED":"USER_EDITED",s.id(),owner);
        records.writeDays(owner,s.id(),days,now);
        if(finish){
            UUID post=log.createStudyPost(logText,Instant.ofEpochSecond(now)).orElseThrow(()->new StudyException(
                409,"STUDY_LOG_PROFILE_REQUIRED","유효한 STUDY LOG 진입 프로필을 설정하세요."));
            snapshot.put("logPostId",post.toString());
            records.db.update("update study_learning_session set original=?::jsonb where owner_id=? and id=?",
                snapshot.toString(),owner,s.id());
        }
    }
    private void endPause(UUID owner,UUID id,long now){
        records.db.update("update study_learning_pause set ended=? where owner_id=? and session_id=? and ended is null",now,owner,id);
    }
}
