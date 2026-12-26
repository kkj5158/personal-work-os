package com.kafka.backend.study.map;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Repository
class StudyMapRepository {
    static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcTemplate jdbc;

    StudyMapRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    ObjectNode read(UUID owner) {
        return jdbc.query("SELECT document FROM study_map WHERE owner_id = ?", (rs, n) -> object(rs.getString(1)), owner)
            .stream().findFirst().orElseGet(() -> object("""
                {"revision":0,"nodes":{},"positions":{},"references":{},"coach":[]}
                """));
    }

    ObjectNode lock(UUID owner) {
        jdbc.update("INSERT INTO study_map (owner_id) VALUES (?) ON CONFLICT DO NOTHING", owner);
        return jdbc.queryForObject("SELECT document FROM study_map WHERE owner_id = ? FOR UPDATE",
            (rs, n) -> object(rs.getString(1)), owner);
    }

    void save(UUID owner, ObjectNode document) {
        jdbc.update("UPDATE study_map SET document = ?::jsonb WHERE owner_id = ?", document.toString(), owner);
    }

    void nodeRevision(UUID owner, String id, long version, JsonNode document) {
        jdbc.update("""
            INSERT INTO study_map_node_revision (owner_id,node_id,version,document) VALUES (?,?,?,?::jsonb)
            """, owner, UUID.fromString(id), version, document.toString());
    }

    List<ObjectNode> nodeHistory(UUID owner, UUID id) {
        return jdbc.query("""
            SELECT version, document, created_at FROM study_map_node_revision
            WHERE owner_id=? AND node_id=? ORDER BY version DESC LIMIT 40
            """, (rs, n) -> JSON.createObjectNode().put("version", rs.getLong(1))
                .put("createdAt", rs.getTimestamp(3).toInstant().toString())
                .set("document", JSON.readTree(rs.getString(2))), owner, id);
    }

    ObjectNode receipt(UUID owner, UUID key, String command) {
        return jdbc.query("SELECT command, result FROM study_map_operation WHERE owner_id = ? AND operation_key = ?",
            (rs, n) -> {
                if (!command.equals(rs.getString(1))) throw StudyMapService.conflict("다른 요청에 사용한 저장 키입니다.");
                return object(rs.getString(2));
            }, owner, key).stream().findFirst().orElse(null);
    }

    void receipt(UUID owner, UUID key, String command, ObjectNode result) {
        jdbc.update("INSERT INTO study_map_operation VALUES (?, ?, ?, ?::jsonb)", owner, key, command, result.toString());
    }

    ObjectNode draft(UUID owner, UUID id) {
        return jdbc.query("""
            SELECT d.id, d.revision, d.state, d.note, d.updated_at, r.changes
              FROM study_map_draft d JOIN study_map_draft_revision r
                ON r.owner_id=d.owner_id AND r.draft_id=d.id AND r.revision=d.revision
             WHERE d.owner_id=? AND d.id=?
            """, (rs, n) -> JSON.createObjectNode()
                .put("id", rs.getString("id")).put("revision", rs.getInt("revision"))
                .put("state", rs.getString("state")).put("note", rs.getString("note"))
                .put("updatedAt", rs.getTimestamp("updated_at").toInstant().toString())
                .set("changes", JSON.readTree(rs.getString("changes"))), owner, id)
            .stream().findFirst().orElseThrow(StudyMapService::missing);
    }

    List<ObjectNode> drafts(UUID owner) {
        return jdbc.query("""
            SELECT id, revision, state, updated_at FROM study_map_draft
             WHERE owner_id = ? ORDER BY updated_at DESC, id LIMIT 100
            """, (rs, n) -> JSON.createObjectNode().put("id", rs.getString(1)).put("revision", rs.getInt(2))
                .put("state", rs.getString(3)).put("updatedAt", rs.getTimestamp(4).toInstant().toString()), owner);
    }

    List<ObjectNode> revisions(UUID owner, UUID draftId) {
        return jdbc.query("""
            SELECT revision, actor, created_at FROM study_map_draft_revision
             WHERE owner_id = ? AND draft_id = ? ORDER BY revision DESC LIMIT 200
            """, (rs, n) -> JSON.createObjectNode().put("revision", rs.getInt(1)).put("actor", rs.getString(2))
                .put("createdAt", rs.getTimestamp(3).toInstant().toString()), owner, draftId);
    }

    JsonNode revision(UUID owner, UUID draftId, int revision) {
        return jdbc.query("""
            SELECT changes FROM study_map_draft_revision WHERE owner_id = ? AND draft_id = ? AND revision = ?
            """, (rs, n) -> JSON.readTree(rs.getString(1)), owner, draftId, revision)
            .stream().findFirst().orElseThrow(StudyMapService::missing);
    }

    ObjectNode draftForSession(UUID owner, UUID session) {
        return jdbc.query("""
            SELECT id, revision, state FROM study_map_draft
             WHERE owner_id=? AND source_session_id=?
            """, (rs, n) -> JSON.createObjectNode().put("id", rs.getString("id"))
                .put("revision", rs.getInt("revision")).put("state", rs.getString("state")), owner, session)
            .stream().findFirst().orElse(null);
    }

    void requireCompletedSession(UUID owner, UUID id) {
        boolean missing = jdbc.queryForList("""
            SELECT id FROM study_learning_session
            WHERE owner_id=? AND id=? AND status='COMPLETED' AND NOT deleted
            FOR SHARE
            """, UUID.class, owner, id).isEmpty();
        if (missing) throw StudyMapService.missing();
    }

    void newDraft(UUID owner, UUID id, UUID session) {
        jdbc.update("""
            INSERT INTO study_map_draft (owner_id,id,revision,state,source_session_id) VALUES (?,?,1,'OPEN',?)
            """, owner, id, session);
    }

    void revise(UUID owner, UUID id, int revision, String actor, JsonNode changes) {
        jdbc.update("""
            INSERT INTO study_map_draft_revision (owner_id,draft_id,revision,actor,changes) VALUES (?,?,?,?,?::jsonb)
            """, owner, id, revision, actor, changes.toString());
        jdbc.update("UPDATE study_map_draft SET revision=?, updated_at=now() WHERE owner_id=? AND id=?",
            revision, owner, id);
    }

    void state(UUID owner, UUID id, String state) {
        jdbc.update("UPDATE study_map_draft SET state=?, updated_at=now() WHERE owner_id=? AND id=?", state, owner, id);
    }

    void note(UUID owner, UUID id, String note) {
        jdbc.update("UPDATE study_map_draft SET note=?, updated_at=now() WHERE owner_id=? AND id=?", note, owner, id);
    }

    void application(UUID owner, UUID id, UUID draft, int revision, long mapRevision, ObjectNode previousNodes) {
        jdbc.update("""
            INSERT INTO study_map_application (owner_id,id,draft_id,draft_revision,map_revision,previous_nodes)
            VALUES (?,?,?,?,?,?::jsonb)
            """, owner, id, draft, revision, mapRevision, previousNodes.toString());
    }

    List<ObjectNode> applications(UUID owner) {
        return jdbc.query("""
            SELECT id, draft_id, draft_revision, map_revision, applied_at, undone_at FROM study_map_application
             WHERE owner_id=? ORDER BY applied_at DESC, id LIMIT 100
            """, (rs, n) -> JSON.createObjectNode().put("id", rs.getString(1)).put("draftId", rs.getString(2))
                .put("revision", rs.getInt(3)).put("mapRevision", rs.getLong(4))
                .put("appliedAt", rs.getTimestamp(5).toInstant().toString()).put("undone", rs.getTimestamp(6) != null), owner);
    }

    ObjectNode application(UUID owner, UUID id) {
        return jdbc.query("""
            SELECT draft_id, draft_revision, map_revision, previous_nodes, undone_at
              FROM study_map_application WHERE owner_id=? AND id=?
            """, (rs, n) -> JSON.createObjectNode().put("draftId", rs.getString(1)).put("revision", rs.getInt(2))
                .put("mapRevision", rs.getLong(3)).put("undone", rs.getTimestamp(5) != null)
                .set("previousNodes", JSON.readTree(rs.getString(4))), owner, id)
            .stream().findFirst().orElseThrow(StudyMapService::missing);
    }

    void undone(UUID owner, UUID id) {
        jdbc.update("UPDATE study_map_application SET undone_at=now() WHERE owner_id=? AND id=?", owner, id);
    }

    private static ObjectNode object(String text) { return (ObjectNode) JSON.readTree(text); }
}
