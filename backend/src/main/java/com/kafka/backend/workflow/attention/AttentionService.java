package com.kafka.backend.workflow.attention;

import com.kafka.backend.common.CurrentUserProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import static com.kafka.backend.workflow.attention.AttentionTypes.*;

/** Canonical owner-scoped attention routing. Never updates Project, WorkTask, Waiting or TK state. */
@Service @Transactional
public class AttentionService {
    private final JdbcTemplate db;private final CurrentUserProvider users;private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Value("${app.attention-content.render:false}") private boolean contentRender;
    @org.springframework.beans.factory.annotation.Value("${app.attention-content.ingest:false}") private boolean contentIngest;
    private static final Set<String> KINDS=Set.of("CHATGPT","CODEX_DESKTOP","CODEX_WEB","CLAUDE_CODE","POS","TEAM_KAFKA","WEB","LOCAL_APP");
    public AttentionService(JdbcTemplate db,CurrentUserProvider users,ObjectMapper json){this.db=db;this.users=users;this.json=json;}
    UUID owner(){return users.getCurrentUserId();}
    private AttentionAuthentication principal(){var p=SecurityContextHolder.getContext().getAuthentication();return p instanceof AttentionAuthentication attention?attention:null;}
    private boolean producer(){var p=principal();return p!=null&&p.producer();}
    private String namespace(){var p=principal();return p!=null&&p.producer()?p.namespace():"human";}
    private void human(){if(producer())throw error(403,"INSUFFICIENT_SCOPE");}
    private static AttentionException error(int status,String code){return new AttentionException(status,code);}
    void lock(){
        db.update("insert into attention_queues(user_id) values(?) on conflict do nothing",owner());
        db.queryForList("select user_id from attention_queues where user_id=? for update",owner());
        if(db.queryForObject("select count(*) from attention_lanes where user_id=?",Integer.class,owner())==0){
            for(int i=0;i<3;i++)db.update("insert into attention_lanes(id,user_id,name,sort_order,queue_role) values(?,?,?,?,?)",UUID.randomUUID(),owner(),List.of("지금 볼 것","구현 확인","나중에 확인").get(i),i,i==2?"DEFERRED":"ACTIVE");
        }
    }
    long revision(){return db.queryForObject("select revision from attention_queues where user_id=?",Long.class,owner());}
    private void bump(){bumpForOwner(owner());}
    void bumpForOwner(UUID userId){db.update("update attention_queues set revision=revision+1 where user_id=?",userId);}
    void lockExisting(UUID userId){
        db.queryForObject("select user_id from attention_queues where user_id=? for update", UUID.class,userId);
    }
    private long sequence(){long value=db.queryForObject("select next_sequence from attention_queues where user_id=?",Long.class,owner());db.update("update attention_queues set next_sequence=next_sequence+1 where user_id=?",owner());return value;}
    private static Instant instant(ResultSet r,String column)throws SQLException{var value=r.getTimestamp(column);return value==null?null:value.toInstant();}
    private String encode(Object value){return json.writeValueAsString(value);}
    private <T>T decode(String text,Class<T> type){return json.readValue(text,type);}
    private static String text(String value,int max,boolean required){if(value==null){if(required)throw error(400,"INVALID_INPUT");return null;}value=value.strip();if(value.length()>max||required&&value.isEmpty()||value.chars().anyMatch(c->c<32&&c!='\t'))throw error(400,"INVALID_INPUT");return value;}
    static String multiline(String value,int max){
        if(value==null)throw error(400,"INVALID_INPUT");
        value=value.replace("\r\n","\n").replace('\r','\n');
        if(value.length()>max||value.chars().anyMatch(c->Character.isISOControl(c)&&c!='\n'&&c!='\t'))throw error(400,"INVALID_INPUT");
        for(int i=0;i<value.length();i++){char c=value.charAt(i);if(Character.isHighSurrogate(c)){if(++i>=value.length()||!Character.isLowSurrogate(value.charAt(i)))throw error(400,"INVALID_INPUT");}else if(Character.isLowSurrogate(c))throw error(400,"INVALID_INPUT");}
        return value;
    }
    static String normalizeUrl(String value){
        if(value==null||value.isBlank())return null;
        if(value.length()>2048||value.chars().anyMatch(c->c<=32))throw error(400,"INVALID_TARGET");
        try{URI uri=URI.create(value).normalize();if(!"https".equalsIgnoreCase(uri.getScheme())||uri.getHost()==null||uri.getUserInfo()!=null)throw error(400,"INVALID_TARGET");
            return new URI("https",null,uri.getHost().toLowerCase(Locale.ROOT),uri.getPort()==443?-1:uri.getPort(),null,null,null).toASCIIString()+(uri.getRawPath().isEmpty()?"/":uri.getRawPath())+(uri.getRawQuery()==null?"":"?"+uri.getRawQuery());
        }catch(java.net.URISyntaxException|IllegalArgumentException e){throw error(400,"INVALID_TARGET");}
    }
    private Source source(Source in){
        if(in==null||in.kind()==null||!KINDS.contains(in.kind()))throw error(400,"INVALID_TARGET");
        String sourceProducer=producer()?namespace():"MANUAL";
        if(in.producer()!=null&&!in.producer().equals(sourceProducer))throw error(403,"INSUFFICIENT_SCOPE");
        String reference=text(in.reference(),512,false),url=normalizeUrl(in.url()),intent=text(in.intent(),64,true),generation=text(in.generation(),128,true);
        localReference(in.kind(),reference);
        String policy=in.completionPolicy()==null?"ACK_ONLY":in.completionPolicy();if(!Set.of("ACK_ONLY","SOURCE_RESOLVED").contains(policy))throw error(400,"INVALID_INPUT");
        String summary=null,origin=null;
        if(in.summary()!=null){summary=multiline(in.summary(),1000).strip();if(summary.isEmpty())summary=null;}
        if(summary!=null){if(in.summaryOrigin()==null||!SUMMARY_ORIGINS.contains(in.summaryOrigin()))throw error(400,"INVALID_INPUT");origin=in.summaryOrigin();}
        else if(in.summaryOrigin()!=null)throw error(400,"INVALID_INPUT");
        return new Source(in.kind(),reference,url,sourceProducer,intent,generation,policy,in.authoredAt(),summary,origin,text(in.title(),100,false),in.capture());
    }
    private static void localReference(String kind,String reference){if(reference!=null&&Set.of("LOCAL_APP","CODEX_DESKTOP","CLAUDE_CODE").contains(kind)&&(reference.matches("^[A-Za-z]:[\\\\/].*")||reference.startsWith("\\\\")||reference.startsWith("/")||reference.toLowerCase(Locale.ROOT).startsWith("file:")))throw error(400,"INVALID_TARGET");}
    private static String hash(String text){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));}catch(Exception e){throw new IllegalStateException(e);}}
    private static String selectItems(){return "select a.*,p.name as canonical_project_name,coalesce(a.active_group,l.queue_role) as saved_group from attention_items a left join projects p on p.id=a.project_id and p.user_id=a.user_id join attention_lanes l on l.id=a.lane_id and l.user_id=a.user_id";}
    private String key(Source source,UUID id){String reference=source.reference()!=null&&!source.reference().isBlank()?source.reference():source.url()!=null?source.url():id.toString();return hash(encode(List.of(owner().toString(),namespace(),source.kind(),reference,source.intent(),source.generation())));}
    private Item row(ResultSet r,int n)throws SQLException{
        UUID project=r.getObject("project_id",UUID.class);String label=r.getString("project_label");
        if(project!=null&&r.getString("canonical_project_name")!=null)label=r.getString("canonical_project_name");
        String action=r.getString("action");return new Item(r.getObject("id",UUID.class),action,project,label,label.isBlank()?action:label+" · "+action,r.getObject("work_task_id",UUID.class),r.getString("status"),r.getObject("lane_id",UUID.class),r.getInt("stack_order"),r.getInt("lane_order"),r.getLong("attention_sequence"),r.getLong("revision"),decode(r.getString("source"),Source.class),r.getString("source_key"),instant(r,"seen_at"),instant(r,"created_at"),instant(r,"updated_at"),instant(r,"completed_at"),instant(r,"dismissed_at"),r.getString("memo"),r.getLong("memo_revision"),null,null,r.getString("status").equals("COMPLETED")?"COMPLETED":r.getString("saved_group"),r.getString("saved_group"));
    }
    public Item item(UUID id){human();return projectContent(List.of(ownedItem(id)),true).getFirst();}
    List<Item> itemsForList(List<UUID> ids){
        return projectContent(ids.stream().map(this::ownedItem).toList(),false);
    }
    boolean contentVisible(){return contentRender;}
    private List<Item> projectContent(List<Item> items,boolean full){
        if(!contentRender || items.isEmpty())return items;
        var ids=items.stream().filter(i->"MANAGED_CODEX".equals(i.source().intent())
                        || "CODEX_DESKTOP".equals(i.source().kind()) && "COMPLETED".equals(i.source().intent())
                        && i.source().generation().matches("[0-9a-f]{64}"))
                .map(Item::id).toList();
        if(ids.isEmpty())return items;
        var params=new ArrayList<Object>();
        params.add(owner());
        params.addAll(ids);
        String value=full?"r.content":"r.preview";
        var content=new HashMap<UUID,Map<String,Object>>();
        db.query("""
                select t.item_id,t.approved_title,t.approved_request,%s::text as projection,
                       (select jsonb_object_agg(v.evidence_id,jsonb_build_object('result',v.result,'receiptId',v.receipt_id))::text
                        from attention_content_verifications v where v.item_id=h.item_id and v.content_revision=h.content_revision) as verified
                from attention_content_targets t
                left join attention_content_heads h on h.item_id=t.item_id
                left join attention_content_reports r on r.item_id=h.item_id and r.content_revision=h.content_revision
                where t.user_id=? and t.item_id in (%s)
                """.formatted(value,String.join(",",Collections.nCopies(ids.size(),"?"))),(r,n)->{
            String data=r.getString("projection");
            UUID id=r.getObject("item_id",UUID.class);
            if(data!=null){
                Map<String,Object> projection=decode(data,Map.class);
                String verification=r.getString("verified");
                if(verification!=null){
                    Map<String,Map<String,Object>> proofs=decode(verification,Map.class);
                    projection.put("verificationRevision",proofs.size());
                    for(var evidence:(List<Map<String,Object>>)projection.get("evidence")){
                        var proof=proofs.get(evidence.get("id"));
                        if(proof!=null){
                            evidence.put("verification","SOURCE_VERIFIED");
                            evidence.put("verifiedResult",proof.get("result"));
                            if(full)evidence.put("verificationReceiptId",proof.get("receiptId"));
                        }
                    }
                }
                content.put(id,projection);
            }
            else {
                var request=r.getString("approved_request");
                if(!full && request.length()>100)
                    request=request.substring(0, Character.isHighSurrogate(request.charAt(98))?98:99)+"…";
                content.put(id,Map.of("schemaVersion",AttentionContent.SCHEMA,"producer","MANAGED_CODEX",
                        "quality","PENDING","contentRevision",0,
                        "sourceTitle",Map.of("text",r.getString("approved_title"),"origin","USER_EDITED"),
                        "request",Map.of("text",request,"origin","USER_EDITED")));
            }
            return id;
        },params.toArray());
        return items.stream().map(item->content.containsKey(item.id())?item.withContent(content.get(item.id())):item).toList();
    }
    private Item ownedItem(UUID id){return itemForOwner(owner(),id);}
    Item itemForOwner(UUID userId,UUID id){var rows=db.query(selectItems()+" where a.id=? and a.user_id=?",this::row,id,userId);if(rows.isEmpty())throw error(404,"ITEM_NOT_FOUND");return rows.getFirst();}
    private List<Lane> lanes(){return db.query("select * from attention_lanes where user_id=? order by sort_order,id",(r,n)->new Lane(r.getObject("id",UUID.class),r.getString("name"),r.getInt("sort_order"),r.getLong("revision")),owner());}
    private Lane lane(UUID id){return lanes().stream().filter(l->l.id().equals(id)).findFirst().orElseThrow(()->error(404,"LANE_NOT_FOUND"));}
    private long snapshotRevision(){
        // Warm readers share the owner lock; an absent/unfinished bootstrap uses the existing writer path.
        var rows=db.query("select q.revision from attention_queues q where q.user_id=? and exists (select 1 from attention_lanes l where l.user_id=q.user_id) for share of q",(r,n)->r.getLong(1),owner());
        if(!rows.isEmpty())return rows.getFirst();lock();return revision();
    }
    public Snapshot snapshot(){return conditionalSnapshot(null).snapshot();}
    public SnapshotRead conditionalSnapshot(String previous){
        human();long current=snapshotRevision();
        if(previous!=null){
            var headings=db.query("select a.id,a.action,a.project_label,p.name as canonical_project_name from attention_items a left join projects p on p.id=a.project_id and p.user_id=a.user_id where a.user_id=? and a.status='OPEN' order by a.stack_order,a.id",(r,n)->{
                String action=r.getString("action"),label=r.getString("canonical_project_name");if(label==null)label=r.getString("project_label");
                return List.of(r.getObject("id",UUID.class),label.isBlank()?action:label+" · "+action);
            },owner());
            String tag=displayEtag(current,headings);
            if(Arrays.stream(previous.split(",")).map(String::trim).anyMatch(tag::equals))return new SnapshotRead(tag,null);
        }
        var snapshot=new Snapshot(current,lanes(),db.query(selectItems()+" where a.user_id=? and a.status='OPEN' order by a.stack_order,a.id",this::row,owner()),Instant.now(),Map.of("sourceResolution",false,"producerProvisioning",principal()==null));
        // Project names may change outside the queue lock: always tag the actual returned payload.
        return new SnapshotRead(etag(snapshot),snapshot);
    }
    private String displayEtag(long revision,List<?> headings){String display=hash(encode(headings)).substring(0,12);return "\"attention-"+hash(owner().toString()).substring(0,16)+"-"+revision+"-"+display+"\"";}
    public String etag(Snapshot snapshot){return displayEtag(snapshot.queueRevision(),snapshot.items().stream().map(item->List.of(item.id(),item.displayTitle())).toList());}
    public History history(String status,String cursor,String query){
        human();if(status==null||!Set.of("COMPLETED","DISMISSED").contains(status))throw error(400,"INVALID_INPUT");String search=text(query,100,false);Instant before=null;UUID after=null;
        if(cursor!=null){try{String[] parts=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.US_ASCII).split("\\|",-1);if(parts.length!=2)throw new IllegalArgumentException();before=Instant.parse(parts[0]);after=UUID.fromString(parts[1]);}catch(Exception e){throw error(400,"INVALID_INPUT");}}
        String time=status.equals("COMPLETED")?"completed_at":"dismissed_at";
        var params=new ArrayList<Object>();params.add(owner());params.add(status);String sql=selectItems()+" where a.user_id=? and a.status=?";
        if(search!=null&&!search.isBlank()){sql+=" and (lower(a.action) like ? escape '\\' or lower(coalesce(p.name,a.project_label)) like ? escape '\\' or lower(a.source) like ? escape '\\')";String escaped="%"+search.toLowerCase(Locale.ROOT).replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%";params.add(escaped);params.add(escaped);params.add(escaped);}
        if(before!=null){sql+=" and (a."+time+"<? or (a."+time+"=? and a.id<?))";params.add(Timestamp.from(before));params.add(Timestamp.from(before));params.add(after);}
        sql+=" order by a."+time+" desc,a.id desc limit 51";var items=db.query(sql,this::row,params.toArray());String next=null;
        if(items.size()>50){items=new ArrayList<>(items.subList(0,50));var last=items.getLast();next=Base64.getUrlEncoder().withoutPadding().encodeToString(((status.equals("COMPLETED")?last.completedAt():last.dismissedAt())+"|"+last.id()).getBytes(StandardCharsets.US_ASCII));}
        return new History(items,next);
    }
    /** Revision-bound keyset pages: concurrent mutations invalidate a cursor instead of hiding holes. */
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Feed feed(String cursor,String query,String kind,String intent,boolean incomplete){
        return page(cursor,query,kind,intent,incomplete,100);
    }
    private Feed page(String cursor,String query,String kind,String intent,boolean incomplete,int pageSize){
        human();long current=snapshotRevision();String search=text(query,100,false),sourceKind=text(kind,32,false),event=text(intent,64,false);
        String scope=hash(owner().toString()).substring(0,16),filter=hash(encode(Arrays.asList(search,sourceKind,event,incomplete,contentRender)));
        Instant before=null;UUID lastId=null;
        if(cursor!=null&&!cursor.isBlank())try{
            String[] parts=new String(Base64.getUrlDecoder().decode(cursor),StandardCharsets.UTF_8).split("\\|",-1);
            if(parts.length!=5||!parts[0].equals(scope)||!parts[2].equals(filter))throw error(400,"INVALID_CURSOR");
            if(Long.parseLong(parts[1])!=current)throw new AttentionException(409,"FEED_CHANGED",null,current);
            before=Instant.parse(parts[3]);lastId=UUID.fromString(parts[4]);
        }catch(AttentionException e){throw e;}catch(Exception e){throw error(400,"INVALID_CURSOR");}
        String summary="case when a.source::jsonb->>'summaryOrigin' in ('SOURCE_PROVIDED','LOCAL_EXTRACTIVE','EVENT_METADATA') then nullif(btrim(a.source::jsonb->>'summary'),'') end";
        String group="case when a.status='COMPLETED' then 'COMPLETED' else coalesce(a.active_group,l.queue_role) end";
        String from=" from attention_items a left join projects p on p.id=a.project_id and p.user_id=a.user_id join attention_lanes l on l.id=a.lane_id and l.user_id=a.user_id";
        String where=" where a.user_id=? and a.status in ('OPEN','COMPLETED')";var params=new ArrayList<Object>();params.add(owner());
        if(search!=null&&!search.isBlank()){
            where+=" and (lower(a.action) like ? escape '\\' or lower(coalesce(p.name,a.project_label)) like ? escape '\\' or lower(coalesce("+summary+",'')) like ? escape '\\' or lower(a.memo) like ? escape '\\')";
            String escaped="%"+search.toLowerCase(Locale.ROOT).replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%";
            where=where.substring(0,where.length()-1)+" or exists(select 1 from attention_goal_events ge where ge.user_id=a.user_id and ge.item_id=a.id and lower(ge.payload->>'fact') like ? escape '\\'))";
            for(int i=0;i<5;i++)params.add(escaped);
            if(contentRender){
                where=where.substring(0,where.length()-1)+" or "+managedSearch()+")";
                params.add(search);
            }
        }
        if(sourceKind!=null&&!sourceKind.isBlank()){where+=" and (a.source::jsonb->>'kind'=? or exists (select 1 from attention_goal_events ge where ge.user_id=a.user_id and ge.item_id=a.id and ge.origin=?))";params.add(sourceKind);params.add(sourceKind);}
        if(event!=null&&!event.isBlank()){where+=" and a.source::jsonb->>'intent'=?";params.add(event);}
        if(incomplete)where+=" and ("+(contentRender?"not exists (select 1 from attention_content_heads ch join attention_content_reports cr using(item_id,content_revision) where ch.item_id=a.id and cr.content->>'quality'='REPORTED') and ":"")
                +"(btrim(a.action) in ('GPT 응답 확인','응답 확인','작업 확인','ChatGPT 응답 확인','Codex 구현 결과 확인','Codex 질문 확인','Codex 차단사항 확인','Codex 실패 확인') or "
                +summary+" is null or btrim("+summary+")=btrim(a.action) or (a.source::jsonb->>'kind'='CODEX_DESKTOP' and a.source::jsonb->>'summaryOrigin'='EVENT_METADATA')))";
        var totals=new LinkedHashMap<String,Long>();for(String g:List.of("ACTIVE","COMPLETED","DEFERRED"))totals.put(g,0L);
        db.query("select "+group+" as queue_group,count(*) as total"+from+where+" group by "+group,(r,n)->{totals.put(r.getString(1),r.getLong(2));return 0;},params.toArray());
        String pageWhere=where;
        if(before!=null){pageWhere+=" and (a.created_at<? or (a.created_at=? and a.id<?))";params.add(Timestamp.from(before));params.add(Timestamp.from(before));params.add(lastId);}
        params.add(pageSize+1);
        var items=db.query(selectItems()+pageWhere+" order by a.created_at desc,a.id desc limit ?",this::row,params.toArray());String next=null;
        if(items.size()>pageSize){items=new ArrayList<>(items.subList(0,pageSize));var last=items.getLast();next=Base64.getUrlEncoder().withoutPadding().encodeToString((scope+"|"+current+"|"+filter+"|"+last.createdAt()+"|"+last.id()).getBytes(StandardCharsets.UTF_8));}
        return new Feed(current,projectContent(items,false),next,totals,Instant.now(),scope,contentIngest);
    }
    static String managedSearch(){
        return """
                exists (select 1 from attention_content_targets ct
                    left join attention_content_heads ch on ch.item_id=ct.item_id
                    left join attention_content_reports cr on cr.item_id=ch.item_id and cr.content_revision=ch.content_revision
                    where ct.item_id=a.id and ct.user_id=a.user_id and position(lower(?) in
                        lower(ct.approved_title||' '||ct.approved_request||' '||coalesce(cr.content::text,'')))>0)
                """;
    }
    public String feedEtag(Feed feed){return "\"attention-"+feed.ownerScope()+"-"+feed.queueRevision()+"-"+hash(encode(Arrays.asList(feed.items(),feed.totals(),feed.nextCursor(),feed.managedContentEnabled(),db.queryForList("select id,name from projects where user_id=? order by id",owner())))).substring(0,16)+"\"";}
    /** Changes only this item. Stored legacy lane/stack orders, source and creation time survive. */
    public Mutation group(UUID id,Group in){
        human();return apply(in.operationId(),"group:"+id,in,()->{
            var old=ownedItem(id);expected(old,in.expectedRevision(),in.expectedGeneration());
            if(in.expectedGeneration()==null||in.group()==null||!Set.of("ACTIVE","DEFERRED","COMPLETED").contains(in.group())||old.status().equals("DISMISSED"))throw error(400,"INVALID_INPUT");
            if(in.group().equals(old.queueGroup()))return mutation(in.operationId(),old,false);
            boolean completing=in.group().equals("COMPLETED"),reopening=old.status().equals("COMPLETED")&&!completing;
            if(reopening)capacity();
            db.update("update attention_items set status=?,active_group=?,completed_at=?,human_reopen_count=human_reopen_count+?,revision=revision+1,updated_at=current_timestamp where id=? and user_id=?",
                completing?"COMPLETED":"OPEN",completing?old.previousOpenGroup():in.group(),completing?Timestamp.from(Instant.now()):null,reopening?1:0,id,owner());
            bump();return mutation(in.operationId(),ownedItem(id),false);
        });
    }
    private Mutation mutation(UUID operation,Item item,boolean includeLanes){return new Mutation(operation,revision(),item,includeLanes?lanes():null);}
    private Mutation apply(UUID operation,String route,Object payload,Supplier<Mutation> work){
        if(operation==null)throw error(400,"INVALID_INPUT");lock();String requestHash=hash(route+"\n"+encode(canonical(json.readValue(encode(payload),Object.class))));
        var prior=db.queryForList("select request_hash,response from attention_operations where user_id=? and namespace=? and operation_id=?",owner(),namespace(),operation);
        if(!prior.isEmpty()){if(!prior.getFirst().get("request_hash").equals(requestHash))throw error(409,"IDEMPOTENCY_MISMATCH");return decode(prior.getFirst().get("response").toString(),Mutation.class);}
        Mutation result=work.get();
        db.update("insert into attention_operations(user_id,namespace,operation_id,request_hash,response) values(?,?,?,?,?)",owner(),namespace(),operation,requestHash,encode(result));
        // Only this owner's expired replay records are retained for 30 days; item source keys never expire.
        db.update("delete from attention_operations where user_id=? and applied_at<?",owner(),Timestamp.from(Instant.now().minusSeconds(30L*86400)));
        return result;
    }
    // Omit absent additive Source fields so pre-V2 create/target request hashes still replay.
    private static Object canonical(Object value){if(value instanceof Map<?,?> map){var sorted=new TreeMap<String,Object>();map.forEach((key,item)->{String field=key.toString();boolean absentLegacySummary=map.containsKey("kind")&&map.containsKey("intent")&&item==null&&(field.equals("summary")||field.equals("summaryOrigin")||field.equals("title"));if(!absentLegacySummary)sorted.put(field,canonical(item));});return sorted;}if(value instanceof List<?> list)return list.stream().map(AttentionService::canonical).toList();return value;}
    private void expected(Item item,Long revision,String generation){if(generation!=null&&!generation.equals(item.source().generation()))throw new AttentionException(409,"GENERATION_CHANGED",item,revision());if(revision==null||revision!=item.revision())throw new AttentionException(409,"REVISION_CONFLICT",item,revision());}
    private void queueExpected(Long expected){if(expected==null||expected!=revision())throw new AttentionException(409,"QUEUE_ORDER_CHANGED",null,revision());}
    private void linked(UUID project,UUID task){
        if(project!=null&&db.queryForObject("select count(*) from projects where id=? and user_id=?",Integer.class,project,owner())!=1)throw error(404,"PROJECT_NOT_FOUND");
        if(task!=null){var rows=db.queryForList("select project_id from work_tasks where id=? and user_id=?",task,owner());if(rows.isEmpty())throw error(404,"TASK_NOT_FOUND");if(project!=null&&!Objects.equals(rows.getFirst().get("project_id"),project))throw error(400,"INVALID_INPUT");}
    }
    private void capacity(){if(db.queryForObject("select count(*) from attention_items where user_id=? and status='OPEN'",Integer.class,owner())>=1000)throw error(409,"QUEUE_LIMIT");}
    private List<UUID> order(String mode,UUID lane){if(mode.equals("STACK"))return db.queryForList("select id from attention_items where user_id=? and status='OPEN' order by stack_order,id",UUID.class,owner());return db.queryForList("select id from attention_items where user_id=? and lane_id=? and status='OPEN' order by lane_order,id",UUID.class,owner(),lane);}
    private void reorder(String mode,UUID lane,List<UUID> ids){
        if(ids.isEmpty())return;String column=mode.equals("STACK")?"stack_order":"lane_order";
        var values=new ArrayList<Object>();for(int i=0;i<ids.size();i++){values.add(ids.get(i));values.add(i);}values.add(owner());
        String positions=String.join(",",Collections.nCopies(ids.size(),"(cast(? as uuid),cast(? as integer))"));
        db.update("update attention_items a set "+column+"=positions.sort_order from (values "+positions+") as positions(id,sort_order) where a.id=positions.id and a.user_id=?",values.toArray());
    }
    private void head(Item item){var stack=order("STACK",null);stack.remove(item.id());stack.addFirst(item.id());reorder("STACK",null,stack);var lane=order("LANE",item.laneId());lane.remove(item.id());lane.addFirst(item.id());reorder("LANE",item.laneId(),lane);}
    public record BrowserScope(UUID scopeId, UUID credentialId) {}

    public boolean chatConsent(Boolean enabled){
        requireOwnerSession();
        lock();
        if(enabled!=null)db.update("update attention_queues set chat_goals=? where user_id=?",enabled,owner());
        return db.queryForObject("select chat_goals from attention_queues where user_id=?",Boolean.class,owner());
    }
    public record Receipt(Instant occurredAt, Instant receivedAt) {}
    public record Intake(boolean chatEnabled, Receipt chat, Receipt desktop) {}

    /** Owner only. Registration and hook execution cannot be inferred from a receipt. */
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ, readOnly=true)
    public Intake intake() {
        requireOwnerSession();
        UUID user=owner();
        boolean enabled=Boolean.TRUE.equals(db.queryForObject(
            "select exists(select 1 from attention_queues where user_id=? and chat_goals)",Boolean.class,user));
        return new Intake(enabled, lastReceipt(user,"CHATGPT"),lastReceipt(user,"CODEX_DESKTOP"));
    }
    private Receipt lastReceipt(UUID user,String origin) {
        return db.query("""
            select occurred_at,received_at from attention_goal_events
            where user_id=? and origin=? order by received_at desc,event_id desc limit 1
            """,(r,n)->new Receipt(r.getTimestamp(1).toInstant(),r.getTimestamp(2).toInstant()),
            user,origin).stream().findFirst().orElse(null);
    }

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private AttentionKafkaDelivery kafkaDelivery;
    void enqueueChange(UUID user,String origin,UUID eventId){
        if(kafkaDelivery!=null)kafkaDelivery.append(user,origin,eventId);
    }
    AttentionGoals goals(){return new AttentionGoals(this,db,json);}
    public Mutation linkGoal(UUID item,AttentionGoals.Rebind input){
        requireOwnerSession();
        return goals().rebind(item,input);
    }
    public Mutation changeGoal(UUID item,AttentionGoals.Command input){
        requireOwnerSession();
        return goals().change(item,input);
    }
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public List<AttentionGoals.Log> goalHistory(UUID id,int offset,long revision) {
        requireOwnerSession();
        return goals().history(id,offset,revision);
    }
    public record Board(Feed feed,Map<UUID,AttentionGoals.View> goals,String tag) {}
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Board board(String cursor,String q,String kind,String intent,boolean incomplete,String previous){
        requireOwnerSession();
        // The board publishes only complete revisions. Avoid a second round trip and
        // another owner lock for medium queues without changing the public feed limit.
        var feed=page(cursor,q,kind,intent,incomplete,200);
        String tag=feedEtag(feed);
        return new Board(feed,tag.equals(previous)?null:goals().views(feed.items()),tag);
    }
    // Only fingerprints are retained. Misses (including another replica) return a
    // complete response. Neither the manifest nor an ETag authorizes any read.
    private record Manifest(String scope,Map<UUID,String> rows) {}
    private final Map<String,Manifest> manifests=Collections.synchronizedMap(new LinkedHashMap<>(32,0.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<String,Manifest> entry){return size()>32;}
    });
    public record Position(UUID id,int stackOrder,int laneOrder) {}
    public record BoardUpdate(Feed feed,Map<UUID,AttentionGoals.View> goals,String tag,String baseTag,List<Position> order) {}
    @Transactional(isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public BoardUpdate compactBoard(String q,String kind,String intent,boolean incomplete,String previous){
        requireOwnerSession();
        var feed=page(null,q,kind,intent,incomplete,400);
        String scope=hash(encode(Arrays.asList(owner(),q,kind,intent,incomplete,contentRender,contentIngest)));
        String tag="\"wq1-"+hash(scope+feedEtag(feed))+"\"";
        if(tag.equals(previous))return new BoardUpdate(feed,null,tag,null,null);
        var views=goals().views(feed.items());
        if(feed.nextCursor()!=null)return new BoardUpdate(feed,views,tag,null,null);

        var prior=previous==null?null:manifests.get(previous);
        boolean diff=prior!=null&&scope.equals(prior.scope());
        var rows=new HashMap<UUID,String>();
        var changed=new ArrayList<Item>();
        for(var row:feed.items()){
            // Inserting at the head renumbers existing rows. Positions are sent
            // explicitly for every row, so they do not invalidate unchanged content.
            var content=(tools.jackson.databind.node.ObjectNode)json.valueToTree(row);
            content.remove("stackOrder");
            content.remove("laneOrder");
            String fingerprint=hash(encode(Arrays.asList(content,views.get(row.id()))));
            rows.put(row.id(),fingerprint);
            if(!diff||!fingerprint.equals(prior.rows().get(row.id())))changed.add(row);
        }
        manifests.put(tag,new Manifest(scope,Map.copyOf(rows)));
        if(!diff||changed.size()==rows.size())return new BoardUpdate(feed,views,tag,null,null);
        var patch=new Feed(feed.queueRevision(),changed,null,feed.totals(),feed.serverTime(),
                feed.ownerScope(),feed.managedContentEnabled());
        var goals=new LinkedHashMap<UUID,AttentionGoals.View>();
        for(var item:changed)goals.put(item.id(),views.get(item.id()));
        return new BoardUpdate(patch,goals,tag,previous,feed.items().stream().map(i->new Position(i.id(),i.stackOrder(),i.laneOrder())).toList());
    }
    private void requireOwnerSession() {
        if(principal()!=null) throw error(403,"OWNER_AUTH_REQUIRED");
    }
    public List<BrowserScope> browserScopes() {
        requireOwnerSession();
        return db.query("select id, credential_id from attention_browser_scopes where user_id=? and revoked_at is null order by created_at",
            (row,n)->new BrowserScope(row.getObject(1,UUID.class),row.getObject(2,UUID.class)),owner());
    }
    public BrowserScope allowBrowser(UUID credentialId) {
        requireOwnerSession();
        UUID id=UUID.randomUUID();
        int inserted=db.update("""
            insert into attention_browser_scopes(id,user_id,credential_id)
            select ?,user_id,id from attention_credentials where user_id=? and id=? and kind='DEVICE'
              and revoked_at is null and (expires_at is null or expires_at>current_timestamp)
            """,id,owner(),credentialId);
        if(inserted!=1) throw error(404,"ACTIVE_DEVICE_REQUIRED");
        return new BrowserScope(id,credentialId);
    }
    public void revokeBrowser(UUID scopeId) {
        requireOwnerSession();
        if(db.update("update attention_browser_scopes set revoked_at=coalesce(revoked_at,current_timestamp) where id=? and user_id=?",scopeId,owner())!=1)
            throw error(404,"UNKNOWN_SCOPE");
    }
    public Map<String,Object> browserGoal(AttentionGoals.BrowserReport report) {
        var device=principal();
        if(device==null || device.producer() || report==null || report.scopeId()==null)
            throw error(403,"BROWSER_DEVICE_REQUIRED");
        lock();
        // Serialize consent changes and ownership checks with the observation.
        if(db.queryForList("""
            select id from attention_browser_scopes where id=? and user_id=? and credential_id=?
                and revoked_at is null for update
            """, UUID.class,report.scopeId(),owner(),device.credentialId()).isEmpty())
            throw error(403,"BROWSER_CONSENT_REQUIRED");
        return goals().browser(report.event(),report.scopeId());
    }

    public boolean activeBrowserScope(UUID scope) {
        var device=principal();
        if(device==null || device.producer()) throw error(403,"BROWSER_DEVICE_REQUIRED");
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists(select 1 from attention_browser_scopes where id=? and user_id=? and credential_id=? and revoked_at is null)
            """,Boolean.class,scope,owner(),device.credentialId()));
    }
    private void validateBrowserCapture(Create input) {
        Source source=input.source();
        BrowserCapture capture=source.capture();
        AttentionAuthentication device=principal();
        if(device==null || device.producer()) throw error(403,"BROWSER_DEVICE_REQUIRED");
        if(input.id()==null || input.operationId()==null || capture.scopeId()==null
            || !"CHATGPT".equals(source.kind()) || !"RESPONSE_COMPLETED".equals(source.intent())
            || !"ACK_ONLY".equals(source.completionPolicy()) || source.authoredAt()==null
            || capture.responseId()==null || !capture.responseId().matches("[a-zA-Z0-9-]{1,100}")
            || !capture.responseId().equals(source.generation()) || source.reference()==null
            || !source.reference().matches("(?:/g/[a-zA-Z0-9_-]+)?/c/[a-zA-Z0-9-]{1,100}/?")
            || !("https://chatgpt.com"+source.reference()).equals(source.url())
            || (capture.request()==null)!=(capture.userMessageId()==null)
            || capture.userMessageId()!=null && !capture.userMessageId().matches("[a-zA-Z0-9_-]{1,128}"))
            throw error(400,"INVALID_BROWSER_EVENT");
        checkExcerpt(capture.request(),2048,"LOCAL_EXTRACTIVE");
        checkExcerpt(capture.response(),6144,"AGENT_REPORTED");
        var allowed=db.queryForList("""
            select s.created_at from attention_browser_scopes s join attention_credentials c on c.id=s.credential_id
            where s.id=? and s.user_id=? and s.credential_id=? and c.user_id=s.user_id and c.kind='DEVICE'
              and s.revoked_at is null and c.revoked_at is null and (c.expires_at is null or c.expires_at>current_timestamp)
              and s.created_at<=? for share of s,c
            """,capture.scopeId(),owner(),device.credentialId(),Timestamp.from(source.authoredAt()));
        if(allowed.isEmpty() || source.authoredAt().isAfter(Instant.now().plusSeconds(60))) throw error(403,"BROWSER_CONSENT_REQUIRED");
    }
    static void checkExcerpt(Excerpt value,int limit,String origin) {
        if(value==null) return;
        String text=multiline(value.text(),limit);
        if(text.isBlank() || !text.equals(value.text()) || !origin.equals(value.origin()) || value.originalLength()==null
            || value.originalLength()<text.length() || !Objects.equals(value.truncated(),value.originalLength()>text.length()))
            throw error(400,"INVALID_EXCERPT");
    }
    public Mutation create(Create in){
        if(in.source()!=null && in.source().capture()!=null) validateBrowserCapture(in);
        return apply(in.operationId(),"create",in,()->{
            UUID id=in.id()==null?UUID.randomUUID():in.id();Source source=source(in.source());String sourceKey=key(source,id);
            var existing=db.query(selectItems()+" where a.user_id=? and a.source_key=?",this::row,owner(),sourceKey);if(!existing.isEmpty()){
                Item prior=existing.getFirst();
                if(source.capture()!=null && (!Objects.equals(prior.source().capture(),source.capture()) || !prior.id().equals(in.id())))
                    throw error(409,"CAPTURE_EVENT_ALREADY_BOUND");
                return mutation(in.operationId(),prior,false);
            }
            if(db.queryForObject("select count(*) from attention_items where id=?",Integer.class,id)>0)throw error(409,"ITEM_ID_CONFLICT");
            if(producer()&&in.laneId()!=null)throw error(403,"INSUFFICIENT_SCOPE");linked(in.projectId(),in.workTaskId());capacity();
            UUID laneId=in.laneId()==null?lanes().getFirst().id():lane(in.laneId()).id();String action=text(in.action(),100,true),label=Objects.requireNonNullElse(text(in.projectLabel(),40,false),"");
            if(source.title()!=null&&!source.title().isBlank()&&Set.of("GPT 응답 확인","ChatGPT 응답 확인","응답 확인","작업 확인").contains(action))action=source.title();
            if(in.projectId()!=null)label=db.queryForObject("select name from projects where id=? and user_id=?",String.class,in.projectId(),owner());if(label.length()>40)label=label.substring(0,40);
            db.update("insert into attention_items(id,user_id,action,project_id,project_label,work_task_id,status,lane_id,stack_order,lane_order,attention_sequence,source,source_key,producer_namespace,generation,active_group) values(?,?,?,?,?,?,'OPEN',?,0,0,?,?,?,?,?,?)",id,owner(),action,in.projectId(),label,in.workTaskId(),laneId,sequence(),encode(source),sourceKey,namespace(),source.generation(),in.laneId()==null?"ACTIVE":null);
            head(ownedItem(id));bump();return mutation(in.operationId(),ownedItem(id),false);
        });
    }
    public Mutation edit(UUID id,Map<String,Object> input){
        human();Set<String> fields=Set.of("operationId","expectedRevision","action","projectId","projectLabel","workTaskId");for(String key:input.keySet())if(!fields.contains(key))throw error(400,"INVALID_INPUT");UUID operation=uuid(input.get("operationId"));
        return apply(operation,"edit:"+id,input,()->{var old=ownedItem(id);expected(old,number(input.get("expectedRevision")),null);String action=input.containsKey("action")?text(string(input.get("action")),100,true):old.action();UUID project=input.containsKey("projectId")?uuid(input.get("projectId")):old.projectId(),task=input.containsKey("workTaskId")?uuid(input.get("workTaskId")):old.workTaskId();if(!Objects.equals(project,old.projectId())||!Objects.equals(task,old.workTaskId()))linked(project,task);String label=input.containsKey("projectLabel")?Objects.requireNonNullElse(text(string(input.get("projectLabel")),40,false),""):old.projectLabel();if(project!=null){var names=db.queryForList("select name from projects where id=? and user_id=?",String.class,project,owner());if(!names.isEmpty())label=names.getFirst();}if(label.length()>40)label=label.substring(0,40);
            db.update("update attention_items set action=?,project_id=?,project_label=?,work_task_id=?,revision=revision+1,updated_at=current_timestamp where id=? and user_id=?",action,project,label,task,id,owner());bump();return mutation(operation,ownedItem(id),false);});
    }
    private static UUID uuid(Object value){if(value==null||"".equals(value))return null;try{return value instanceof UUID id?id:UUID.fromString(value.toString());}catch(Exception e){throw error(400,"INVALID_INPUT");}}
    static Memo memoRequest(Map<String,Object> input){
        if(input==null||input.keySet().stream().anyMatch(key->!Set.of("operationId","expectedMemoRevision","memo").contains(key)))throw error(400,"INVALID_INPUT");
        Object expected=input.get("expectedMemoRevision");
        if(!(expected instanceof Number)||!expected.toString().matches("[0-9]+"))throw error(400,"INVALID_INPUT");
        long revision;try{revision=Long.parseLong(expected.toString());}catch(NumberFormatException e){throw error(400,"INVALID_INPUT");}
        return new Memo(uuid(input.get("operationId")),revision,string(input.get("memo")));
    }
    public Mutation memo(UUID id,Memo in){
        human();String value=multiline(in.memo(),4000);
        if(in.expectedMemoRevision()==null||in.expectedMemoRevision()<0)throw error(400,"INVALID_INPUT");
        var normalized=new Memo(in.operationId(),in.expectedMemoRevision(),value);
        return apply(in.operationId(),"memo:"+id,normalized,()->{
            var old=ownedItem(id);
            if(!Objects.equals(in.expectedMemoRevision(),old.memoRevision()))throw new AttentionException(409,"MEMO_REVISION_CONFLICT",old,revision());
            if(value.equals(old.memo()))return mutation(in.operationId(),old,false);
            db.update("update attention_items set memo=?,memo_revision=memo_revision+1,revision=revision+1,updated_at=current_timestamp where id=? and user_id=?",value,id,owner());
            bump();return mutation(in.operationId(),ownedItem(id),false);
        });
    }
    private static String string(Object value){if(value!=null&&!(value instanceof String))throw error(400,"INVALID_INPUT");return (String)value;}
    private static Long number(Object value){if(!(value instanceof Number n)||n.doubleValue()!=Math.rint(n.doubleValue())||n.longValue()<0)throw error(400,"INVALID_INPUT");return n.longValue();}
    public Mutation status(UUID id,String status,Action in){
        if("DISMISSED".equals(status))return hide(id,in);
        human();return apply(in.operationId(),status+":"+id,in,()->{var old=ownedItem(id);expected(old,in.expectedRevision(),in.expectedGeneration());if(in.expectedGeneration()==null)throw error(400,"INVALID_INPUT");if(old.status().equals(status))return mutation(in.operationId(),old,false);
            if(status.equals("OPEN")&&old.status().equals("DISMISSED"))return restoreHidden(id,in,old);
            if(status.equals("OPEN")){capacity();db.update("update attention_items set status='OPEN',completed_at=null,dismissed_at=null,human_reopen_count=human_reopen_count+1,attention_sequence=?,revision=revision+1,updated_at=current_timestamp where id=? and user_id=?",sequence(),id,owner());head(ownedItem(id));}
            else{if(!old.status().equals("OPEN"))throw new AttentionException(409,"REVISION_CONFLICT",old,revision());db.update("update attention_items set status=?,completed_at=?,dismissed_at=?,revision=revision+1,updated_at=current_timestamp where id=? and user_id=?",status,status.equals("COMPLETED")?Timestamp.from(Instant.now()):null,status.equals("DISMISSED")?Timestamp.from(Instant.now()):null,id,owner());reorder("STACK",null,order("STACK",null));reorder("LANE",old.laneId(),order("LANE",old.laneId()));}
            bump();return mutation(in.operationId(),ownedItem(id),false);});
    }
    /** Soft hide preserves every unrelated row and the original lifecycle for exact restoration. */
    public Mutation hide(UUID id,Action in){
        human();return apply(in.operationId(),"DISMISSED:"+id,in,()->{
            var old=ownedItem(id);expected(old,in.expectedRevision(),in.expectedGeneration());
            if(in.expectedGeneration()==null)throw error(400,"INVALID_INPUT");
            if(old.status().equals("DISMISSED"))return mutation(in.operationId(),old,false);
            var state=new LinkedHashMap<String,Object>();state.put("status",old.status());state.put("activeGroup",old.previousOpenGroup());state.put("completedAt",old.completedAt());state.put("createdAt",old.createdAt());state.put("sourceKey",old.sourceKey());state.put("generation",old.source().generation());state.put("laneId",old.laneId());state.put("stackOrder",old.stackOrder());state.put("laneOrder",old.laneOrder());
            if(db.update("update attention_hidden_states set prior_state=?,hidden_revision=?,hidden_at=current_timestamp where user_id=? and item_id=?",encode(state),old.revision()+1,owner(),id)==0)db.update("insert into attention_hidden_states(user_id,item_id,prior_state,hidden_revision) values(?,?,?,?)",owner(),id,encode(state),old.revision()+1);
            db.update("update attention_items set status='DISMISSED',completed_at=null,dismissed_at=current_timestamp,revision=revision+1,updated_at=current_timestamp where id=? and user_id=?",id,owner());
            bump();return mutation(in.operationId(),ownedItem(id),false);
        });
    }
    private Mutation restoreHidden(UUID id,Action in,Item old){
        var states=db.queryForList("select prior_state from attention_hidden_states where user_id=? and item_id=?",String.class,owner(),id);
        Map<?,?> state=states.isEmpty()?Map.of("status","OPEN","activeGroup",Objects.requireNonNullElse(old.previousOpenGroup(),"ACTIVE")):decode(states.getFirst(),Map.class);
        String previous=Objects.toString(state.get("status"),"OPEN");if(previous.equals("OPEN"))capacity();
        Object completed=state.get("completedAt");
        db.update("update attention_items set queue_deleted=false,status=?,completed_at=?,dismissed_at=null,human_reopen_count=human_reopen_count+1,revision=revision+1,updated_at=current_timestamp where id=? and user_id=?",previous,completed==null?null:Timestamp.from(Instant.parse(completed.toString())),id,owner());
        bump();return mutation(in.operationId(),ownedItem(id),false);
    }
    public Mutation seen(UUID id,Action in){human();return apply(in.operationId(),"seen:"+id,in,()->{var old=ownedItem(id);if(in.expectedGeneration()==null||!in.expectedGeneration().equals(old.source().generation()))throw new AttentionException(409,"GENERATION_CHANGED",old,revision());if(old.seenAt()==null){db.update("update attention_items set seen_at=current_timestamp,revision=revision+1,updated_at=current_timestamp where id=? and user_id=?",id,owner());bump();}return mutation(in.operationId(),ownedItem(id),false);});}
    public Mutation move(UUID id,Move in){human();return apply(in.operationId(),"move:"+id,in,()->{queueExpected(in.expectedQueueRevision());var old=ownedItem(id);expected(old,in.expectedRevision(),null);if(!old.status().equals("OPEN")||in.mode()==null||!Set.of("STACK","LANE").contains(in.mode()))throw error(400,"INVALID_INPUT");UUID destination=in.mode().equals("LANE")?(in.laneId()==null?old.laneId():lane(in.laneId()).id()):null;
            var ids=order(in.mode(),destination);ids.remove(id);if(Objects.equals(in.beforeItemId(),id))throw error(400,"INVALID_INPUT");int index=in.beforeItemId()==null?ids.size():ids.indexOf(in.beforeItemId());if(index<0)throw error(404,"ITEM_NOT_FOUND");ids.add(index,id);
            db.update("update attention_items set lane_id=?,active_group=case when ?='LANE' then null else active_group end,revision=revision+1,updated_at=current_timestamp where id=? and user_id=?",destination==null?old.laneId():destination,in.mode(),id,owner());reorder(in.mode(),destination,ids);if(in.mode().equals("LANE")&&!old.laneId().equals(destination))reorder("LANE",old.laneId(),order("LANE",old.laneId()));bump();return mutation(in.operationId(),ownedItem(id),false);});}
    public Mutation target(UUID id,Target in){human();return apply(in.operationId(),"target:"+id,in,()->{var old=ownedItem(id);expected(old,in.expectedRevision(),in.expectedGeneration());if(in.expectedGeneration()==null||in.source()==null||!Objects.equals(old.source().kind(),in.source().kind()))throw error(400,"INVALID_TARGET");String reference=text(in.source().reference(),512,false),url=normalizeUrl(in.source().url());localReference(in.source().kind(),reference);if(old.source().reference()!=null&&!Objects.equals(old.source().reference(),reference)||old.source().url()!=null&&!Objects.equals(normalizeUrl(old.source().url()),url))throw error(409,"TARGET_MEANING_CHANGED");var s=old.source();Source updated=new Source(s.kind(),reference,url,s.producer(),s.intent(),s.generation(),s.completionPolicy(),s.authoredAt(),s.summary(),s.summaryOrigin(),s.title(),s.capture());db.update("update attention_items set source=?,revision=revision+1,updated_at=current_timestamp where id=? and user_id=?",encode(updated),id,owner());bump();return mutation(in.operationId(),ownedItem(id),false);});}
    public Mutation createLane(LaneCreate in){human();return apply(in.operationId(),"lane-create",in,()->{queueExpected(in.expectedQueueRevision());var lanes=lanes();if(lanes.size()>=3)throw error(409,"LANE_LIMIT");db.update("insert into attention_lanes(id,user_id,name,sort_order,queue_role) values(?,?,?,?,?)",UUID.randomUUID(),owner(),text(in.name(),20,true),lanes.size(),"ACTIVE");bump();return mutation(in.operationId(),null,true);});}
    public Mutation renameLane(UUID id,LaneRename in){human();return apply(in.operationId(),"lane-rename:"+id,in,()->{var lane=lane(id);if(in.expectedRevision()==null||in.expectedRevision()!=lane.revision())throw error(409,"REVISION_CONFLICT");db.update("update attention_lanes set name=?,revision=revision+1 where id=? and user_id=?",text(in.name(),20,true),id,owner());bump();return mutation(in.operationId(),null,true);});}
    public Mutation orderLanes(LaneOrder in){human();return apply(in.operationId(),"lane-order",in,()->{queueExpected(in.expectedQueueRevision());var lanes=lanes();if(in.laneIds()==null||in.laneIds().size()!=lanes.size()||new HashSet<>(in.laneIds()).size()!=lanes.size()||!new HashSet<>(in.laneIds()).equals(new HashSet<>(lanes.stream().map(Lane::id).toList())))throw error(400,"INVALID_INPUT");for(int i=0;i<in.laneIds().size();i++)db.update("update attention_lanes set sort_order=?,revision=revision+1 where id=? and user_id=?",i,in.laneIds().get(i),owner());bump();return mutation(in.operationId(),null,true);});}
    public Mutation removeLane(UUID id,LaneRemove in){human();return apply(in.operationId(),"lane-remove:"+id,in,()->{queueExpected(in.expectedQueueRevision());lane(id);lane(in.destinationLaneId());if(id.equals(in.destinationLaneId())||lanes().size()<2)throw error(409,"LANE_LIMIT");var destination=order("LANE",in.destinationLaneId());destination.addAll(order("LANE",id));db.update("update attention_items set lane_id=?,revision=revision+1,updated_at=current_timestamp where lane_id=? and user_id=?",in.destinationLaneId(),id,owner());reorder("LANE",in.destinationLaneId(),destination);db.update("delete from attention_lanes where id=? and user_id=?",id,owner());var remaining=lanes();for(int i=0;i<remaining.size();i++)db.update("update attention_lanes set sort_order=?,revision=revision+1 where id=? and user_id=?",i,remaining.get(i).id(),owner());bump();return mutation(in.operationId(),null,true);});}
    public Mutation resolve(Resolution in){
        if(!producer())throw error(403,"INSUFFICIENT_SCOPE");return apply(in.operationId(),"source-resolution",in,()->{if(in.sourceKey()==null||!in.sourceKey().matches("[a-f0-9]{64}"))throw error(400,"INVALID_INPUT");var rows=db.query(selectItems()+" where a.user_id=? and a.source_key=? and a.producer_namespace=?",this::row,owner(),in.sourceKey(),namespace());if(rows.isEmpty())throw error(404,"ITEM_NOT_FOUND");var item=rows.getFirst();if(!Objects.equals(in.generation(),item.source().generation()))throw new AttentionException(409,"GENERATION_CHANGED",item,revision());text(in.resolvedSourceRevision(),128,true);if(!item.source().completionPolicy().equals("SOURCE_RESOLVED"))throw error(403,"INSUFFICIENT_SCOPE");
            int reopen=db.queryForObject("select human_reopen_count from attention_items where id=? and user_id=?",Integer.class,item.id(),owner());
            // A newer explicit human intention wins even when the source generation has not changed.
            if(item.status().equals("OPEN")&&reopen==0){db.update("update attention_items set status='COMPLETED',completed_at=current_timestamp,resolved_source_revision=?,revision=revision+1,updated_at=current_timestamp where id=? and user_id=?",in.resolvedSourceRevision(),item.id(),owner());reorder("STACK",null,order("STACK",null));reorder("LANE",item.laneId(),order("LANE",item.laneId()));bump();}
            return mutation(in.operationId(),ownedItem(item.id()),false);});
    }
}
