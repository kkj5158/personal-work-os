package com.kafka.backend.study.map;

import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static com.kafka.backend.study.map.StudyMapRepository.JSON;
import static com.kafka.backend.study.map.StudyMapService.*;

final class StudyMapChanges {
    private StudyMapChanges() {}

    static ArrayNode revise(JsonNode saved, JsonNode input, ObjectNode nodes, boolean replace) {
        check(input.isArray() && input.size() <= 40);
        ObjectNode changes = JSON.createObjectNode();
        if (!replace) for (JsonNode change : saved) changes.set(change.path("id").asString(), change);
        Set<String> seen = new HashSet<>();
        for (JsonNode entry : input) {
            fields(entry, "id", "kind", "baseVersion", "title", "body", "summary", "parentId");
            String id = id(entry, "id");
            check(seen.add(id));
            String kind = text(entry, "kind", 8);
            ObjectNode old = (ObjectNode) changes.get(id);
            if (kind.equals("KEEP")) {
                changes.remove(id);
                continue;
            }
            check(Set.of("ADD", "UPDATE", "MOVE", "ARCHIVE").contains(kind));
            int expected = version(entry, "baseVersion");
            JsonNode node = nodes.path(id);
            if (old != null && old.path("baseVersion").asInt() == expected) {
                check(!kind.equals("ADD") || old.path("kind").asString().equals("ADD"));
            } else {
                check(kind.equals("ADD") == (expected == 0));
                if (expected != node.path("version").asInt() || node.path("archived").asBoolean())
                    throw conflict("원본 문서가 변경되었습니다. 현재 버전을 확인하세요.");
                old = JSON.createObjectNode().put("id", id).put("baseVersion", expected);
                if (!node.isMissingNode()) old.set("before", node);
            }
            ObjectNode change = old.deepCopy();
            String previous = change.path("kind").asString();
            if (previous.equals("ADD") && kind.equals("ARCHIVE")) {
                changes.remove(id);
                continue;
            }
            if (previous.equals("ADD")) kind = "ADD";
            if (kind.equals("ARCHIVE")) change.remove(java.util.List.of("title", "body", "summary", "parentId", "parentVersion"));
            change.put("kind", kind);
            if (entry.has("title")) change.put("title", title(entry, "title"));
            if (entry.has("body")) change.put("body", text(entry, "body", 50000));
            if (entry.has("summary")) change.put("summary", text(entry, "summary", 1000));
            if (entry.has("parentId")) {
                if (entry.get("parentId").isNull()) {
                    change.putNull("parentId");
                    change.remove("parentVersion");
                } else {
                    String parent = id(entry, "parentId");
                    change.put("parentId", parent).put("parentVersion", nodes.path(parent).path("version").asInt());
                }
            }
            check(!kind.equals("ADD") || change.has("title"));
            check(!kind.equals("ARCHIVE") || !(entry.has("title") || entry.has("body") || entry.has("summary") || entry.has("parentId")));
            changes.set(id, change);
        }
        check(changes.size() <= 40);
        ArrayNode result = JSON.createArrayNode();
        changes.forEach(result::add);
        return result;
    }

    static ObjectNode apply(ObjectNode nodes, JsonNode changes) {
        ObjectNode next = nodes.deepCopy();
        for (JsonNode change : changes) {
            String id = change.path("id").asString();
            String kind = change.path("kind").asString();
            JsonNode current = nodes.path(id);
            if (current.path("version").asInt() != change.path("baseVersion").asInt() || current.path("archived").asBoolean())
                throw conflict("원본 문서가 바뀌었습니다. 원본 유지 또는 다시 편집을 선택하세요.");
            if (change.has("parentVersion") && nodes.path(change.path("parentId").asString()).path("version").asInt() != change.path("parentVersion").asInt())
                throw conflict("상위 주제가 바뀌었습니다. 연결을 다시 선택하세요.");
            ObjectNode target = kind.equals("ADD")
                ? JSON.createObjectNode().put("id", id).put("title", "").put("body", "").put("summary", "")
                    .put("archived", false).putNull("parentId").set("referenceIds", JSON.createArrayNode())
                : (ObjectNode) current.deepCopy();
            if (kind.equals("ARCHIVE")) {
                if (!target.path("referenceIds").isEmpty() || !target.path("sessionIds").isEmpty())
                    throw conflict("자료 또는 학습 기록이 연결되어 있습니다. 원본을 유지하거나 연결을 먼저 확인하세요.");
                target.put("archived", true);
            } else {
                for (String field : Set.of("title", "body", "summary", "parentId"))
                    if (change.has(field)) target.set(field, change.get(field));
            }
            target.put("version", current.path("version").asInt() + 1);
            next.set(id, target);
        }
        validateGraph(next);
        return next;
    }

    static void validateGraph(ObjectNode nodes) {
        check(nodes.size() <= 1000 && nodes.toString().length() <= 8_000_000);
        for (Iterator<String> keys = nodes.propertyNames().iterator(); keys.hasNext();) {
            String id = keys.next();
            if (nodes.path(id).path("archived").asBoolean()) continue;
            Set<String> chain = new HashSet<>();
            for (String cursor = id; cursor != null;) {
                JsonNode node = nodes.path(cursor);
                if (!chain.add(cursor) || node.isMissingNode() || node.path("archived").asBoolean())
                    throw conflict("가지에 순환 또는 연결되지 않은 상위 주제가 있습니다.");
                cursor = node.path("parentId").asText(null);
            }
        }
    }
}
