
package com.kafka.backend.workflow.queue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.kafka.backend.workflow.attention.AttentionException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
public class WorkQueueIntake {
    private static final Set<String> PHASES = Set.of("START","LINK","PROGRESS","WAIT","REVIEW",
            "FAILED","BLOCKED","VERIFY","RESULT","RESUMED","APPROVAL","QUESTION","RECOVERING");

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final String environment;

    public WorkQueueIntake(JdbcTemplate db, ObjectMapper json,
            @Value("${app.work-queue.environment:dev}") String environment) {
        this.db = db;
        this.json = json;
        if (!environment.matches("[a-z0-9-]{1,20}")) throw new IllegalArgumentException("Invalid work queue environment");
        this.environment = environment;
    }

    public String environment() { return environment; }

    @Transactional
    public Map<String,Object> accept(UUID owner, String actor, JsonNode input) {
        UUID request = uuid(input.path("requestId").asText());
        lock(owner + "/" + actor + "/" + request);
        var prior = receipt(owner, actor, request);
        if (prior != null) {
            boolean same = Boolean.TRUE.equals(db.queryForObject("""
                SELECT input_hash=sha256(convert_to(CAST(? AS jsonb)::text,'UTF8')) FROM wq_intake_alias
                 WHERE owner_id=? AND environment=? AND actor=? AND request_id=?
                """, Boolean.class,input.toString(),owner,environment,actor,request));
            if (!same) throw rejected(409,"REQUEST_CONFLICT");
            return prior;
        }

        var phase = field(input,"phase",20,true);
        if (!PHASES.contains(phase)) throw rejected(400,"INVALID_PHASE");
        String source = field(input,"sourceKey",150,false);
        String goal = field(input,"goalId",64,false);
        String project = field(input,"projectId",36,false);
        String title = field(input,"title",160,phase.equals("START"));
        String fact = field(input,"fact",4000,false);
        String sourceUrl = field(input,"sourceUrl",2048,false);
        if (sourceUrl != null && !approvedSource(actor,sourceUrl)) throw rejected(400,"INVALID_SOURCE");
        UUID projectId = project == null ? null : uuid(project);
        validateProject(owner,projectId);
        if (source != null) lock(owner + "/" + environment + "/" + actor + "/" + source);
        UUID bound = source == null ? null : db.query("""
            SELECT goal_id FROM wq_source WHERE owner_id=? AND environment=? AND actor=? AND source_key=?
            """, (rs,n) -> rs.getObject(1,UUID.class),owner,environment,actor,source).stream().findFirst().orElse(null);
        if (goal != null && phase.equals("START")) throw rejected(400,"START_WITH_TARGET");
        UUID id = null;
        long sequence = 1;
        if (goal != null || bound != null) {
            if (goal == null && !phase.equals("START")) throw rejected(400,"TARGET_REQUIRED");
            var existing = target(owner,goal,bound);
            id = (UUID)existing.get("goal_id");
            if (bound != null && !bound.equals(id) && !phase.equals("LINK"))
                throw rejected(409,"SOURCE_CONFLICT");
            if (projectId != null && !projectId.equals(existing.get("project_id")))
                throw rejected(409,"PROJECT_CONFLICT");
            if (phase.equals("START")) {
                // A stable session can repeat START with a different transport request.
                var first = db.queryForMap("""
                    SELECT event_id FROM wq_intake_event WHERE goal_id=? AND sequence=1
                    """,id);
                alias(owner,actor,request,input,(UUID)first.get("event_id"));
                return receipt(owner,actor,request);
            }
            sequence = db.queryForObject("""
                UPDATE wq_registration SET sequence=sequence+1 WHERE goal_id=? RETURNING sequence
                """,Long.class,id);
        } else {
            if (!phase.equals("START")) throw rejected(400,"TARGET_REQUIRED");
            id = UUID.randomUUID();
            long number = db.queryForObject("SELECT nextval('wq_display_number')",Long.class);
            String display = "WQ-" + environment.toUpperCase(Locale.ROOT) + "-" + String.format(Locale.ROOT,"%06d",number);
            db.update("INSERT INTO wq_registration(goal_id,owner_id,environment,display_id,project_id) VALUES (?,?,?,?,?)",
                    id,owner,environment,display,projectId);
        }
        if (source != null) db.update("""
            INSERT INTO wq_source(owner_id,environment,actor,source_key,goal_id) VALUES(?,?,?,?,?)
            ON CONFLICT(owner_id,environment,actor,source_key) DO UPDATE SET goal_id=EXCLUDED.goal_id
            """,owner,environment,actor,source,id);
        var payload = json.createObjectNode().put("phase",phase).put("title",title).put("fact",fact)
                .put("sourceUrl",sourceUrl).put("sourceKey",source).put("projectId",project);
        for (String key : List.of("changes","stage","intervention","report","links","initialStatus","split")) {
            if (input.has(key)) payload.set(key,input.get(key));
        }
        validatePayload(payload,actor);
        UUID eventId=UUID.randomUUID();
        db.update("""
            INSERT INTO wq_intake_event(event_id,owner_id,environment,actor,request_id,goal_id,sequence,input_hash,payload)
            VALUES(?,?,?,?,?,?,?,sha256(convert_to(CAST(? AS jsonb)::text,'UTF8')),CAST(? AS jsonb))
            """,eventId,owner,environment,actor,request,id,sequence,input.toString(),payload.toString());
        alias(owner,actor,request,input,eventId);
        return receipt(owner,actor,request);
    }


    private void alias(UUID owner,String actor,UUID request,JsonNode input,UUID event) {
        db.update("""
            INSERT INTO wq_intake_alias(owner_id,environment,actor,request_id,input_hash,event_id)
            VALUES(?,?,?,?,sha256(convert_to(CAST(? AS jsonb)::text,'UTF8')),?)
            """,owner,environment,actor,request,input.toString(),event);
    }

    public Map<String,Object> receipt(UUID owner,String actor,UUID request) {
        return db.query("""
            SELECT e.event_id,e.goal_id,e.sequence,g.display_id,e.stored_at,e.applied_at,e.failure,g.availability
              FROM wq_intake_alias a JOIN wq_intake_event e USING(event_id) JOIN wq_registration g ON g.goal_id=e.goal_id
             WHERE a.owner_id=? AND a.environment=? AND a.actor=? AND a.request_id=?
            """,(rs,n)->{
                var row = new LinkedHashMap<String,Object>();
                row.put("eventId",rs.getObject("event_id"));
                row.put("goalId",rs.getObject("goal_id"));
                row.put("displayId",rs.getString("display_id"));
                row.put("sequence",rs.getLong("sequence"));
                row.put("status",rs.getString("failure")!=null?"REJECTED":rs.getTimestamp("applied_at")!=null?
                    "APPLIED":rs.getTimestamp("stored_at")!=null?"STORED":"PENDING");
                row.put("availability",rs.getString("availability"));
                row.put("failure",rs.getString("failure"));
                return (Map<String,Object>)row;
            },owner,environment,actor,request).stream().findFirst().orElse(null);
    }

    public List<Map<String,Object>> pending(UUID owner) {
        return db.queryForList("""
            SELECT g.goal_id AS "goalId",g.display_id AS "displayId",g.created_at AS "createdAt",
                   count(*) FILTER (WHERE e.applied_at IS NULL AND e.failure IS NULL) AS "waiting",
                   count(*) FILTER (WHERE e.failure IS NOT NULL) AS "rejected",g.availability
              FROM wq_registration g JOIN wq_intake_event e USING(goal_id)
             WHERE g.owner_id=? AND g.environment=? AND g.availability NOT IN ('TRASH','DELETED')
             GROUP BY g.goal_id
            HAVING count(*) FILTER (WHERE e.applied_at IS NULL OR e.failure IS NOT NULL)>0
             ORDER BY g.created_at DESC LIMIT 500
            """,owner,environment);
    }

    @Transactional(readOnly=true)
    List<UUID> waitingOwners() {
        return db.query("""
            SELECT owner_id FROM wq_intake_event
             WHERE environment=? AND stored_at IS NULL AND failure IS NULL
               AND (lease_until IS NULL OR lease_until<=now())
             GROUP BY owner_id ORDER BY min(created_at),owner_id LIMIT 64
            """,(rs,n)->rs.getObject(1,UUID.class),environment);
    }

    @Transactional
    public List<Map<String,Object>> pull(UUID owner) {
        return db.query("""
            WITH batch AS (
              SELECT event_id FROM wq_intake_event
               WHERE owner_id=? AND environment=? AND stored_at IS NULL AND failure IS NULL
                 AND (lease_until IS NULL OR lease_until<=now())
               ORDER BY created_at,event_id LIMIT 100 FOR UPDATE SKIP LOCKED
            ), leased AS (
              UPDATE wq_intake_event e SET lease_until=now()+interval '15 seconds'
                FROM batch WHERE e.event_id=batch.event_id RETURNING e.*
            )
            SELECT leased.*,g.display_id FROM leased JOIN wq_registration g USING(goal_id)
             ORDER BY leased.created_at,leased.event_id
            """,(rs,n)->Map.<String,Object>of(
                    "version",1,"eventId",rs.getObject("event_id"),"ownerId",rs.getObject("owner_id"),
                    "environment",environment,"goalId",rs.getObject("goal_id"),"displayId",rs.getString("display_id"),
                    "sequence",rs.getLong("sequence"),"actor",rs.getString("actor"),
                    "createdAt",rs.getTimestamp("created_at").toInstant().toString(),
                    "payload",parse(rs.getString("payload"))),owner,environment);
    }

    @Transactional
    public void feedback(UUID owner, List<JsonNode> acknowledgements) {
        if (acknowledgements.size()>100) throw rejected(400,"BATCH_TOO_LARGE");
        for (var ack : acknowledgements) {
            UUID event = uuid(ack.path("eventId").asText());
            switch (ack.path("state").asText()) {
                case "STORED" -> db.update("""
                    UPDATE wq_intake_event SET stored_at=COALESCE(stored_at,now()),lease_until=NULL
                     WHERE event_id=? AND owner_id=? AND environment=?
                    """,event,owner,environment);
                case "APPLIED","REJECTED" -> {
                    boolean applied = ack.path("state").asText().equals("APPLIED");
                    db.update("""
                        UPDATE wq_intake_event SET stored_at=COALESCE(stored_at,now()),
                          applied_at=CASE WHEN ? THEN COALESCE(applied_at,now()) ELSE applied_at END,
                          failure=CASE WHEN ? THEN failure ELSE COALESCE(failure,'EVENT_REJECTED') END,lease_until=NULL,
                          payload=NULL
                         WHERE event_id=? AND owner_id=? AND environment=? AND applied_at IS NULL AND failure IS NULL
                        """,applied,applied,event,owner,environment);
                    if (applied) db.update("""
                        UPDATE wq_registration g SET availability='ACTIVE' FROM wq_intake_event e
                         WHERE e.event_id=? AND e.owner_id=? AND e.environment=? AND e.sequence=1
                           AND e.goal_id=g.goal_id AND g.availability='PENDING'
                        """,event,owner,environment);
                }
                default -> throw rejected(400,"UNKNOWN_ACK");
            }
        }
    }

    @Transactional
    public void updateRegistration(UUID owner,JsonNode result) {
        for (var item : result.path("registrations")) {
            String availability = item.path("availability").asText();
            if (!Set.of("ACTIVE","TRASH","DELETED").contains(availability)) continue;
            UUID project = item.path("projectId").isNull() || item.path("projectId").isMissingNode()
                    ? null : uuid(item.path("projectId").asText());
            db.update("""
                UPDATE wq_registration SET availability=?,project_id=?,projection_revision=?
                 WHERE owner_id=? AND environment=? AND goal_id=? AND projection_revision<?
                """,availability,project,item.path("revision").asLong(),owner,environment,
                uuid(item.path("goalId").asText()),item.path("revision").asLong());
        }
    }

    public void validateProject(UUID owner,UUID project) {
        if (project!=null && !Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM projects WHERE id=? AND user_id=?)
            """,Boolean.class,project,owner))) throw rejected(404,"PROJECT_NOT_FOUND");
    }

    private Map<String,Object> target(UUID owner,String goal,UUID bound) {
        var rows = db.queryForList("""
            SELECT goal_id,project_id,availability FROM wq_registration
             WHERE owner_id=? AND environment=? AND
               (goal_id=CAST(? AS uuid) OR display_id=?)
               AND NOT EXISTS(SELECT 1 FROM wq_intake_event e WHERE e.goal_id=wq_registration.goal_id
                    AND e.sequence=1 AND e.failure IS NOT NULL) FOR UPDATE
            """,owner,environment,goal==null?bound:goal.startsWith("WQ-")?null:uuid(goal),goal);
        if (rows.isEmpty() || !Set.of("PENDING","ACTIVE").contains(rows.getFirst().get("availability")))
            throw rejected(404,"TARGET_NOT_FOUND");
        return rows.getFirst();
    }

    private void lock(String key) {
        db.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))",key);
    }

    private JsonNode parse(String value) {
        try { return json.readTree(value); }
        catch (Exception e) { throw new IllegalStateException("Invalid stored work queue event",e); }
    }

    static UUID uuid(String value) {
        try {
            UUID id=UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) return id;
        } catch (IllegalArgumentException ignored) {}
        throw rejected(400,"INVALID_ID");
    }

    static String field(JsonNode source,String key,int limit,boolean required) {
        var node = source.path(key);
        if (node.isMissingNode() || node.isNull()) {
            if (!required) return null;
        } else if (node.isTextual() && node.asText().length()<=limit) {
            String value = node.asText().strip();
            if (!value.isEmpty()) return value;
            if (!required) return null;
        }
        throw rejected(400,"INVALID_" + key.toUpperCase(Locale.ROOT));
    }

    static AttentionException rejected(int status,String code) { return new AttentionException(status,code); }

    private static boolean approvedSource(String actor,String source) {
        return switch (actor) {
            case "CHATGPT" -> source.matches("https://chatgpt\\.com/(?:g/[^/?#]+/)?c/[A-Za-z0-9-]+");
            case "CODEX" -> source.matches("https://chatgpt\\.com/codex/(?:tasks/)?[A-Za-z0-9_-]+")
                    || source.matches("codex://threads/[0-9a-fA-F-]{36}");
            default -> false;
        };
    }

    private static void validatePayload(JsonNode payload,String actor) {
        if (payload.toString().length()>32000) throw rejected(400,"PAYLOAD_TOO_LARGE");
        var changes=payload.path("changes");
        if (!changes.isMissingNode()) {
            if (!changes.isArray() || changes.size()>50) throw rejected(400,"INVALID_CHANGES");
            for (var change:changes) {
                field(change,"name",160,true);
                field(change,"id",80,false);
                String status=field(change,"state",16,true);
                String proof=field(change,"proof",800,false);
                if (!Set.of("OPEN","DONE","FAILED","EXCLUDED","CANCELLED").contains(status)
                        || ("DONE".equals(status) && !"HUMAN".equals(actor) && proof==null))
                    throw rejected(400,"INVALID_CHECKLIST_STATE");
            }
        }
        if (payload.has("split") && !"HUMAN".equals(actor)) throw rejected(403,"HUMAN_REQUIRED");
        String status=field(payload,"initialStatus",16,false);
        if (status!=null && (!"HUMAN".equals(actor) || !Set.of("ACTIVE","QUESTION","APPROVAL","ERROR","REVIEW","WAITING","HOLD").contains(status)))
            throw rejected(400,"INVALID_INITIAL_STATUS");
        if (status!=null && Set.of("QUESTION","APPROVAL","ERROR").contains(status)) field(payload,"fact",4000,true);
    }
}
