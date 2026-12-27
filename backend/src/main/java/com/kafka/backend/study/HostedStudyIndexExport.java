package com.kafka.backend.study;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.kafka.backend.study.StudyValidation.JSON;

@RestController
@RequestMapping("/api/study-context/v1/export")
@ConditionalOnProperty(name = "app.study-index.enabled", havingValue = "true")
class HostedStudyIndexExport {
    private static final String JOIN = """
        FROM study_index_consent c
        JOIN study_learning_session s ON (s.owner_id,s.id)=(c.owner_id,c.session_id)
        """;
    private static final String VALID = """
        (c.approved AND c.session_revision=s.revision AND NOT s.deleted AND s.status='COMPLETED')
        """;
    private final JdbcTemplate db;
    private final UUID owner;
    private final UUID device;
    private final String extractToken;
    private final String stampToken;

    HostedStudyIndexExport(JdbcTemplate db, @Value("${app.study-index.owner}") UUID owner,
            @Value("${app.study-index.device}") UUID device,
            @Value("${app.study-index.export-token}") String extractToken,
            @Value("${app.study-index.stamp-token}") String stampToken) {
        if (!extractToken.matches("[A-Za-z0-9_-]{43,128}") || !stampToken.matches("[A-Za-z0-9_-]{43,128}")
                || extractToken.equals(stampToken)) throw new IllegalArgumentException("invalid study export roles");
        this.db = db;
        this.owner = owner;
        this.device = device;
        this.extractToken = extractToken;
        this.stampToken = stampToken;
    }

    @GetMapping
    ResponseEntity<JsonNode> export(HttpServletRequest request, @RequestParam(required=false) UUID after) {
        if (!allowed(request, extractToken)) return deny();
        var rows = db.query("""
            SELECT s.id,s.revision,c.consent_revision, %s AS valid,
                CASE WHEN %s THEN s.summary END AS selected,
                CASE WHEN %s THEN cp.payload END AS checkpoint
            %s
            LEFT JOIN study_learning_checkpoint cp
                ON (cp.owner_id,cp.session_id,cp.revision)=(c.owner_id,c.session_id,c.checkpoint_revision)
            WHERE c.owner_id=? AND (CAST(? AS uuid) IS NULL OR c.session_id>?)
            ORDER BY c.session_id LIMIT 11
            """.formatted(VALID, VALID, VALID, JOIN), (rs, i) -> {
            boolean active = rs.getBoolean("valid");
            String checkpoint = rs.getString("checkpoint");
            var row = active ? LearningContextOutbox.evidence(JSON.readTree(rs.getString("selected")),
                JSON.nullNode(), JSON.nullNode(), checkpoint == null ? JSON.nullNode() : JSON.readTree(checkpoint))
                : JSON.createObjectNode();
            long revision = rs.getLong("revision");
            return row.put("sessionId", rs.getString("id")).put("revision", revision)
                .put("sequence", Math.addExact(revision, rs.getLong("consent_revision"))).put("deleted", !active);
        }, owner, after, after);
        var page = JSON.createObjectNode();
        var events = page.putArray("events");
        rows.stream().limit(10).forEach(events::add);
        if (rows.size() > 10) page.put("nextCursor", rows.get(9).path("sessionId").asString());
        else page.putNull("nextCursor");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    }

    @GetMapping("/stamp")
    ResponseEntity<JsonNode> stamp(HttpServletRequest request) {
        if (!allowed(request, extractToken) && !allowed(request, stampToken)) return deny();
        String stamp = db.queryForObject("""
            SELECT encode(sha256(convert_to(coalesce(string_agg(
              s.id::text||':'||s.revision::text||':'||c.consent_revision::text||':'||(%s)::text,
              ',' ORDER BY s.id),''),'UTF8')),'hex')
            %s WHERE c.owner_id=?
            """.formatted(VALID, JOIN), String.class, owner);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(JSON.createObjectNode().put("owner", owner.toString()).put("stamp", stamp));
    }

    private boolean allowed(HttpServletRequest request, String token) {
        String expected = "Bearer " + token;
        String actual = request.getHeader("Authorization");
        return device.toString().equals(request.getHeader("X-Study-Device"))
            && request.getHeader("Origin") == null && actual != null && actual.length() == expected.length()
            && MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), actual.getBytes(StandardCharsets.US_ASCII));
    }

    private ResponseEntity<JsonNode> deny() {
        return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build();
    }
}
