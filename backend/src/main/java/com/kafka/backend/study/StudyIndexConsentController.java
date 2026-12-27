package com.kafka.backend.study;

import com.kafka.backend.common.CurrentUserProvider;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.kafka.backend.study.StudyException.require;

@RestController
@ConditionalOnProperty(name = "app.study-index.enabled", havingValue = "true")
public class StudyIndexConsentController {
    private final CurrentUserProvider users;
    private final LearningRecords records;
    private final UUID enrolledOwner;

    StudyIndexConsentController(CurrentUserProvider users, LearningRecords records,
            @Value("${app.study-index.owner}") UUID enrolledOwner) {
        this.users = users;
        this.records = records;
        this.enrolledOwner = enrolledOwner;
    }

    @PostMapping("/api/study/learning-sessions/{id}/index-consent")
    @Transactional
    public ResponseEntity<JsonNode> decide(@PathVariable UUID id, @RequestBody JsonNode request) {
        UUID owner = users.getCurrentUserId();
        if (!enrolledOwner.equals(owner)) throw StudyException.missing();
        LearningInput.fields(request, "expectedRevision", "approved", "includeCheckpoint");
        require(request.path("approved").isBoolean()
            && (!request.has("includeCheckpoint") || request.path("includeCheckpoint").isBoolean()));
        boolean approved = request.path("approved").asBoolean();
        require(approved || !request.path("includeCheckpoint").asBoolean());
        long expected = LearningInput.number(request, "expectedRevision");
        records.lock(owner);
        var session = records.session(owner, id);
        if (session.revision() != expected) throw StudyException.conflict();
        if (!"COMPLETED".equals(session.status()) || session.deleted()) throw StudyException.missing();
        Long checkpoint = approved && request.path("includeCheckpoint").asBoolean()
            ? records.db.queryForObject("""
                SELECT max(revision) FROM study_learning_checkpoint WHERE owner_id=? AND session_id=?
                """, Long.class, owner, id) : null;
        var prior = records.db.query("""
            SELECT session_revision, consent_revision, approved, checkpoint_revision
            FROM study_index_consent WHERE owner_id=? AND session_id=?
            """, (r, i) -> new Approval(r.getLong(1), r.getLong(2), r.getBoolean(3),
                r.getObject(4, Long.class)), owner, id).stream().findFirst().orElse(null);
        if (prior != null && !prior.approved() && approved) {
            throw new StudyException(409, "CONSENT_WITHDRAWN", "이 기록은 검색 동의가 철회되었습니다.");
        }
        long consentRevision = prior == null ? 1 : prior.revision();
        if (prior == null || prior.sessionRevision() != expected || prior.approved() != approved
                || !Objects.equals(prior.checkpoint(), checkpoint)) {
            if (prior != null) consentRevision++;
            records.db.update("""
                INSERT INTO study_index_consent
                    (owner_id,session_id,session_revision,consent_revision,approved,checkpoint_revision)
                VALUES (?,?,?,?,?,?)
                ON CONFLICT (owner_id,session_id) DO UPDATE SET session_revision=excluded.session_revision,
                    consent_revision=excluded.consent_revision, approved=excluded.approved,
                    checkpoint_revision=excluded.checkpoint_revision, decided_at=now()
                """, owner, id, expected, consentRevision, approved, checkpoint);
        }
        long seconds = records.db.queryForObject("""
            SELECT coalesce(sum(seconds),0) FROM study_learning_day WHERE owner_id=? AND session_id=?
            """, Long.class, owner, id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(LearningRecords.header(session)
            .put("indexConsent", approved).put("consentRevision", consentRevision)
            .put("effectiveSeconds", seconds).put("checkpointSelected", checkpoint != null));
    }

    private record Approval(long sessionRevision, long revision, boolean approved, Long checkpoint) {}
}
