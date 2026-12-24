package com.kafka.backend.workflow.attention;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import static com.kafka.backend.workflow.attention.AttentionTypes.*;

/** Invoked inside the owner's queue transaction. Sources report observations only. */
final class AttentionGoals {
    private final AttentionService queue;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final UUID user;

    AttentionGoals(AttentionService queue, JdbcTemplate db, ObjectMapper json) {
        this.queue=queue;
        this.db=db;
        this.json=json;
        this.user=queue.owner();
    }

    record Change(String name,String state,String proof) {}
    record Event(String phase,String fact,List<Change> changes,String reference,String url,
                 List<String> performed,List<String> evidence,List<String> remaining) {}
    record Log(UUID id,String origin,Instant occurred,Instant received,Event event) {}
    record Step(String name,String state,String proof,String by) {}
    record Link(String kind,String reference,String url) {}
    record Command(UUID operationId,long expectedRevision,String action,String name,String state,
                   String group,UUID beforeId,Long queueRevision) {}

    private static final Pattern SENSITIVE=Pattern.compile(
        "(?i)bearer\\s|password|secret|api[ _-]?key|token\\s*[:=]|private key|cookie|sk-[\\w-]+|[\\w.]+@|://|비밀번호|계좌번호|주민등록|(?:\\d[ .-]?){9}|[\\p{Cntrl}]");
    static String safe(String value,int max) {
        if(value==null || value.isBlank() || value.length()>max || SENSITIVE.matcher(value).find())
            throw new AttentionException(400,"UNSAFE_GOAL_FIELD");
        return value.strip();
    }
    static String key(String name) {return name.replaceAll("[\\s·._-]+","").toLowerCase(Locale.ROOT);}
    static Integer percent(int done,int total) {return total==0?null:(int)Math.round(100.0*done/total);}

    static final class View {
        public String phase;
        public String latest;
        public Instant received;
        public Long rank;
        public boolean deleted;
        public int done,total,activityCount;
        public Integer progress;
        public final List<Step> steps=new ArrayList<>();
        public final List<Link> links=new ArrayList<>();
        public final List<Log> history=new ArrayList<>();
        public final List<String> conflicts=new ArrayList<>();
        public final Map<String,String> report=new LinkedHashMap<>();
        private final Map<String,Step> index=new LinkedHashMap<>();
        void apply(Log log) {
            Event e=log.event();
            if("SOURCE".equals(e.phase())){
                links.removeIf(link->"CHATGPT".equals(link.kind())&&link.url()==null);
                var link=new Link(log.origin(),e.reference(),e.url());
                if(!links.contains(link))links.add(link);
                return;
            }
            boolean human="USER".equals(log.origin());
            if(!human) {
                phase=e.phase();
                var link=new Link(log.origin(),e.reference(),e.url());
                if(!links.contains(link) && !(e.url()==null && "CHATGPT".equals(log.origin()) &&
                        links.stream().anyMatch(l->"CHATGPT".equals(l.kind())&&l.url()!=null))) links.add(link);
                if("START".equals(phase))report.putIfAbsent("요청",e.fact());
                if(!e.performed().isEmpty())report.put("수행",String.join(" · ",e.performed()));
                if(Set.of("RESULT","FAILED","BLOCKED").contains(phase))report.put("결과",e.fact());
                if(!e.evidence().isEmpty())report.put("보고된 근거",String.join(" · ",e.evidence()));
                if(!e.remaining().isEmpty())report.put("다음 행동",String.join(" · ",e.remaining()));
                else if(Set.of("RESUMED","RESULT","START").contains(phase))report.remove("다음 행동");
            }
            latest=e.fact();
            if(received==null || received.isBefore(log.received()))received=log.received();
            for(Change c:e.changes()){
                var k=key(c.name());
                var old=index.get(k);
                if(old!=null && !human && "USER".equals(old.by())){
                    if(!old.state().equals(c.state())&&!conflicts.contains(c.name()))conflicts.add(c.name());
                    continue;
                }
                if(human)conflicts.remove(c.name());
                index.put(k,new Step(c.name(),c.state(),c.proof(),log.origin()));
            }
            activityCount++;
            history.addFirst(log);
            if(history.size()>40)history.removeLast();
        }
        void finish(){
            steps.addAll(index.values());
            for(var s:steps)if(!Set.of("CANCELLED","EXCLUDED").contains(s.state())){
                total++;
                if("DONE".equals(s.state()) && s.proof()!=null && !s.proof().isBlank())done++;
            }
            progress=percent(done,total);
        }
    }

    Map<UUID,View> views(List<Item> items) {
        var result=new LinkedHashMap<UUID,View>();
        if(items.isEmpty())return result;
        var ids=items.stream().map(Item::id).toArray(UUID[]::new);
        db.query("select id,manual_rank,queue_deleted from attention_items where user_id=? and id=any(?)",
            r->{var v=new View();v.rank=r.getObject(2,Long.class);v.deleted=r.getBoolean(3);result.put(r.getObject(1,UUID.class),v);},
            user,ids);
        db.query("""
            select item_id,event_id,origin,occurred_at,received_at,payload::text from attention_goal_events
            where user_id=? and item_id=any(?) order by occurred_at,version,received_at,event_id
            """,r->{result.get(r.getObject(1,UUID.class)).apply(new Log(r.getObject(2,UUID.class),r.getString(3),
                r.getTimestamp(4).toInstant(),r.getTimestamp(5).toInstant(),json.readValue(r.getString(6),Event.class)));},user,ids);
        result.values().forEach(View::finish);
        return result;
    }

    private void record(UUID item,String origin,UUID eventId,String stream,int version,Instant time,Event e,String hash){
        safe(e.fact(),1200);
        for(var s:List.of(e.performed(),e.evidence(),e.remaining()))for(String line:s)safe(line,600);
        if(e.changes().size()>24)throw new AttentionException(400,"TOO_MANY_STEPS");
        for(Change c:e.changes()){
            if(key(safe(c.name(),160)).isEmpty() || !Set.of("OPEN","DONE","FAILED","EXCLUDED","CANCELLED").contains(c.state()))
                throw new AttentionException(400,"INVALID_STEP");
            if(c.proof()!=null || "DONE".equals(c.state()))safe(c.proof(),400);
        }
        db.update("""
            insert into attention_goal_events(user_id,item_id,origin,event_id,stream,version,occurred_at,payload,fingerprint)
            values(?,?,?,?,?,?,?,?::jsonb,?)
            """,user,item,origin,eventId,stream,version,Timestamp.from(time),json.writeValueAsString(e),hash);
        db.update("update attention_items set updated_at=clock_timestamp() where user_id=? and id=?",user,item);
        queue.bumpForOwner(user);
    }

    private UUID bound(String origin,String stream){
        return db.queryForList("select item_id from attention_goal_events where user_id=? and origin=? and stream=? limit 1",
            UUID.class,user,origin,stream).stream().findFirst().orElse(null);
    }

    UUID observe(String origin,UUID eventId,String stream,int version,Instant time,UUID target,
                 String title,UUID project,Event e,String hash){
        queue.lock();
        var prior=db.queryForList("""
            select item_id,fingerprint from attention_goal_events where user_id=? and origin=?
            and (event_id=? or (stream=? and version=?))
            """,user,origin,eventId,stream,version);
        if(!prior.isEmpty()){
            // Cross-transport duplicate only when the host supplied BOTH common identities.
            // No matching by title, by time window, or by an anonymous MCP reference.
            if(prior.size()==1 && "CHATGPT".equals(origin) && target==null && "START".equals(e.phase())
                    && e.reference()!=null && e.reference().matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
                String other=stream.equals(eventId.toString())?"browser:"+eventId:eventId.toString();
                if(Boolean.TRUE.equals(db.queryForObject("""
                    select exists(select 1 from attention_goal_events
                      where user_id=? and origin='CHATGPT' and event_id=?
                        and (stream=? or (? and stream like 'browser:%:'||event_id::text))
                        and payload->>'reference'=? and payload->>'phase'='START')
                    """,Boolean.class,user,eventId,other,stream.equals(eventId.toString()),e.reference())))return (UUID)prior.getFirst().get("item_id");
            }
            if(prior.size()!=1 || !hash.equals(prior.getFirst().get("fingerprint")))
                throw new AttentionException(409,"GOAL_REPLAY_MISMATCH");
            return (UUID)prior.getFirst().get("item_id");
        }
        if(db.queryForObject("select exists(select 1 from attention_cutovers where user_id=? and boundary>=?)",
            Boolean.class,user,Timestamp.from(time)))throw new AttentionException(409,"RETIRED_EVENT");
        UUID id=bound(origin,stream);
        if(id!=null && target!=null && !id.equals(target) && !"CODEX_DESKTOP".equals(origin))throw new AttentionException(409,"GOAL_CHANGED");
        if(id==null)id=target;
        if(id==null){
            if(project==null && title!=null && title.startsWith("[") && title.indexOf(']')>1){
                var matches=db.queryForList("select id from projects where user_id=? and name=? limit 2",
                    UUID.class,user,title.substring(1,title.indexOf(']')));
                if(matches.size()==1)project=matches.getFirst();
            }
            String generation="goal-"+UUID.randomUUID();
            var source=new Source(origin,e.reference(),e.url(),"MANUAL","START",generation,"ACK_ONLY",
                time,safe(e.fact(),1000),"LOCAL_EXTRACTIVE",safe(title,100));
            id=queue.create(new Create(UUID.randomUUID(),UUID.randomUUID(),title,project,"",null,source,null)).item().id();
        } else {
            var current=queue.itemForOwner(user,id);
            if(!current.source().generation().startsWith("goal-") || project!=null&&!project.equals(current.projectId()))
                throw new AttentionException(409,"INVALID_GOAL");
        }
        record(id,origin,eventId,stream,version,time,e,hash);
        return id;
    }

    record BrowserReport(UUID scopeId, BrowserEvent event) {}
    record BrowserEvent(UUID requestId, UUID goalId, String conversationId, Instant submittedAt,
                        String title, List<String> steps, String phase) {}

    Map<String,Object> browser(BrowserEvent in, UUID scope) {
        if(!db.queryForObject("select chat_goals from attention_queues where user_id=?",Boolean.class,user))
            throw new AttentionException(403,"GOAL_CONSENT_REQUIRED");
        if(in==null || in.requestId()==null || in.conversationId()==null ||
           !in.conversationId().matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}") ||
           in.submittedAt()==null || in.submittedAt().isAfter(Instant.now().plusSeconds(30)) ||
           in.submittedAt().isBefore(Instant.now().minusSeconds(86400)) ||
           in.phase()==null || !Set.of("START","PROGRESS","EXCLUDE","RESTORE","VERIFY","ATTACH").contains(in.phase()) ||
           ("START".equals(in.phase())!=(in.goalId()==null)) ||
           in.steps()==null || in.steps().isEmpty() || in.steps().size()>8)
            throw new AttentionException(400,"INVALID_BROWSER_GOAL");
        String title=safe(in.title(),96);
        String ref=in.conversationId();
        var steps=new LinkedHashMap<String,Change>();
        for(String name:in.steps()){
            String value=safe(name,80);
            if(key(value).isBlank())throw new AttentionException(400,"INVALID_STEP");
            steps.putIfAbsent(key(value),new Change(value,"OPEN",null));
        }
        String stream="browser:"+scope+":"+in.requestId();
        if("ATTACH".equals(in.phase())){
            // Accept only an explicit server-issued handoff marker on the same owner's
            // freshly issued, otherwise anonymous ChatGPT goal. Never use a title match.
            var target=queue.itemForOwner(user,in.goalId());
            if(!"CHATGPT".equals(target.source().kind()) || !"OPEN".equals(target.status())
                    || !target.source().generation().startsWith("goal-")
                    || target.source().reference()==null || !target.source().reference().startsWith("anon_")
                    || target.createdAt().isBefore(in.submittedAt().minusSeconds(10))
                    || target.createdAt().isAfter(in.submittedAt().plusSeconds(600))
                    || in.submittedAt().isBefore(Instant.now().minusSeconds(1200)))
                throw new AttentionException(409,"INVALID_HANDOFF");
            if(Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from attention_goal_events where user_id=? and item_id=? and origin='CHATGPT'
                    and payload->>'url' is not null and event_id<>?)
                """,Boolean.class,user,in.goalId(),in.requestId())))throw new AttentionException(409,"SOURCE_EXISTS");
            var link=new Event("SOURCE","ChatGPT 원본 연결",List.of(),ref,"https://chatgpt.com/c/"+ref,
                    List.of(),List.of(),List.of());
            UUID receipt=observe("CHATGPT",in.requestId(),"bound:"+scope+":"+in.requestId(),0,Instant.now(),in.goalId(),null,null,link,
                    AttentionContent.digest(json.writeValueAsBytes(in)));
            return Map.of("goalId",receipt,"queueRevision",queue.revision());
        }
        if(in.goalId()!=null){
            if(!Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from attention_goal_events where user_id=? and origin='CHATGPT'
                    and item_id=? and payload->>'reference'=?)
                """,Boolean.class,user,in.goalId(),ref)))throw new AttentionException(409,"GOAL_CHANGED");
            // A new mention must not undo a manual edit or an existing verdict.
            var item=queue.itemForOwner(user,in.goalId());
            var existing=views(List.of(item)).get(in.goalId());
            switch(in.phase()){
                case "EXCLUDE","RESTORE" -> {
                    for(var k:steps.keySet()){
                        var old=existing.index.get(k);
                        if(old==null)throw new AttentionException(409,"UNKNOWN_STEP");
                        boolean exclude="EXCLUDE".equals(in.phase());
                        if(!exclude && !"EXCLUDED".equals(old.state()))continue;
                        if(exclude && !"OPEN".equals(old.state()))continue;
                        steps.put(k,new Change(old.name(),exclude?"EXCLUDED":"OPEN",null));
                    }
                    steps.entrySet().removeIf(entry->{
                        var old=existing.index.get(entry.getKey());
                        return "EXCLUDE".equals(in.phase())?!"OPEN".equals(old.state()):!"EXCLUDED".equals(old.state());
                    });
                }
                case "VERIFY" -> steps.clear();
                default -> steps.keySet().removeAll(existing.index.keySet());
            }
        }
        // A delayed browser receipt may follow the app. Never infer the anonymous
        // session from content. Only the previously verified room may supply it.
        if("START".equals(in.phase()) && steps.size()>=2 && !in.submittedAt().isBefore(Instant.now().minusSeconds(120))){
            var existing=appFirst(in,scope,title,steps.keySet());
            if(existing!=null){
                var link=new Event("SOURCE","ChatGPT 원본 연결",List.of(),ref,"https://chatgpt.com/c/"+ref,
                    List.of(),List.of(),List.of());
                var receipt=observe("CHATGPT",in.requestId(),"paired:"+in.requestId(),0,in.submittedAt(),
                    existing,null,null,link,AttentionContent.digest(json.writeValueAsBytes(in)));
                return Map.of("goalId",receipt,"queueRevision",queue.revision());
            }
        }
        String summary=title+" · "+String.join(" / ",in.steps());
        var event=new Event(Set.of("EXCLUDE","RESTORE").contains(in.phase())?"PROGRESS":in.phase(),summary,List.copyOf(steps.values()),ref,
            "https://chatgpt.com/c/"+ref,List.of(),List.of(),List.of());
        UUID id=observe("CHATGPT",in.requestId(),stream,0,in.submittedAt(),in.goalId(),
            title,null,event,AttentionContent.digest(json.writeValueAsBytes(in)));
        return Map.of("goalId",id,"queueRevision",queue.revision());
    }

    // Only an owner-verified handoff may bind an anonymous host session to a room.
    // Never infer this association from similar wording or simultaneous delivery.
    private record Candidate(UUID id, String title, Event event) {}
    private UUID appFirst(BrowserEvent in, UUID scope, String title, Set<String> steps) {
        var matches=db.query("""
            with bindings as (
                select first_event.payload->>'reference' as host,link.payload->>'reference' as room,
                    s.id as scope_id,link.received_at as linked_at
                from attention_goal_events link
                join attention_browser_scopes s on s.user_id=link.user_id
                    and link.stream='bound:'||s.id::text||':'||link.event_id::text
                join attention_goal_events first_event on first_event.user_id=link.user_id
                    and first_event.item_id=link.item_id
                where link.user_id=? and s.revoked_at is null and link.origin='CHATGPT'
                    and link.payload->>'phase'='SOURCE' and first_event.origin='CHATGPT'
                    and first_event.payload->>'phase'='START'
                    and first_event.payload->>'reference' ~ '^anon_[0-9a-f]{64}$'
                    and link.received_at>clock_timestamp()-interval '24 hours'
            ), verified as (
                select distinct b.host,b.room,b.linked_at from bindings b
                where b.scope_id=? and b.room=? and not exists (
                    select 1 from bindings other where (other.host=b.host and other.room<>b.room)
                        or (other.room=b.room and other.host<>b.host))
            )
            select g.item_id,i.action,g.payload::text from attention_goal_events g
            join attention_items i on i.user_id=g.user_id and i.id=g.item_id
            where g.user_id=? and g.origin='CHATGPT' and g.stream=g.event_id::text
                and g.payload->>'phase'='START' and i.status='OPEN' and not i.queue_deleted
                and i.action=? and g.received_at>clock_timestamp()-interval '120 seconds'
                and exists (select 1 from verified v where v.host=g.payload->>'reference'
                    and g.received_at>v.linked_at)
                and not exists (select 1 from attention_goal_events e where e.user_id=g.user_id
                    and e.item_id=g.item_id and e.event_id<>g.event_id)
            limit 2
            """,(r,n)->new Candidate(r.getObject(1,UUID.class),r.getString(2),json.readValue(r.getString(3),Event.class)),
            user,scope,in.conversationId(),user,title);
        if(matches.size()!=1)return null;
        var candidate=matches.getFirst();
        var changes=candidate.event().changes();
        if(!title.equals(candidate.title()) || changes.size()!=steps.size()
            || changes.stream().anyMatch(c->!"OPEN".equals(c.state()))
            || !steps.equals(changes.stream().map(c->key(c.name())).collect(java.util.stream.Collectors.toSet())))return null;
        return candidate.id();
    }

    private Candidate pairedStart(Chat in, String ref) {
        if(!"START".equals(in.phase()) || in.goalId()!=null || !ref.matches("anon_[0-9a-f]{64}")
                || in.title()==null || in.changes()!=null && in.changes().stream().anyMatch(c->!"OPEN".equals(c.state())))
            return null;
        // A different verified goal in the same conversation must not suppress
        // this match. Reject competing host/room bindings and ambiguous starts.
        var candidates=db.query("""
            with bindings as (
                select start_event.payload->>'reference' as host,link.payload->>'reference' as room,
                    scope.id as scope_id,link.received_at as linked_at
                from attention_goal_events start_event
                join attention_goal_events link on link.user_id=start_event.user_id and link.item_id=start_event.item_id
                join attention_browser_scopes scope on scope.user_id=link.user_id
                    and link.stream='bound:'||scope.id::text||':'||link.event_id::text
                where start_event.user_id=? and start_event.origin='CHATGPT' and link.origin='CHATGPT'
                  and start_event.payload->>'phase'='START' and link.payload->>'phase'='SOURCE'
                  and start_event.payload->>'reference' ~ '^anon_[0-9a-f]{64}$'
                  and scope.revoked_at is null and link.received_at>clock_timestamp()-interval '24 hours'
            )
            select g.item_id,i.action,g.payload::text from attention_goal_events g
            join attention_items i on i.user_id=g.user_id and i.id=g.item_id
            where g.user_id=? and g.origin='CHATGPT' and g.payload->>'phase'='START'
              and exists (select 1 from bindings b where b.host=? and b.room=g.payload->>'reference'
                and g.stream='browser:'||b.scope_id::text||':'||g.event_id::text
                and g.received_at>b.linked_at and not exists (
                  select 1 from bindings other where (other.host=b.host and other.room<>b.room)
                      or (other.room=b.room and other.host<>b.host)))
              and g.received_at>clock_timestamp()-interval '120 seconds'
              and i.status='OPEN' and not i.queue_deleted
            order by g.received_at desc limit 9
            """,(r,n)->new Candidate(r.getObject(1,UUID.class),r.getString(2),json.readValue(r.getString(3),Event.class)),
            user,user,ref);
        if(candidates.size()>8)return null;
        boolean multiple=candidates.size()>1;
        if(multiple){
            String title=safe(in.title(),100);
            candidates=candidates.stream().filter(c->c.title().replaceFirst("^\\[[^\\]]+\\] *","").equals(title)).toList();
        }
        if(candidates.size()!=1)return null;
        var candidate=candidates.getFirst();
        var start=candidate.event();
        if(multiple && (in.changes()==null || in.changes().size()!=start.changes().size() ||
                !in.changes().stream().map(c->key(safe(c.name(),160))).collect(java.util.stream.Collectors.toSet())
                    .equals(start.changes().stream().map(c->key(c.name())).collect(java.util.stream.Collectors.toSet()))))return null;
        String combined=key(safe(in.title(),100)+" "+safe(in.fact(),1000));
        String subject=key(candidate.title().replaceFirst("^\\[[^\\]]+\\] *","").replaceFirst(" (기획|구현)$",""));
        if(subject.length()<4 || !combined.contains(subject) || start.changes().size()<2)return null;
        for(var step:start.changes()){
            String name=key(step.name());
            if(name.length()<2 || !combined.contains(name))return null;
        }
        if(in.changes()!=null && in.changes().stream().anyMatch(c->start.changes().stream()
                .noneMatch(old->key(old.name()).equals(key(safe(c.name(),160))))))return null;
        if(Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from attention_goal_events
                where user_id=? and item_id=? and origin='CHATGPT' and stream like 'paired:%')
            """,Boolean.class,user,candidate.id())))return null;
        return candidate;
    }

    Map<String,Object> chat(Map<String,Object> input){
        if(!db.queryForObject("select chat_goals from attention_queues where user_id=?",Boolean.class,user))
            throw new AttentionException(403,"GOAL_CONSENT_REQUIRED");
        var in=json.convertValue(input,Chat.class);
        String ref=in.conversationId();
        if(ref==null && in.requestId()!=null) ref="anon_"+in.requestId();
        if(ref==null || !ref.matches("[a-zA-Z0-9_-]{8,100}") || in.requestId()==null ||
           !Set.of("START","PROGRESS","WAIT","REVIEW","BLOCKED","FAILED","VERIFY","RESULT","RESUMED").contains(in.phase()))
            throw new AttentionException(400,"INVALID_CHAT_EVENT");
        if(!"START".equals(in.phase()) && in.goalId()==null)throw new AttentionException(400,"GOAL_REQUIRED");
        var paired=pairedStart(in,ref);
        if(paired!=null){
            // Keep an idempotency receipt without replaying the same checklist or activity.
            var src=paired.event();
            var receipt=new Event("SOURCE","연결된 앱의 동일 요청 확인",List.of(),src.reference(),src.url(),
                List.of(),List.of(),List.of());
            var matched=observe("CHATGPT",in.requestId(),"paired:"+in.requestId(),0,Instant.now(),
                paired.id(),null,in.projectId(),receipt,AttentionContent.digest(json.writeValueAsBytes(in)));
            return Map.of("goalId",matched,"handoff","WQ-GOAL="+matched,"queueRevision",queue.revision());
        }
        String url=ref.startsWith("anon_")?null:"https://chatgpt.com/c/"+ref;
        var event=new Event(in.phase(),in.fact(),in.changes()==null && "START".equals(in.phase())?requirements(in.fact()):in.changes()==null?List.of():in.changes(),ref,url,
            List.of(),List.of(),List.of());
        UUID id=observe("CHATGPT",in.requestId(),in.requestId().toString(),0,Instant.now(),in.goalId(),
            in.title(),in.projectId(),event,AttentionContent.digest(json.writeValueAsBytes(in)));
        return Map.of("goalId",id,"handoff","WQ-GOAL="+id,"queueRevision",queue.revision());
    }
    record Chat(UUID requestId,UUID goalId,String conversationId,String title,UUID projectId,
                String phase,String fact,List<Change> changes) {}

    List<Log> history(UUID item,int offset,long revision) {
        if(offset<0 || queue.revision()!=revision)throw new AttentionException(409,"QUEUE_CHANGED");
        return db.query("""
            select event_id,origin,occurred_at,received_at,payload::text from attention_goal_events
            where user_id=? and item_id=? and payload->>'phase'<>'SOURCE' order by occurred_at desc,version desc,received_at desc,event_id desc
            limit 40 offset ?
            """,(r,n)->new Log(r.getObject(1,UUID.class),r.getString(2),r.getTimestamp(3).toInstant(),
                r.getTimestamp(4).toInstant(),json.readValue(r.getString(5),Event.class)),user,item,offset);
    }

    static boolean continuation(String text) {
        return text.matches("(?is)^(?:아\\s+)?(?:이어서|이전 작업|방금 작업|계속|재시도|추가[:：]|취소[:：]|제외[:：]|철회[:：]|continue\\b|아까 |이거 |다시 |(?:ㅇㅇ |네 )?그렇게 |아직 |검증에서 실패).*")
            || text.matches("(?s).*(?:도 넣어|이번엔 빼|빼자|다시 살려|까지 포함|그대로 두고|만 수정|추가해|제외해|도 반영).*");
    }

    static List<Change> requirements(String text) {
        if(text!=null && text.matches("^(?:아\\s+)?(?:이것|그것|이거|그거)(?:까지|도)\\s*(?:포함|추가|반영).*"))return List.of();
        if(text==null || text.matches("(?s).*(?:그렇게 가|그대로 진행|체크해|다시 확인|그대로 두고|실패한 것만|배포하지 말|결과만 정리|민감 정보 제외).*"))return List.of();
        text=text.replaceFirst("^\\[[^\\]]+\\]\\s*","")
            .replaceFirst("^아\\s+","").replaceFirst("^아까 뺀\\s+","")
            .replaceFirst("^.{1,60}화면에\\s+","")
            .replaceFirst("\\s*(?:를|을)?\\s*(?:넣고 싶|기획해 주세요|구현해 주세요).*$","")
            .replaceAll("(?<=\\S)(?:과|와)\\s+(?=[가-힣A-Za-z])",", ");
        if(text.isBlank())return List.of();
        var result=new LinkedHashMap<String,Change>();
        for(String raw:text.split("(?:\\r?\\n|[,;]|\\s+및\\s+|\\s+그리고\\s+)")){
            String name=raw.strip().replaceFirst("^[-*·]\\s*","").replaceFirst("^\\d+[.)]\\s*","");
            var m=Pattern.compile("^(추가|제외|취소|철회|완료|실패|재개)\\s*[:：]\\s*(.+)$").matcher(name);
            String state="OPEN";
            if(m.matches()){
                state=switch(m.group(1)){case "취소","철회"->"CANCELLED";case "제외"->"EXCLUDED";default->"OPEN";};
                name=m.group(2);
            }
            if(name.matches(".*(?:빼자|빼줘|제외해|철회해|취소해).*"))state="EXCLUDED";
            name=name.replaceFirst("(?:은|는|을|를|도|까지)?\\s*(?:이번엔\\s*)?(?:다시\\s*)?(?:살려|빼자|빼줘|제외해|철회해|취소해|포함해|넣어|추가해|복구해|재개해)(?:줘|주세요|자)?.*$","").strip();
            name=name.replaceFirst("^모바일에서\\s*","모바일 ").replaceFirst("날짜\\s*(?:조건|필터링)$","날짜 필터")
                .replaceFirst("검색어\\s*(?:지우는 기능|삭제 기능|비우기)$","검색어 초기화");
            if(!name.isBlank() && name.length()<=160 && result.size()<20)
                result.put(key(name),new Change(name,state,null));
        }
        return List.copyOf(result.values());
    }

    private static final Pattern TEST_VERDICT=Pattern.compile(
        "^(.{1,140}?)\\s+(?:테스트|검사|검증)(?:가|이|는|은)?\\s+(실패|통과)(?:했습니다|하였습니다|했어요|함)?[.]?$");
    static Change testVerdict(String fact) {
        if(fact==null)return null;
        var m=TEST_VERDICT.matcher(fact.strip());
        if(!m.matches())return null;
        return new Change(m.group(1),"실패".equals(m.group(2))?"FAILED":"DONE",fact);
    }

    UUID desktop(AttentionContentTypes.DesktopSubmission in,String hash) {
        var report=in.report();
        String session=in.sessionId().toString(),stream=session+"/"+in.turnId();
        String request=report.request();
        UUID target=null;
        var marker=Pattern.compile("^WQ-GOAL=([0-9a-f-]{36})\\s+").matcher(request);
        if(marker.find()){
            target=UUID.fromString(marker.group(1));
            request=request.substring(marker.end());
        }
        String phase=switch(in.observation()){
            case "WAIT" -> report.remaining().stream().anyMatch(r->"APPROVAL".equals(r.kind()))?"REVIEW":"WAIT";
            case "STOP" -> switch(report.outcome().state()){
                case "FAILED","BLOCKED"->report.outcome().state();
                default->"RESULT";
            };
            case "INTERRUPT"->"BLOCKED";
            case "ANSWERED"->"RESUMED";
            default->in.observation();
        };
        queue.lock();
        // A continuation must explicitly refer back and have a unique preceding work stream.
        if(target==null && bound("CODEX_DESKTOP",stream)==null &&
                continuation(request)){
            var ids=db.queryForList("""
                select distinct item_id from attention_goal_events where user_id=? and origin='CODEX_DESKTOP'
                and payload->>'reference'=? and occurred_at<=? limit 2
                """,UUID.class,user,session,Timestamp.from(in.producedAt()));
            if(ids.size()==1)target=ids.getFirst();
        }
        var changes=new ArrayList<Change>();
        if(phase.equals("START")){
            var prior=target==null?bound("CODEX_DESKTOP",stream):target;
            var existing=prior==null?null:views(List.of(queue.itemForOwner(user,prior))).get(prior);
            if(existing!=null && request.contains("실패한 것만")){
                for(var s:existing.steps)if("FAILED".equals(s.state())&&changes.size()<20)changes.add(new Change(s.name(),"OPEN",null));
            }else for(var c:requirements(request)){
                Step old=existing==null?null:existing.index.get(key(c.name()));
                if(old!=null && ("OPEN".equals(c.state()) && !request.matches(".*(?:살려|재개|복구|다시 열).*") || old.state().equals(c.state())))continue;
                if(old==null && existing!=null && !"OPEN".equals(c.state()))continue;
                changes.add(c);
            }
        }
        if(phase.equals("RESULT")||phase.equals("FAILED")){
            for(String s:report.performed()){
                var m=Pattern.compile("^(완료|검증 통과|검증 실패|배포 확인)[:：]\\s*(.{1,160})$").matcher(s);
                if(m.matches())changes.add(new Change(m.group(2),m.group(1).endsWith("실패")?"FAILED":"DONE",s));
            }
        }
        // Match only an already named step. A report never certifies an independent check.
        if("RESULT".equals(phase) && changes.isEmpty()){
            var outcome=report.outcome();
            var verdict=testVerdict(outcome.fact());
            var boundItem=bound("CODEX_DESKTOP",stream);
            if(verdict!=null && boundItem!=null && ("UNKNOWN".equals(outcome.state()) ||
                    ("SUCCEEDED".equals(outcome.state()) && "DONE".equals(verdict.state())))) {
                var view=views(List.of(queue.itemForOwner(user,boundItem))).get(boundItem);
                var step=view.index.get(key(verdict.name()));
                if(step!=null && !Set.of("CANCELLED","EXCLUDED").contains(step.state())){
                    if("FAILED".equals(verdict.state()))phase="FAILED";
                    if("FAILED".equals(phase)||!report.evidence().isEmpty())
                        changes.add(new Change(step.name(),verdict.state(),verdict.proof()));
                }
            }
        }
        var event=new Event(phase,phase.equals("START")?request:report.outcome().fact(),changes,session,null,
            report.performed(),report.evidence().stream().map(AttentionContentTypes.Evidence::label).toList(),
            report.remaining().stream().filter(r->"OPEN".equals(r.state())).map(AttentionContentTypes.Remaining::fact).toList());
        return observe("CODEX_DESKTOP",in.operationId(),stream,in.expectedContentRevision(),in.producedAt(),
            target,report.sourceTitle(),null,event,hash);
    }

    record Rebind(UUID operationId,UUID eventId,UUID targetId,long queueRevision) {}

    // Move one observed Desktop turn as a unit. Never move personal notes or source work.
    Mutation rebind(UUID from,Rebind input){
        queue.lock();
        if(input.operationId()==null||input.eventId()==null)throw new AttentionException(400,"INVALID_LINK");
        String hash=AttentionContent.digest(json.writeValueAsBytes(List.of(from,input)));
        var prior=db.queryForList("select fingerprint,item_id from attention_goal_events where user_id=? and origin='USER' and event_id=?",user,input.operationId());
        if(!prior.isEmpty()){
            if(!hash.equals(prior.getFirst().get("fingerprint")))throw new AttentionException(409,"GOAL_REPLAY_MISMATCH");
            return new Mutation(input.operationId(),queue.revision(),queue.itemForOwner(user,from),null);
        }
        if(input.queueRevision()!=queue.revision())throw new AttentionException(409,"QUEUE_CHANGED");
        var old=queue.itemForOwner(user,from);
        var streams=db.queryForList("select stream from attention_goal_events where user_id=? and item_id=? and origin='CODEX_DESKTOP' and event_id=?",
            String.class,user,from,input.eventId());
        if(streams.isEmpty()||"DISMISSED".equals(old.status()))throw new AttentionException(404,"MISSING_STREAM");
        var stream=streams.getFirst();
        boolean hasOther=db.queryForObject("""
            select exists(select 1 from attention_goal_events where user_id=? and item_id=?
              and origin<>'USER' and (origin<>'CODEX_DESKTOP' or stream<>?))
            """,Boolean.class,user,from,stream);
        UUID target=input.targetId();
        if(target==null){
            if(!hasOther)throw new AttentionException(409,"ONLY_STREAM");
            var first=db.queryForMap("""
                select occurred_at,payload::text from attention_goal_events
                where user_id=? and item_id=? and origin='CODEX_DESKTOP' and stream=? order by version limit 1
                """,user,from,stream);
            Event initial=json.readValue((String)first.get("payload"),Event.class);
            String title=initial.fact().length()>96?initial.fact().substring(0,96):initial.fact();
            var source=new Source("CODEX_DESKTOP",initial.reference(),null,"MANUAL","START","goal-"+UUID.randomUUID(),
                "ACK_ONLY",((Timestamp)first.get("occurred_at")).toInstant(),initial.fact(),"LOCAL_EXTRACTIVE",title);
            target=queue.create(new Create(UUID.randomUUID(),UUID.randomUUID(),title,null,"",null,source,null)).item().id();
        }else{
            var destination=queue.itemForOwner(user,target);
            if(target.equals(from)||!destination.source().generation().startsWith("goal-")||"DISMISSED".equals(destination.status()))
                throw new AttentionException(409,"INVALID_GOAL");
        }
        db.update("update attention_goal_events set item_id=? where user_id=? and item_id=? and origin='CODEX_DESKTOP' and stream=?",
            target,user,from,stream);
        if(!hasOther)queue.hide(from,new Action(UUID.randomUUID(),old.revision(),old.source().generation()));
        record(from,"USER",input.operationId(),input.operationId().toString(),0,Instant.now(),
            new Event("EDIT","Codex 작업을 다른 카드로 분리",List.of(),null,null,List.of(),List.of(),List.of()),hash);
        var linked=UUID.randomUUID();
        record(target,"USER",linked,linked.toString(),0,Instant.now(),
            new Event("EDIT","다른 카드에서 Codex 작업 연결",List.of(),null,null,List.of(),List.of(),List.of()),hash);
        return new Mutation(input.operationId(),queue.revision(),queue.itemForOwner(user,from),null);
    }

    Mutation change(UUID id,Command c){
        queue.lock();
        Item item=queue.itemForOwner(user,id);
        String hash=AttentionContent.digest(json.writeValueAsBytes(c));
        var prior=db.queryForList("select item_id,fingerprint from attention_goal_events where user_id=? and origin='USER' and event_id=?",user,c.operationId());
        if(!prior.isEmpty()){
            if(!prior.getFirst().get("item_id").equals(id)||!prior.getFirst().get("fingerprint").equals(hash))
                throw new AttentionException(409,"GOAL_REPLAY_MISMATCH");
            return new Mutation(c.operationId(),queue.revision(),item,null);
        }
        if(item.revision()!=c.expectedRevision() || "DISMISSED".equals(item.status()))
            throw new AttentionException(409,"REVISION_CONFLICT",item,queue.revision());
        String fact;
        List<Change> changes=List.of();
        switch(c.action()){
            case "STEP" -> {
                String name=safe(c.name(),160);
                Step old=views(List.of(item)).get(id).index.get(key(name));
                fact=name+" · "+(old==null?"추가":old.state())+" → "+c.state();
                changes=List.of(new Change(name,c.state(),"DONE".equals(c.state())?"사용자 직접 확인":null));
            }
            case "DELETE" -> {
                queue.hide(id,new Action(UUID.randomUUID(),item.revision(),item.source().generation()));
                db.update("update attention_items set queue_deleted=true where user_id=? and id=?",user,id);
                fact="삭제 · 숨김 기록에서 복원 가능";
            }
            case "ORDER" -> {
                if(!Objects.equals(c.queueRevision(),queue.revision()))throw new AttentionException(409,"ORDER_CHANGED");
                queue.group(id,new Group(UUID.randomUUID(),item.revision(),item.source().generation(),c.group()));
                List<UUID> order=db.queryForList("""
                    select a.id from attention_items a join attention_lanes l on l.id=a.lane_id
                    where a.user_id=? and a.id<>? and a.status<>'DISMISSED'
                    and case when a.status='COMPLETED' then 'COMPLETED' else coalesce(a.active_group,l.queue_role) end=?
                    order by manual_rank nulls last,created_at desc,a.id desc
                    """,UUID.class,user,id,c.group());
                int position=c.beforeId()==null?order.size():order.indexOf(c.beforeId());
                if(position<0)throw new AttentionException(409,"ORDER_CHANGED");
                order.add(position,id);
                var batch=new ArrayList<Object[]>();
                for(int i=0;i<order.size();i++)batch.add(new Object[]{i,user,order.get(i)});
                db.batchUpdate("update attention_items set manual_rank=? where user_id=? and id=?",batch);
                fact=item.queueGroup()+" → "+c.group()+" · "+(position+1)+"번째";
            }
            default -> throw new AttentionException(400,"INVALID_GOAL_COMMAND");
        }
        db.update("update attention_items set revision=revision+1 where user_id=? and id=?",user,id);
        record(id,"USER",c.operationId(),c.operationId().toString(),0,Instant.now(),
            new Event("EDIT",fact,changes,null,null,List.of(),List.of(),List.of()),hash);
        return new Mutation(c.operationId(),queue.revision(),queue.itemForOwner(user,id),null);
    }
}
