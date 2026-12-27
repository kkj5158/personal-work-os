package com.kafka.backend.study;

import static com.kafka.backend.study.StudyValidation.JSON;
import static org.assertj.core.api.Assertions.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.log.LogService;
import com.kafka.backend.orbit.OrbitMoneyProofFilter;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@EnabledIfEnvironmentVariable(named="STUDY_TEST_DB",matches="jdbc:postgresql://127\\.0\\.0\\.1:554(?:(?:49|52)/postgres|83/tk_pos_study_regression)")
@SpringBootTest(classes=LearningConversationPostgresTest.Config.class,properties={"spring.flyway.enabled=false","spring.jpa.hibernate.ddl-auto=none","spring.datasource.hikari.maximum-pool-size=4"})
class LearningConversationPostgresTest {
    static final long T=Instant.parse("2026-10-31T14:59:40Z").getEpochSecond();
    static final AtomicLong time=new AtomicLong();
    static final UUID OWNER=UUID.randomUUID(),OTHER=UUID.randomUUID();
    static final ThreadLocal<UUID> user=ThreadLocal.withInitial(()->OWNER);
    @Configuration @EnableAutoConfiguration @Import({LearningRecords.class,LearningQueries.class,LearningActivity.class})
    @ComponentScan(basePackageClasses=LogService.class,useDefaultFilters=false,includeFilters=
        @ComponentScan.Filter(type=FilterType.REGEX,pattern="com[.]kafka[.]backend[.]log[.]Log(Service|Storage)"))
    static class Config {
        @Bean CurrentUserProvider currentUser(){return user::get;}
        @Bean LearningCommands commands(LearningRecords r,LogService log){
            return new LearningCommands(r,user::get,log,new Clock(){
                public ZoneId getZone(){return ZoneOffset.UTC;}
                public Clock withZone(ZoneId zone){return this;}
                public Instant instant(){return Instant.ofEpochSecond(time.get());}
            });
        }
    }
    @DynamicPropertySource static void props(DynamicPropertyRegistry p){
        p.add("spring.datasource.url",()->System.getenv("STUDY_TEST_DB")+"?currentSchema=learning_test,public");
        p.add("spring.datasource.username",()->System.getenv().getOrDefault("STUDY_TEST_USER","study_test"));p.add("spring.datasource.password",()->System.getenv().getOrDefault("STUDY_TEST_PASSWORD",""));
    }
    @Autowired LearningCommands commands;
    @Autowired LearningQueries read;
    @Autowired LearningActivity activity;
    @Autowired JdbcTemplate db;
    @Autowired LogService log;

    @BeforeAll static void createLogSchema(@Autowired JdbcTemplate db)throws Exception{
        // The configured database is an owned loopback fixture, as required by the test guard.
        db.execute("""
            create schema if not exists auth;
            create table if not exists auth.users(id uuid primary key);
            create table if not exists public.journal_media(id uuid primary key,diet_owner_id uuid,mime_type text,data bytea);
            """);
        if(Boolean.TRUE.equals(db.queryForObject("select to_regclass('public.log_entry_profiles') is not null",Boolean.class)))
            return;
        for(String migration:List.of("V108__log_v4","V114__log_multi_image_attachments","V137__diet_presentation",
                "V139__diet_log_namespace","V140__diet_threads","V141__shared_pos_profiles","V144__log_thread_continuations",
                "V145__log_shared_journal_cutover","V146__log_thread_composition_and_profile_order","V146_1__log_entry_profiles")){
            db.execute(Files.readString(Path.of("src/main/resources/db/migration",migration+".sql")));
        }
    }
    @BeforeEach void setup()throws Exception{
        user.remove();time.set(T);
        db.execute("drop schema if exists learning_test cascade");db.execute("create schema learning_test");
        db.update("insert into auth.users values(?),(?) on conflict do nothing",OWNER,OTHER);
        db.execute(Files.readString(Path.of("src/main/resources/db/migration/V135__study_conversation_log.sql")));
        db.execute(Files.readString(Path.of("src/main/resources/db/migration/V159__study_chat_timer.sql")));
    }
    ObjectNode op(){return JSON.createObjectNode().put("operationKey",UUID.randomUUID().toString());}
    ObjectNode cmd(int rev){return op().put("expectedRevision",rev);}
    UUID start(){return UUID.fromString(commands.execute("start",null,op(),true).path("sessionId").asString());}
    ObjectNode summary(){
        var s=JSON.createObjectNode().put("title","합성 학습").put("summary","테스트").put("summaryCoverage","PARTIAL_CONTEXT");
        for(String k:List.of("topics","keyTakeaways","userInsights","openQuestions"))s.putArray(k);return s;
    }
    ObjectNode finish(int rev){return cmd(rev).set("summary",summary());}
    @Test void hostedConsentUsesExactOwnerAndRevisionWithoutMutatingLearningRecords() throws Exception {
        db.execute(Files.readString(Path.of("src/main/resources/db/migration/V161__study_index_consent.sql")));
        UUID session=start();
        time.addAndGet(60);
        var completed=commands.execute("complete",session,finish(1),false);
        long version=completed.path("revision").asLong();
        var approval=new StudyIndexConsentController(user::get,new LearningRecords(db),OWNER);
        var feed=new HostedStudyIndexExport(db,OWNER,OTHER,"e".repeat(48),"m".repeat(48));
        var extract=new org.springframework.mock.web.MockHttpServletRequest();
        extract.addHeader("Authorization","Bearer "+"e".repeat(48));
        extract.addHeader("X-Study-Device",OTHER.toString());
        var stamp=new org.springframework.mock.web.MockHttpServletRequest();
        stamp.addHeader("Authorization","Bearer "+"m".repeat(48));
        stamp.addHeader("X-Study-Device",OTHER.toString());
        var request=JSON.createObjectNode().put("expectedRevision",version).put("approved",true);
        assertThat(feed.export(extract,null).getBody().path("events").isEmpty()).isTrue();
        assertThat(feed.export(stamp,null).getStatusCode().value()).isEqualTo(403);
        user.set(OTHER);
        assertThatThrownBy(()->approval.decide(session,request)).isInstanceOf(StudyException.class);
        user.set(OWNER);
        var initial=feed.stamp(stamp).getBody();
        assertThatThrownBy(()->approval.decide(session,request.deepCopy().put("expectedRevision",version+1)))
            .isInstanceOf(StudyException.class);
        var yes=approval.decide(session,request).getBody();
        assertThat(approval.decide(session,request).getBody()).isEqualTo(yes);
        assertThat(feed.stamp(stamp).getBody()).isNotEqualTo(initial);
        var exported=feed.export(extract,null).getBody().path("events").get(0);
        assertThat(exported.path("evidence").size()).isEqualTo(1);
        assertThat(exported.path("revision").asLong()).isEqualTo(version);
        assertThat(exported.has("original")).isFalse();
        var no=approval.decide(session,request.deepCopy().put("approved",false)).getBody();
        var withdrawn=feed.export(extract,null).getBody().path("events").get(0);
        assertThat(no.path("consentRevision").asLong()).isEqualTo(2);
        assertThat(withdrawn.path("deleted").asBoolean()).isTrue();
        assertThat(withdrawn.has("evidence")).isFalse();
        assertThat(withdrawn.path("sequence").asLong()).isGreaterThan(exported.path("sequence").asLong());
        assertThat(read.detail(session).path("revision").asLong()).isEqualTo(version);
        assertThat(read.detail(session).path("summary")).isEqualTo(completed.path("summary"));
        assertThatThrownBy(()->approval.decide(session,request)).isInstanceOf(StudyException.class);
    }
    final String secret="1".repeat(64);
    String challenge(UUID id,String token){return activity.challenge(id,JSON.createObjectNode().put("deviceHash",OrbitMoneyProofFilter.digest(token))).path("challenge").asString();}
    JsonNode bind(String challenge,String token){return activity.bind(token,JSON.createObjectNode().put("challenge",challenge));}
    ObjectNode batch(long generation,long sequence,long left,long right,String state){
        var b=JSON.createObjectNode().put("generation",generation).put("batchId",UUID.randomUUID().toString());
        b.putArray("events").addObject().put("sequence",sequence).put("start",left).put("end",right).put("state",state);return b;
    }
    @Test void concurrentFirstStartReplayAndCompetingFinish()throws Exception{
        var key=op();var jobs=new ArrayList<Callable<JsonNode>>();
        for(int i=0;i<8;i++){var body=i%2==0?key:op();jobs.add(()->commands.execute("start",null,body,true));}
        try(var pool=Executors.newFixedThreadPool(4)){
            var futures=pool.invokeAll(jobs);var id=UUID.fromString(futures.getFirst().get().path("sessionId").asString());
            for(var f:futures)assertThat(f.get().path("sessionId").asString()).isEqualTo(id.toString());
            var done=finish(1);var same=pool.invokeAll(List.<Callable<JsonNode>>of(()->commands.execute("complete",id,done,true),()->commands.execute("complete",id,done,true)));
            assertThat(same.getFirst().get()).isEqualTo(same.getLast().get());
            assertThat(commands.execute("start",null,key,true).path("status").asString()).isEqualTo("ACTIVE");
            assertThatThrownBy(()->commands.execute("start",null,key.put("title","다름"),true)).isInstanceOf(StudyException.class);
            assertThatThrownBy(()->commands.execute("pause",id,cmd(1),true)).isInstanceOf(StudyException.class);
            assertThat(read.detail(id).path("original").path("elapsedSeconds").asInt()).isZero();
        }
    }
    @Test void measuredMidnightManualPauseCheckpointAndFreeze(){
        UUID id=start();var code=challenge(id,secret);
        assertThatThrownBy(()->bind(code,"2".repeat(64))).isInstanceOf(StudyException.class);
        bind(code,secret);assertThatThrownBy(()->bind(code,secret)).isInstanceOf(StudyException.class);
        time.set(T+15);commands.execute("pause",id,cmd(1),true);
        time.set(T+25);commands.execute("resume",id,cmd(2),true);
        time.set(T+40);var b=batch(1,1,T,T+40,"STUDYING");activity.ingest(secret,b,false);activity.ingest(secret,b,false);
        commands.execute("checkpoints",id,cmd(3).set("summary",summary()),true);
        assertThat(read.context(3,"").at("/current/checkpoint/summary/title").asString()).isEqualTo("합성 학습");
        time.set(T+50);var done=commands.execute("complete",id,finish(4),true);
        assertThat(done.at("/original/measuredSeconds").asInt()).isEqualTo(30);
        assertThat(done.at("/original/manualPausedSeconds").asInt()).isEqualTo(10);
        assertThat(done.at("/original/unobservedSeconds").asInt()).isEqualTo(10);
        assertThat(done.path("allocations").size()).isEqualTo(2);
        assertThat(read.statistics(LocalDate.parse("2026-11-01"),LocalDate.parse("2026-11-02")).path("totalSeconds").asInt()).isEqualTo(15);
        assertThatThrownBy(()->activity.ingest(secret,b,false)).isInstanceOf(StudyException.class);
        user.set(OTHER);assertThatThrownBy(()->read.detail(id)).isInstanceOf(StudyException.class);
        assertThat(read.current().path("session").isNull()).isTrue();
    }
    @Test void gapsSequenceFencingClockAndExpiry(){
        UUID id=start();bind(challenge(id,secret),secret);time.set(T+20);
        assertThatThrownBy(()->activity.ingest(secret,batch(1,2,T,T+10,"AWAY"),false)).isInstanceOf(StudyException.class);
        assertThatThrownBy(()->activity.ingest(secret,batch(1,1,T,T+21,"IDLE"),false)).isInstanceOf(StudyException.class);
        activity.ingest(secret,batch(1,1,T+10,T+20,"IDLE"),false);
        assertThatThrownBy(()->activity.ingest(secret,batch(1,1,T+10,T+20,"AWAY"),false)).isInstanceOf(StudyException.class);
        String newToken="2".repeat(64);bind(challenge(id,newToken),newToken);
        assertThatThrownBy(()->activity.ingest(secret,batch(1,2,T+20,T+25,"AWAY"),false)).isInstanceOf(StudyException.class);
        time.set(T+150);assertThatThrownBy(()->activity.ingest(newToken,batch(2,1,T+20,T+30,"AWAY"),false)).isInstanceOf(StudyException.class);
        var done=commands.execute("complete",id,finish(1),true);
        assertThat(done.at("/original/idleSeconds").asInt()).isEqualTo(10);
        assertThat(done.at("/original/unobservedSeconds").asInt()).isEqualTo(140);
    }
    @Test void topicsAreOptInOwnerScopedAndPageSlicesMatchStatistics(){
        var from=LocalDate.parse("2025-12-31");
        var next=from.plusDays(1);
        var to=next.plusDays(1);
        var night=manual("2025-12-31T14:59:30Z","2025-12-31T15:00:30Z","A",from,30,next,30);
        var morning=manual("2025-12-31T16:00:00Z","2025-12-31T16:01:00Z","B",next,60,null,0);
        start();
        user.set(OTHER);
        manual("2025-12-31T17:00:00Z","2025-12-31T17:01:00Z","PRIVATE",next,60,null,0);
        user.set(OWNER);
        var legacy=read.list(next,to,"",20,false,false);
        assertThat(legacy.at("/items/0/topics").isMissingNode()).isTrue();
        assertThat(legacy.path("items").size()).isEqualTo(2);
        var first=read.list(next,to,"",1,false,true);
        assertThat(first.at("/items/0/sessionId").asString()).isEqualTo(morning);
        assertThat(first.at("/items/0/topics/0").asString()).isEqualTo("B");
        assertThat(first.at("/items/0/sliceSeconds").asLong()).isEqualTo(60);
        var last=read.list(next,to,first.path("nextCursor").asString(),1,false,true);
        assertThat(last.at("/items/0/sessionId").asString()).isEqualTo(night);
        assertThat(last.at("/items/0/topics/0").asString()).isEqualTo("A");
        assertThat(last.at("/items/0/sliceSeconds").asLong()).isEqualTo(30);
        assertThat(last.has("nextCursor")).isFalse();
        assertThat(read.statistics(from,to).at("/daily/0/effectiveSeconds").asLong()).isEqualTo(30);
        assertThat(read.statistics(from,to).at("/daily/1/effectiveSeconds").asLong()).isEqualTo(90);
        commands.execute("delete",UUID.fromString(morning),cmd(1).put("reason","삭제"),false);
        assertThat(read.statistics(next,to).path("totalSeconds").asLong()).isEqualTo(30);
        assertThat(read.list(next,to,"",20,false,true).path("items").size()).isEqualTo(1);
        commands.execute("restore",UUID.fromString(morning),cmd(2).put("reason","복원"),false);
        assertThat(read.statistics(next,to).path("totalSeconds").asLong()).isEqualTo(90);
        user.set(OTHER);
        assertThatThrownBy(()->read.detail(UUID.fromString(morning))).isInstanceOf(StudyException.class);
    }

    private String manual(String start,String end,String topic,LocalDate day,long seconds,LocalDate next,long nextSeconds){
        var request=op().put("reason","합성 기록").put("effectiveStart",start).put("effectiveEnd",end);
        var summary=summary();
        summary.withArray("topics").add(topic);
        request.set("summary",summary);
        var dates=request.putArray("allocations");
        dates.addObject().put("date",day.toString()).put("effectiveSeconds",seconds);
        if(next!=null)dates.addObject().put("date",next.toString()).put("effectiveSeconds",nextSeconds);
        return commands.execute("manual",null,request,false).path("sessionId").asString();
    }

    @Test void correctionsPreserveOriginalAndRejectOverlapOnRestore(){
        UUID id=start();time.set(T+40);var done=commands.execute("complete",id,finish(1),true);
        var correction=cmd(2).put("reason","확인된 날짜별 정정");
        correction.putArray("allocations").addObject().put("date","2026-10-31").put("effectiveSeconds",18);
        commands.execute("update",id,correction,false);
        assertThat(read.detail(id).path("original")).isEqualTo(done.path("original"));
        commands.execute("delete",id,cmd(3).put("reason","합성 삭제"),false);
        var manual=op().put("reason","합성 입력").put("effectiveStart",LearningRecords.iso(T)).put("effectiveEnd",LearningRecords.iso(T+40));
        manual.set("summary",summary());manual.set("allocations",correction.get("allocations"));
        var other=commands.execute("manual",null,manual,false);
        assertThatThrownBy(()->commands.execute("restore",id,cmd(4).put("reason","복원"),false)).isInstanceOf(StudyException.class);
        commands.execute("delete",UUID.fromString(other.path("sessionId").asString()),cmd(1).put("reason","합성 삭제"),false);
        commands.execute("restore",id,cmd(4).put("reason","복원"),false);
        var day=LocalDate.parse("2026-10-31");assertThat(read.list(day,day.plusDays(1),"",20,false,false).at("/items/0/sliceSeconds").asInt()).isEqualTo(18);
    }

    ObjectNode startTimer(){return op().put("timeMode","CHAT_TIMER").put("title","Synthetic topic");}
    UUID timer(){return UUID.fromString(commands.execute("start",null,startTimer(),true).path("sessionId").asString());}
    ObjectNode finishWithLog(int rev){
        var body=finish(rev).put("logText","Synthetic LOG");
        ((ObjectNode)body.path("summary")).put("nextStudyPoint","Synthetic next step");
        return body;
    }
    UUID profile(String handle){
        UUID id=UUID.randomUUID();
        log.createProfile(Map.of("id",id,"name",handle,"handle",handle));
        return id;
    }
    UUID syntheticOwner(){
        UUID owner=UUID.randomUUID();
        db.update("insert into auth.users values (?)",owner);
        user.set(owner);
        return owner;
    }
    void selectStudy(UUID profile,long revision){
        log.updateEntryProfiles(Map.of("revision",revision,"changes",Map.of("STUDY",profile)));
    }
    void assertCode(Runnable action,String code){
        assertThatThrownBy(action::run).isInstanceOfSatisfying(StudyException.class,e->assertThat(e.code).isEqualTo(code));
    }
    int rows(String table,UUID owner){
        return db.queryForObject("select count(*) from "+table+" where owner_id=?",Integer.class,owner);
    }

    @Test void oldOpenIsPreservedUntilExplicitChoiceAndOverlapIsClear(){
        time.set(T-32*86400);
        var original=commands.execute("start",null,op().put("title","Different older topic"),true);
        UUID old=UUID.fromString(original.path("sessionId").asString());
        time.set(T);
        var attempt=startTimer();
        var recovered=commands.execute("start",null,attempt,true);
        assertThat(recovered.path("startDisposition").asString()).isEqualTo("EXISTING_OPEN");
        assertThat(recovered.path("startedAt")).isEqualTo(original.path("startedAt"));
        assertThat(recovered.path("timeMode").asString()).isEqualTo("OBSERVATION");
        assertThat(recovered.at("/provisional/measuredSeconds").asLong()).isZero();
        assertThat(recovered.path("bindingState").asString()).isEqualTo("UNBOUND");
        var request=op().put("reason","synthetic").put("effectiveStart",LearningRecords.iso(T-10)).put("effectiveEnd",LearningRecords.iso(T));
        request.set("summary",summary());
        request.putArray("allocations").addObject().put("date","2026-10-31").put("effectiveSeconds",10);
        assertCode(()->commands.execute("manual",null,request,true),"OVERLAP");
        assertThat(read.detail(old).path("revision").asLong()).isEqualTo(1);
        commands.execute("cancel",old,cmd(1).put("reason","Explicit synthetic choice"),true);
        var fresh=commands.execute("start",null,startTimer(),true);
        assertThat(fresh.path("sessionId")).isNotEqualTo(original.path("sessionId"));
        assertThat(fresh.path("startedAt").asString()).isEqualTo(LearningRecords.iso(T));
        assertThat(fresh.path("startDisposition").asString()).isEqualTo("CREATED");
        assertThat(commands.execute("start",null,attempt,true)).isEqualTo(recovered);
    }

    @Test void timerUsesPausedUnionWithoutCreatingObservationAndOldCompleteStaysLedgerOnly(){
        time.set(Instant.parse("2026-12-25T13:57:00Z").getEpochSecond());
        long start=time.get();
        var key=startTimer();
        var opened=commands.execute("start",null,key,true);
        var id=UUID.fromString(opened.path("sessionId").asString());
        assertCode(()->challenge(id,secret),"REVISION_CONFLICT");
        time.set(start+120);commands.execute("pause",id,cmd(1),true);
        time.set(start+210);commands.execute("resume",id,cmd(2),true);
        time.set(start+420);
        assertThat(commands.execute("start",null,key,true)).isEqualTo(opened);
        var receipt=commands.execute("complete",id,finish(3),true);
        assertThat(receipt.path("effectiveSeconds").asInt()).isEqualTo(330);
        assertThat(receipt.path("timeMode").asString()).isEqualTo("CHAT_TIMER");
        assertThat(receipt.at("/original/measuredSeconds").asInt()).isZero();
        assertThat(receipt.at("/original/manualPausedSeconds").asInt()).isEqualTo(90);
        assertThat(receipt.has("logPostId")).isFalse();
        assertThat(rows("study_learning_observation",OWNER)).isZero();
        assertThat(rows("public.log_posts",OWNER)).isZero();
    }

    @Test void integratedFinishSplitsMidnightPreservesProfilesAndRecoversLostResponse()throws Exception{
        var owner=syntheticOwner();
        UUID active=profile("active"), study=profile("study");
        selectStudy(study,0);
        db.update("update public.log_drafts set text='preserved draft' where owner_id=? and profile_id=?",owner,study);
        long start=Instant.parse("2026-10-31T14:58:00Z").getEpochSecond();
        time.set(start);
        UUID id=timer();
        time.set(start+60);commands.execute("pause",id,cmd(1),true);
        time.set(start+180);commands.execute("resume",id,cmd(2),true);
        time.set(start+300);
        assertCode(()->commands.execute("finish",id,finishWithLog(2),true),"REVISION_CONFLICT");
        var body=finishWithLog(3);
        try(var executor=Executors.newSingleThreadExecutor()) {
            var concurrent=executor.submit(()->{
                user.set(owner);
                try {return commands.execute("finish",id,finishWithLog(3),true);}
                finally {user.remove();}
            });
            JsonNode first;
            try {
                first=commands.execute("finish",id,body,true);
                assertThatThrownBy(concurrent::get).hasCauseInstanceOf(StudyException.class);
            } catch(StudyException e) {
                assertThat(e.code).isEqualTo("REVISION_CONFLICT");
                first=concurrent.get();
            }
            var key=UUID.fromString(first.path("operationKey").asString());
            assertThat(read.receipt(key)).isEqualTo(first);
            assertThat(read.detail(id).path("logPostId")).isEqualTo(first.path("logPostId"));
            assertThat(first.path("nextStudyPoint").asString()).isEqualTo("Synthetic next step");
            assertThat(first.path("effectiveSeconds").asInt()).isEqualTo(180);
            assertThat(first.at("/allocations/0/effectiveSeconds").asInt()).isEqualTo(60);
            assertThat(first.at("/allocations/1/effectiveSeconds").asInt()).isEqualTo(120);
            assertThat(read.statistics(LocalDate.parse("2026-10-31"),LocalDate.parse("2026-11-02"))
                .path("totalSeconds").asInt()).isEqualTo(180);
            var same=finishWithLog(3).put("operationKey",key.toString());
            assertThat(commands.execute("finish",id,same,true)).isEqualTo(first);
            assertCode(()->commands.execute("finish",id,same.put("logText","Different"),true),"REVISION_CONFLICT");
            assertThat(first.path("logPostId").asString()).isEqualTo(db.queryForObject(
                "select id::text from public.log_posts where owner_id=? and profile_id=? and text='Synthetic LOG'",String.class,owner,study));
            assertThat(read.context(1,"").at("/recent/0/summary/summaryCoverage").asString()).isEqualTo("PARTIAL_CONTEXT");
            assertThat(read.context(1,"").at("/recent/0/summary/nextStudyPoint").asString()).isEqualTo("Synthetic next step");
        }
        assertThat(rows("public.log_posts",owner)).isEqualTo(1);
        assertThat(rows("study_learning_session",owner)).isEqualTo(1);
        assertThat(db.queryForObject("select active_profile_id from public.log_workspaces where owner_id=?",UUID.class,owner)).isEqualTo(active);
        assertThat(db.queryForObject("select text from public.log_drafts where owner_id=? and profile_id=?",String.class,owner,study)).isEqualTo("preserved draft");
    }


    @Test void approvedContextOutboxSurvivesFinishReplayAndIndexFailures() throws Exception {
        var local = new org.springframework.mock.env.MockEnvironment();
        local.setActiveProfiles("dev");
        var outbox = new LearningContextOutbox(db, true, local,
            "jdbc:postgresql://127.0.0.1:55483/tk_pos_study_dev", "127.0.0.1");
        db.execute(Files.readString(Path.of(
            "src/main/resources/db/study-context/V2026122701__learning_context_outbox.sql")));
        commands.setContextOutbox(outbox);
        try {
            UUID owner = syntheticOwner();
            UUID study = profile("study");
            selectStudy(study, 0);
            UUID session = timer();
            time.addAndGet(60);
            var approved = finishWithLog(1).put("indexLearningContext", true);
            approved.putArray("indexDecisions").addObject().put("key", "decision-owner")
                .put("text", "Write the concept in one's own words.");
            JsonNode receipt = commands.execute("finish", session, approved, true);
            String pending = db.queryForObject(
                "select selected::text from study_learning_context_outbox where owner_id=?",
                String.class, owner);
            assertThat(pending).contains("decision-owner").doesNotContain("Synthetic LOG");
            // Index delivery is independent and no index acknowledgment is required to replay a receipt.
            assertThat(commands.execute("finish", session, approved, true)).isEqualTo(receipt);
            assertThat(rows("study_learning_context_outbox", owner)).isEqualTo(1);
            assertThat(rows("study_learning_operation", owner)).isEqualTo(2);
            assertThat(rows("study_learning_session", owner)).isEqualTo(1);
            assertThat(rows("public.log_posts", owner)).isEqualTo(1);
            assertThat(db.queryForObject(
                "select selected::text from study_learning_context_outbox where owner_id=?",
                String.class, owner)).isEqualTo(pending);
        } finally {
            commands.setContextOutbox(null);
        }
    }

    @Test void timerRejectsInstantAndStaleAndStopsAccountingDuringPause(){
        UUID id=timer();
        assertCode(()->commands.execute("complete",id,finish(1),true),"NO_EFFECTIVE_TIME");
        time.set(T+1);commands.execute("pause",id,cmd(1),true);
        time.set(T+121);
        assertThat(commands.execute("complete",id,finish(2),true).path("effectiveSeconds").asInt()).isEqualTo(1);
        UUID stale=timer();
        time.addAndGet(LearningTime.MAX_TIMER_SECONDS+1);
        assertCode(()->commands.execute("finish",stale,finishWithLog(1),true),"CHAT_TIMER_STALE");
        assertThat(read.current().at("/session/chatTimer/stale").asBoolean()).isTrue();
        assertThat(read.detail(stale).path("status").asString()).isEqualTo("ACTIVE");
    }

    @Test void profileAndReceiptFailuresRollbackTheWholeFinish() {
        var owner=syntheticOwner();
        var fallback=profile("fallback");
        UUID chosen=profile("chosen");
        UUID id=timer();
        time.set(T+60);
        var request=finishWithLog(1);
        assertCode(()->commands.execute("finish",id,request,false),"FORBIDDEN");
        assertCode(()->commands.execute("finish",id,request.deepCopy().put("profileId",fallback.toString()),true),"INVALID_STUDY_DATA");
        user.set(OTHER);
        assertCode(()->commands.execute("finish",id,request,true),"NOT_FOUND");
        user.set(owner);
        assertCode(()->commands.execute("finish",id,request,true),"STUDY_LOG_PROFILE_REQUIRED");
        selectStudy(chosen,0);
        db.update("update public.log_profiles set deleted_at=now() where id=? and owner_id=?",chosen,owner);
        assertCode(()->commands.execute("finish",id,request,true),"STUDY_LOG_PROFILE_REQUIRED");
        assertNoFinish(owner,id);
        UUID replacement=profile("replacement");
        selectStudy(replacement,2);
        db.execute("alter table study_learning_operation add constraint reject_finish check (action<>'finish')");
        assertThatThrownBy(()->commands.execute("finish",id,request,true))
            .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertNoFinish(owner,id);
        db.execute("alter table study_learning_operation drop constraint reject_finish");
        var receipt=commands.execute("finish",id,request,true);
        assertThat(receipt.path("effectiveSeconds").asInt()).isEqualTo(60);
        assertThat(rows("public.log_posts",owner)).isEqualTo(1);
        assertThat(db.queryForObject("select profile_id from public.log_posts where owner_id=?",UUID.class,owner))
            .isEqualTo(replacement);
    }

    private void assertNoFinish(UUID owner,UUID id){
        assertThat(read.detail(id).path("status").asString()).isEqualTo("ACTIVE");
        assertThat(read.detail(id).path("revision").asInt()).isEqualTo(1);
        assertThat(rows("study_learning_day",owner)).isZero();
        assertThat(rows("public.log_posts",owner)).isZero();
        assertThat(rows("study_learning_operation",owner)).isEqualTo(1);
    }
}
