
package com.kafka.backend.study;

import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static com.kafka.backend.study.StudyValidation.JSON;

@Component
class LearningContextOutbox {
    private final JdbcTemplate db;
    private final boolean enabled;

    LearningContextOutbox(JdbcTemplate db,
            @Value("${app.study-context.export-enabled:false}") boolean enabled,
            org.springframework.core.env.Environment environment,
            @Value("${spring.datasource.url:}") String datasource,
            @Value("${server.address:}") String address) {
        this.db = db;
        this.enabled = enabled;
        if (enabled && (!environment.acceptsProfiles(org.springframework.core.env.Profiles.of("dev & !prod & !hosted-dev"))
                || !address.equals("127.0.0.1")
                || !datasource.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]{2,5}/tk_pos_study_dev"))) {
            throw new IllegalArgumentException("Study export requires isolated loopback POS DEV");
        }
    }

    void register(UUID owner, LearningRecords.Session session, String action, JsonNode body, JsonNode checkpoint) {
        if (!enabled || !Set.of("finish", "complete", "update", "delete", "restore").contains(action)) return;
        var previous = db.query("""
            SELECT approved,selected FROM study_learning_context_outbox WHERE owner_id=? AND session_id=?
            """, (r, i) -> new Selection(r.getBoolean(1), JSON.readTree(r.getString(2))), owner, session.id());
        boolean explicit = body.path("indexLearningContext").asBoolean(false);
        if (!explicit && previous.isEmpty()) return;
        boolean approved = explicit || !body.has("indexLearningContext") && !body.has("summary")
                && previous.getFirst().approved();
        JsonNode selected = explicit ? evidence(session.summary(), body.path("indexDecisions"),
                body.path("indexNarrative"), checkpoint)
                : previous.getFirst().document();
        db.update("""
            INSERT INTO study_learning_context_outbox VALUES (?,?,?,?,?::jsonb)
            ON CONFLICT (owner_id,session_id) DO UPDATE SET
              revision=excluded.revision, approved=excluded.approved, selected=excluded.selected
            WHERE study_learning_context_outbox.revision<excluded.revision
            """, owner, session.id(), session.revision(), approved,
                (approved ? selected : JSON.createObjectNode()).toString());
    }

    private record Selection(boolean approved, JsonNode document) {}

    boolean enabled() {
        return enabled;
    }

    static ObjectNode evidence(JsonNode summary, JsonNode confirmed, JsonNode narrative, JsonNode checkpoint) {
        var selected = JSON.createObjectNode().put("title", summary.path("title").asString());
        selected.set("topics", summary.path("topics"));
        var items = selected.putArray("evidence");
        append(items, "summary", "summary", summary.path("summary").asString(""));
        var insights = summary.path("userInsights");
        for (int i = 0; i < insights.size(); i++) {
            append(items, "insight-" + i, "summary", insights.get(i).asString(""));
        }
        var takeaways = summary.path("keyTakeaways");
        for (int i = 0; i < takeaways.size(); i++) {
            append(items, "takeaway-" + i, "takeaway", takeaways.get(i).asString(""));
        }
        append(items, "next", "next", summary.path("nextStudyPoint").asString(""));
        append(items, "original-question", "original_question", narrative.path("originalQuestion").asString(""));
        append(items, "prior-understanding", "prior", narrative.path("priorUnderstanding").asString(""));
        append(items, "user-experience", "experience", narrative.path("userExperience").asString(""));
        append(items, "assistant-proposal", "proposal", narrative.path("assistantProposal").asString(""));
        var questions = summary.path("openQuestions");
        for (int i = 0; i < questions.size(); i++) {
            append(items, "question-" + i, "open", questions.get(i).asString(""));
        }
        if (!checkpoint.isNull()) {
            append(items, "checkpoint", "summary", checkpoint.path("summary").path("summary").asString(""));
            append(items, "checkpoint-question", "open", checkpoint.path("lastQuestion").asString(""));
        }
        for (JsonNode decision : confirmed) {
            var item = append(items, decision.path("key").asString(), "confirmed", decision.path("text").asString());
            if (item != null && decision.has("supersedes")) item.set("supersedes", decision.get("supersedes"));
        }
        return selected;
    }

    private static ObjectNode append(ArrayNode items, String key, String kind, String text) {
        if (text.isBlank()) return null;
        return items.addObject().put("key", key).put("kind", kind).put("text", text);
    }

    static void validateSelection(JsonNode body) {
        if (body.has("indexLearningContext") && !body.get("indexLearningContext").isBoolean()) {
            throw StudyException.invalid();
        }
        if (body.has("indexCheckpoint") && (!body.get("indexCheckpoint").isBoolean()
                || body.get("indexCheckpoint").asBoolean() && !body.path("indexLearningContext").asBoolean(false))) {
            throw StudyException.invalid();
        }
        if (body.has("indexNarrative")) {
            if (!body.path("indexLearningContext").asBoolean(false)) throw StudyException.invalid();
            var narrative = body.get("indexNarrative");
            String[] fields = {"originalQuestion", "priorUnderstanding", "userExperience", "assistantProposal"};
            LearningInput.fields(narrative, fields);
            for (String field : fields) {
                if (narrative.has(field)) LearningInput.string(narrative, field, 1000);
            }
        }
        if (!body.has("indexDecisions")) return;
        var decisions = body.get("indexDecisions");
        if (!body.path("indexLearningContext").asBoolean(false) || !decisions.isArray() || decisions.size() > 10) {
            throw StudyException.invalid();
        }
        var keys = new java.util.HashSet<String>();
        for (var entry : decisions) {
            LearningInput.fields(entry, "key", "text", "supersedes");
            String key = LearningInput.string(entry, "key", 80);
            if (!key.matches("decision-[a-zA-Z0-9_-]{1,64}") || !keys.add(key)) throw StudyException.invalid();
            LearningInput.string(entry, "text", 1000);
            if (entry.has("supersedes")) {
                var old = entry.get("supersedes");
                LearningInput.fields(old, "sessionId", "key");
                LearningInput.uuid(old, "sessionId");
                if (!LearningInput.string(old, "key", 80).matches("decision-[a-zA-Z0-9_-]{1,64}")) {
                    throw StudyException.invalid();
                }
            }
        }
    }
}
