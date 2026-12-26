package com.kafka.backend.study.map;

import static com.kafka.backend.study.map.StudyMapRepository.JSON;
import static com.kafka.backend.study.map.StudyMapService.*;

import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

final class StudyMapRelations {
    private StudyMapRelations() {}

    static ObjectNode visible(ObjectNode document) {
        ObjectNode result = JSON.createObjectNode();
        JsonNode nodes = document.path("nodes");
        for (var entry : document.path("edges").properties()) {
            JsonNode edge = entry.getValue();
            if (!edge.path("removed").asBoolean() && isActive(nodes, endpoint(edge, "sourceId"))
                    && isActive(nodes, endpoint(edge, "targetId"))) {
                result.set(entry.getKey(), edge);
            }
        }
        return result;
    }

    static ObjectNode write(ObjectNode document, JsonNode request) {
        String operation = text(request, "operation", 10);
        boolean create = operation.equals("create");
        boolean labelChange = create || operation.equals("rename");
        check(Set.of("create", "rename", "remove", "restore").contains(operation));
        if (create) fields(request, "operationKey", "operation", "id", "expectedVersion", "sourceId", "targetId", "label");
        else if (labelChange) fields(request, "operationKey", "operation", "id", "expectedVersion", "label");
        else fields(request, "operationKey", "operation", "id", "expectedVersion");

        String key = id(request, "id");
        int expected = version(request, "expectedVersion");
        ObjectNode edges = document.has("edges") ? (ObjectNode) document.path("edges") : JSON.createObjectNode();
        JsonNode previous = edges.path(key);
        if (!create && previous.isMissingNode()) throw missing();
        if ((create && !previous.isMissingNode()) || previous.path("version").asInt() != expected)
            throw conflict("다른 화면에서 연결이 변경되었습니다. 다시 불러오세요.");

        String source = create ? id(request, "sourceId") : endpoint(previous, "sourceId");
        String target = create ? id(request, "targetId") : endpoint(previous, "targetId");
        check(!source.equals(target));
        ObjectNode nodes = (ObjectNode) document.path("nodes");
        active(nodes, source);
        active(nodes, target);
        boolean restoring = operation.equals("restore");
        if (!create && previous.path("removed").asBoolean() != restoring)
            throw conflict("연결 상태가 변경되었습니다. 다시 불러오세요.");
        if (create || restoring) {
            for (JsonNode edge : edges) {
                if (!edge.path("removed").asBoolean() && source.equals(endpoint(edge, "sourceId"))
                        && target.equals(endpoint(edge, "targetId"))) throw conflict("이미 같은 방향의 연결이 있습니다.");
            }
        }

        String label = labelChange ? text(request, "label", 300).strip() : previous.path("label").asText();
        ObjectNode result = JSON.createObjectNode().put("id", key).put("sourceId", source).put("targetId", target)
            .put("label", label).put("version", expected + 1).put("removed", operation.equals("remove"));
        edges.set(key, result);
        document.set("edges", edges);
        return result;
    }

    static void removeNode(ObjectNode document, String key) {
        if (!(document.path("edges") instanceof ObjectNode edges)) return;
        var incident = edges.properties().stream()
            .filter(entry -> key.equals(endpoint(entry.getValue(), "sourceId")) || key.equals(endpoint(entry.getValue(), "targetId")))
            .map(java.util.Map.Entry::getKey).toList();
        edges.remove(incident);
    }

    private static String endpoint(JsonNode edge, String key) { return edge.path(key).asText(); }

    private static boolean isActive(JsonNode nodes, String id) {
        return nodes.has(id) && !nodes.path(id).path("archived").asBoolean();
    }
}
