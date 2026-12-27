
package com.kafka.backend.study;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static com.kafka.backend.study.StudyValidation.JSON;

@RestController
@Profile("dev & !prod & !hosted-dev")
@ConditionalOnProperty(name = "app.study-context.export-enabled", havingValue = "true")
class LearningContextExportController {
    private final JdbcTemplate db;
    private final byte[] expected;
    private final UUID owner;

    LearningContextExportController(JdbcTemplate db,
            @Value("${app.study-context.export-token}") String token,
            @Value("${app.dev-user-id}") UUID owner) {
        if (!token.matches("[A-Za-z0-9_-]{43,128}")) throw new IllegalArgumentException("invalid export token");
        this.db = db;
        this.expected = ("Bearer " + token).getBytes(StandardCharsets.US_ASCII);
        this.owner = owner;
    }

    @GetMapping("/api/study-context/v1/export")
    ResponseEntity<JsonNode> export(HttpServletRequest request, @RequestParam(required = false) UUID after) {
        if (!allowed(request)) return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build();
        var results = db.query("""
            SELECT q.session_id,q.revision,q.selected,s.deleted OR NOT q.approved AS removed
            FROM study_learning_context_outbox q
            JOIN study_learning_session s ON (s.owner_id,s.id)=(q.owner_id,q.session_id)
            WHERE q.owner_id=? AND (CAST(? AS uuid) IS NULL OR q.session_id>?)
              AND q.revision=s.revision AND s.status='COMPLETED'
            ORDER BY q.session_id LIMIT 11
            """, (rs, row) -> {
                boolean deleted = rs.getBoolean("removed");
                var event = deleted ? JSON.createObjectNode() : (ObjectNode) JSON.readTree(rs.getString("selected"));
                return event.put("sessionId", rs.getString("session_id"))
                    .put("revision", rs.getLong("revision")).put("deleted", deleted);
            }, owner, after, after);
        var page = JSON.createObjectNode();
        var items = page.putArray("events");
        results.stream().limit(10).forEach(items::add);
        if (results.size() > 10) page.put("nextCursor", results.get(9).path("sessionId").asString());
        else page.putNull("nextCursor");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    }

    private boolean allowed(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || header.length() != expected.length || request.getHeader("Origin") != null
                || request.getHeader("Forwarded") != null || request.getHeader("X-Forwarded-For") != null) return false;
        try {
            return InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress()
                    && MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.US_ASCII));
        } catch (java.net.UnknownHostException ex) {
            return false;
        }
    }
}
