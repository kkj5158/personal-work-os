package com.kafka.backend.study;

import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

import static com.kafka.backend.study.StudyValidation.JSON;

@Component
public class StudyMapLibrary {
    private final StudyService study;
    private final JdbcTemplate jdbc;

    StudyMapLibrary(StudyService study, JdbcTemplate jdbc) {
        this.study = study;
        this.jdbc = jdbc;
    }

    public ObjectNode catalog() {
        var owner = study.owner();
        var result = JSON.createObjectNode();
        var materials = result.putArray("materials");
        for (var record : study.records().findByOwnerIdAndKind(owner, "MATERIAL")) {
            materials.add(JSON.readTree(record.payload));
        }
        var assets = result.putArray("assets");
        for (var asset : study.assets().findByOwnerId(owner)) {
            if (!asset.purpose.equals("material") || !Set.of("READY", "ATTACHED").contains(asset.state)) continue;
            var row = study.assetMetadata(asset);
            if (asset.materialRow != null) study.records().findById(asset.materialRow)
                .filter(record -> owner.equals(record.ownerId)).ifPresent(record -> row.put("materialId", record.recordKey));
            assets.add(row);
        }
        return result.put("coachPrompt", coachPrompt());
    }

    public String coachPrompt() {
        var policies = study.records().findByOwnerIdAndKind(study.owner(), "POLICY");
        if (policies.isEmpty()) return "";
        return study.latestPolicy().path("explanation").asText().equals("intuitive") ? "직관적인 비유와 실제 사례로 설명해 주세요." : "기본 개념부터 차례로 설명해 주세요.";
    }

    public void requireAsset(UUID id) {
        var asset = study.assets().findByOwnerIdAndId(study.owner(), id).orElseThrow(StudyException::missing);
        if (!asset.purpose.equals("material") || !Set.of("READY", "ATTACHED").contains(asset.state)) throw StudyException.missing();
    }

    public void requireMaterial(String id) {
        study.records().findByOwnerIdAndKindAndRecordKey(study.owner(), "MATERIAL", id)
            .orElseThrow(StudyException::missing);
    }

    public void requireCompletedSession(UUID id) {
        boolean found = Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM study_learning_session WHERE owner_id=? AND id=? AND status='COMPLETED' AND NOT deleted)",
            Boolean.class, study.owner(), id));
        if (!found) throw StudyException.missing();
    }
}
