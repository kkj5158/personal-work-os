package com.kafka.backend.study.map;

import java.net.URI;
import java.time.Instant;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.orbit.OrbitMoneyProofFilter;
import com.kafka.backend.study.StudyMapLibrary;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import static com.kafka.backend.study.map.StudyMapRepository.JSON;

@Service
class StudyMapService {
    private final CurrentUserProvider currentUser;
    private final StudyMapRepository store;
    private final StudyMapLibrary library;

    StudyMapService(CurrentUserProvider currentUser, StudyMapRepository store, StudyMapLibrary library) {
        this.currentUser = currentUser;
        this.store = store;
        this.library = library;
    }

    ObjectNode map() {
        UUID owner = currentUser.getCurrentUserId();
        ObjectNode document = store.read(owner);
        document.set("edges", StudyMapRelations.visible(document));
        return document.put("mapId", owner.toString()).put("ownerId", owner.toString()).put("relationsEnabled", true)
            .set("drafts", JSON.valueToTree(store.drafts(owner)));
    }

    ObjectNode draft(UUID id, boolean delegated) {
        UUID owner = currentUser.getCurrentUserId();
        ObjectNode result = store.draft(owner, id);
        if (delegated) result.remove("note");
        else result.set("history", JSON.valueToTree(store.revisions(owner, id)));
        return withReviewPath(result);
    }

    ObjectNode context(UUID mapId, UUID nodeId, UUID draftId, UUID sourceSessionId, boolean coach) {
        UUID owner = currentUser.getCurrentUserId();
        checkMap(owner, mapId);
        if (sourceSessionId != null) {
            check(nodeId == null && draftId == null && !coach);
            ObjectNode draft = store.draftForSession(owner, sourceSessionId);
            ObjectNode out = JSON.createObjectNode().put("found", draft != null);
            if (draft != null) out.set("draft", withReviewPath(draft));
            return out;
        }
        check(nodeId != null || draftId != null || coach);
        ObjectNode out = JSON.createObjectNode();
        if (mapId != null) out.put("mapId", mapId.toString());
        ObjectNode document = nodeId != null || coach ? store.read(owner) : null;
        if (nodeId != null) {
            JsonNode target = active(nodes(document), nodeId.toString());
            out.set("node", target);
            String parent = target.path("parentId").asText(null);
            if (parent != null) out.set("parent", nodeLabel(nodes(document).path(parent)));
            ArrayNode children = out.putArray("children");
            for (JsonNode node : nodes(document)) {
                if (!node.path("archived").asBoolean() && nodeId.toString().equals(node.path("parentId").asText())
                    && children.size() < 40) children.add(nodeLabel(node));
            }
            ArrayNode references = out.putArray("references");
            for (JsonNode ref : target.path("referenceIds")) references.add(document.path("references").path(ref.asText()));
        }
        if (coach) {
            JsonNode versions = document.path("coach");
            if (!versions.isEmpty()) out.set("coach", versions.get(versions.size() - 1));
            else out.put("coachPrompt", library.coachPrompt());
        }
        if (draftId != null) out.set("draft", draft(draftId, true));
        return out;
    }

    ObjectNode search(String query, int limit) {
        String term = StudyMapSearch.query(query, limit);
        return StudyMapSearch.find(nodes(store.read(currentUser.getCurrentUserId())), term, limit);
    }

    private static void checkMap(UUID owner, UUID mapId) {
        if (mapId != null && !owner.equals(mapId)) throw missing();
    }

    private static ObjectNode withReviewPath(ObjectNode draft) {
        return draft.put("href", "/study/map?draft=" + draft.path("id").asText());
    }

    private static ObjectNode nodeLabel(JsonNode node) {
        return JSON.createObjectNode().put("id", node.path("id").asText()).put("title", node.path("title").asText())
            .put("version", node.path("version").asInt());
    }

    @Transactional
    public ObjectNode propose(JsonNode request, boolean delegated) {
        fields(request, "mapId", "draftId", "sourceSessionId", "operationKey", "expectedDraftRevision", "changes", "replace");
        UUID owner = currentUser.getCurrentUserId();
        checkMap(owner, request.has("mapId") ? uuid(request, "mapId") : null);
        check(!delegated || !request.has("replace"));
        UUID session = request.has("sourceSessionId") ? uuid(request, "sourceSessionId") : null;
        return operation(owner, "propose/" + delegated, request, document -> {
            UUID requestedDraft = request.hasNonNull("draftId") ? uuid(request, "draftId") : null;
            UUID id = requestedDraft == null ? UUID.randomUUID() : requestedDraft;
            int expected = version(request, "expectedDraftRevision");
            ObjectNode previous = null;
            if (requestedDraft != null) previous = editable(owner, id, expected);
            else check(expected == 0);
            if (session != null) {
                ObjectNode existing = store.draftForSession(owner, session);
                if (requestedDraft == null && existing != null) {
                    return withReviewPath(existing).put("reused", true);
                }
                if (requestedDraft != null && (existing == null || !id.toString().equals(existing.path("id").asText()))) {
                    throw conflict("수업과 초안의 연결을 변경할 수 없습니다.");
                }
                if (requestedDraft == null) store.requireCompletedSession(owner, session);
            }
            JsonNode prior = previous == null ? JSON.createArrayNode() : previous.path("changes");
            ArrayNode changes = StudyMapChanges.revise(prior, request.path("changes"), nodes(document), request.path("replace").asBoolean());
            if (session != null) StudyMapChanges.apply(nodes(document), changes);
            if (previous == null) {
                check(!changes.isEmpty());
                store.newDraft(owner, id, session);
            }
            store.revise(owner, id, expected + 1, delegated ? "ORBIT" : "WEB", changes);
            return draft(id, delegated);
        });
    }

    @Transactional
    public ObjectNode review(UUID id, String action, JsonNode request) {
        UUID owner = currentUser.getCurrentUserId();
        return operation(owner, "draft/" + id + "/" + action, request, document -> {
            int expected = version(request, "expectedDraftRevision");
            ObjectNode draft = editable(owner, id, expected);
            switch (action) {
                case "hold", "resume" -> {
                    fields(request, "operationKey", "expectedDraftRevision");
                    store.state(owner, id, action.equals("hold") ? "HELD" : "OPEN");
                }
                case "note" -> {
                    fields(request, "operationKey", "expectedDraftRevision", "note", "previousNote");
                    if (!draft.path("note").asText().equals(text(request, "previousNote", 12000)))
                        throw conflict("다른 창에서 검토 메모가 바뀌었습니다.");
                    store.note(owner, id, text(request, "note", 12000));
                }
                case "restore" -> {
                    fields(request, "operationKey", "expectedDraftRevision", "revision");
                    JsonNode old = store.revision(owner, id, version(request, "revision"));
                    store.revise(owner, id, expected + 1, "RESTORE", old);
                }
                case "apply" -> {
                    fields(request, "operationKey", "expectedDraftRevision", "confirmed");
                    check(request.path("confirmed").isBoolean() && request.path("confirmed").asBoolean()
                        && draft.path("state").asText().equals("OPEN") && !draft.path("changes").isEmpty());
                    ObjectNode previous = nodes(document);
                    ObjectNode next = StudyMapChanges.apply(previous, draft.path("changes"));
                    ObjectNode affected = JSON.createObjectNode();
                    long revision = advance(document);
                    for (JsonNode change : draft.path("changes")) {
                        String node = change.path("id").asText();
                        affected.set(node, previous.path(node).isMissingNode() ? JSON.nullNode() : previous.path(node));
                        ObjectNode updated = (ObjectNode) next.path(node);
                        updated.put("version", revision);
                        store.nodeRevision(owner, node, revision, updated);
                    }
                    document.set("nodes", next);
                    store.save(owner, document);
                    UUID application = UUID.randomUUID();
                    store.application(owner, application, id, expected, revision, affected);
                    store.state(owner, id, "APPLIED");
                    return JSON.createObjectNode().put("applicationId", application.toString()).put("draftId", id.toString())
                        .put("revision", expected).put("mapRevision", revision).put("count", affected.size());
                }
                default -> throw missing();
            }
            return draft(id, false);
        });
    }

    @Transactional
    public ObjectNode undo(UUID id, JsonNode request) {
        fields(request, "operationKey", "confirmed");
        check(request.path("confirmed").isBoolean() && request.path("confirmed").asBoolean());
        UUID owner = currentUser.getCurrentUserId();
        return operation(owner, "undo/" + id, request, document -> {
            ObjectNode application = store.application(owner, id);
            if (application.path("undone").asBoolean() || application.path("mapRevision").asLong() != document.path("revision").asLong())
                throw conflict("반영 뒤 지도가 변경되어 전체 취소할 수 없습니다.");
            ObjectNode nodes = nodes(document);
            long revision = advance(document);
            for (var entry : application.path("previousNodes").properties()) {
                String key = entry.getKey();
                if (entry.getValue().isNull()) {
                    nodes.remove(key);
                    StudyMapRelations.removeNode(document, key);
                    ((ObjectNode) document.path("positions")).remove(key);
                    store.nodeRevision(owner, key, revision, JSON.nullNode());
                } else {
                    ObjectNode restore = (ObjectNode) entry.getValue().deepCopy();
                    restore.put("version", revision);
                    nodes.set(key, restore);
                    store.nodeRevision(owner, key, revision, restore);
                }
            }
            UUID draftId = UUID.fromString(application.path("draftId").asText());
            ObjectNode draft = store.draft(owner, draftId);
            ArrayNode rebased = (ArrayNode) draft.path("changes").deepCopy();
            for (JsonNode item : rebased) {
                ObjectNode change = (ObjectNode) item;
                JsonNode current = nodes.path(change.path("id").asText());
                change.put("baseVersion", current.path("version").asInt());
                if (current.isMissingNode()) change.remove("before");
                else change.set("before", current);
                if (change.has("parentVersion"))
                    change.put("parentVersion", nodes.path(change.path("parentId").asText()).path("version").asInt());
            }
            store.save(owner, document);
            store.revise(owner, draftId, draft.path("revision").asInt() + 1, "UNDO", rebased);
            store.state(owner, draftId, "OPEN");
            store.undone(owner, id);
            return JSON.createObjectNode().put("draftId", draftId.toString()).put("mapRevision", revision);
        });
    }

    @Transactional
    public ObjectNode write(String action, JsonNode request) {
        UUID owner = currentUser.getCurrentUserId();
        return operation(owner, action, request, document -> {
            ObjectNode nodes = nodes(document);
            ObjectNode result = switch (action) {
                case "node" -> writeNode(nodes, request);
                case "position" -> position(document, request);
                case "reference" -> reference(document, request);
                case "link" -> link(owner, document, request);
                case "relation" -> StudyMapRelations.write(document, request);
                case "coach" -> coach(document, request);
                default -> throw missing();
            };
            if (action.equals("node") || action.equals("link")) {
                long revision = advance(document);
                result.put("version", revision);
                store.nodeRevision(owner, result.path("id").asText(), revision, result);
            }
            store.save(owner, document);
            return result;
        });
    }

    private ObjectNode writeNode(ObjectNode nodes, JsonNode input) {
        fields(input, "operationKey", "id", "expectedVersion", "title", "body", "summary", "parentId");
        String id = id(input, "id");
        int expected = version(input, "expectedVersion");
        JsonNode previous = nodes.path(id);
        if (previous.path("archived").asBoolean() || previous.path("version").asInt() != expected)
            throw conflict("다른 창에서 문서를 수정했습니다. 현재 내용을 확인하세요.");
        ObjectNode node = previous.isMissingNode()
            ? JSON.createObjectNode().put("id", id).put("archived", false).putNull("parentId")
                .set("referenceIds", JSON.createArrayNode())
            : (ObjectNode) previous.deepCopy();
        node.put("title", title(input, "title")).put("body", text(input, "body", 50000))
            .put("summary", text(input, "summary", 1000)).put("version", expected + 1);
        if (input.has("parentId")) {
            if (input.get("parentId").isNull()) node.putNull("parentId");
            else node.put("parentId", id(input, "parentId"));
        }
        nodes.set(id, node);
        StudyMapChanges.validateGraph(nodes);
        return node;
    }

    private ObjectNode position(ObjectNode document, JsonNode input) {
        fields(input, "operationKey", "id", "expectedVersion", "x", "y", "collapsed");
        String key = id(input, "id");
        active(nodes(document), key);
        ObjectNode positions = (ObjectNode) document.path("positions");
        int expected = version(input, "expectedVersion");
        if (positions.path(key).path("version").asInt() != expected) throw conflict("다른 창에서 위치가 바뀌었습니다.");
        double x = coordinate(input, "x"), y = coordinate(input, "y");
        check(input.path("collapsed").isBoolean());
        ObjectNode result = JSON.createObjectNode().put("id", key).put("version", expected + 1)
            .put("x", x).put("y", y).put("collapsed", input.path("collapsed").asBoolean());
        positions.set(key, result);
        return result;
    }

    private ObjectNode reference(ObjectNode document, JsonNode input) {
        fields(input, "operationKey", "title", "memo", "url", "assetId", "materialId");
        ObjectNode references = (ObjectNode) document.path("references");
        check(references.size() < 1500);
        String id = UUID.randomUUID().toString();
        ObjectNode result = JSON.createObjectNode().put("id", id).put("title", title(input, "title"))
            .put("memo", text(input, "memo", 4000));
        if (input.hasNonNull("assetId")) {
            UUID asset = uuid(input, "assetId");
            library.requireAsset(asset);
            result.put("assetId", asset.toString());
        }
        if (input.hasNonNull("materialId")) {
            String materialId = text(input, "materialId", 180);
            library.requireMaterial(materialId);
            result.put("materialId", materialId);
        }
        if (input.hasNonNull("url")) {
            String url = text(input, "url", 2000);
            check(safeUrl(url));
            result.put("url", url);
        }
        references.set(id, result);
        return result;
    }

    private ObjectNode link(UUID owner, ObjectNode document, JsonNode input) {
        fields(input, "operationKey", "id", "referenceId", "sessionId", "linked", "expectedVersion");
        ObjectNode node = active(nodes(document), id(input, "id"));
        int expected = version(input, "expectedVersion");
        if (node.path("version").asInt() != expected) throw conflict("문서 연결이 바뀌었습니다.");
        check(input.path("linked").isBoolean() && input.has("referenceId") != input.has("sessionId"));
        boolean resource = input.has("referenceId");
        String key = id(input, resource ? "referenceId" : "sessionId");
        boolean linked = input.path("linked").asBoolean();
        if (resource && !document.path("references").has(key)) throw missing();
        if (!resource && linked) store.requireCompletedSession(owner, UUID.fromString(key));
        String field = resource ? "referenceIds" : "sessionIds";
        ArrayNode ids = JSON.createArrayNode();
        for (JsonNode item : node.path(field)) if (!item.asText().equals(key)) ids.add(item);
        if (linked) ids.add(key);
        check(ids.size() <= 100);
        node.set(field, ids);
        node.put("version", expected + 1);
        return node;
    }

    private ObjectNode coach(ObjectNode document, JsonNode input) {
        fields(input, "operationKey", "expectedVersion", "prompt", "restoreVersion");
        ArrayNode versions = (ArrayNode) document.path("coach");
        int expected = version(input, "expectedVersion");
        if (versions.size() != expected) throw conflict("학습코치의 활성 버전이 바뀌었습니다.");
        String prompt;
        if (input.hasNonNull("restoreVersion")) {
            int old = version(input, "restoreVersion");
            check(old <= expected);
            prompt = old == 0 ? library.coachPrompt() : versions.get(old - 1).path("prompt").asText();
        } else prompt = text(input, "prompt", 20000);
        ObjectNode version = JSON.createObjectNode().put("version", expected + 1).put("prompt", prompt)
            .put("createdAt", Instant.now().toString());
        versions.add(version);
        return version;
    }

    ObjectNode library() { return library.catalog(); }

    ObjectNode nodeHistory(UUID id) {
        return JSON.createObjectNode().set("items", JSON.valueToTree(store.nodeHistory(currentUser.getCurrentUserId(), id)));
    }

    ObjectNode application(UUID id) { return store.application(currentUser.getCurrentUserId(), id); }

    ObjectNode applications() {
        return JSON.createObjectNode().set("items", JSON.valueToTree(store.applications(currentUser.getCurrentUserId())));
    }

    private ObjectNode editable(UUID owner, UUID id, int expected) {
        ObjectNode draft = store.draft(owner, id);
        if (draft.path("revision").asInt() != expected || draft.path("state").asText().equals("APPLIED"))
            throw conflict("검토 버전 또는 상태가 바뀌었습니다.");
        return draft;
    }

    private ObjectNode operation(UUID owner, String action, JsonNode request, Function<ObjectNode, ObjectNode> changes) {
        UUID key = uuid(request, "operationKey");
        check(request.toString().length() <= 240_000);
        ObjectNode document = store.lock(owner);
        String signature = action + "/" + OrbitMoneyProofFilter.digest(request.toString());
        ObjectNode receipt = store.receipt(owner, key, signature);
        if (receipt != null) return receipt;
        ObjectNode result = changes.apply(document);
        store.receipt(owner, key, signature, result);
        return result;
    }

    private static ObjectNode nodes(ObjectNode document) { return (ObjectNode) document.path("nodes"); }
    private static long advance(ObjectNode document) {
        long next = document.path("revision").asLong() + 1;
        document.put("revision", next);
        return next;
    }

    static ObjectNode active(ObjectNode nodes, String key) {
        JsonNode node = nodes.path(key);
        if (node.isMissingNode() || node.path("archived").asBoolean()) throw missing();
        return (ObjectNode) node;
    }

    static void fields(JsonNode object, String... allowed) {
        check(object.isObject() && Arrays.asList(allowed).containsAll(object.propertyNames()));
    }

    static String text(JsonNode object, String field, int limit) {
        JsonNode value = object.path(field);
        check(value.isString() && value.asText().length() <= limit && value.asText().indexOf(0) < 0);
        return value.asText();
    }

    static String title(JsonNode object, String field) {
        String title = text(object, field, 200).strip();
        check(!title.isEmpty());
        return title;
    }

    static String id(JsonNode object, String field) { return uuid(object, field).toString(); }
    static UUID uuid(JsonNode object, String field) {
        String value = text(object, field, 36);
        try {
            UUID id = UUID.fromString(value);
            check(id.toString().equals(value));
            return id;
        } catch (IllegalArgumentException ex) { throw invalid(); }
    }

    static int version(JsonNode object, String field) {
        JsonNode value = object.path(field);
        check(value.isIntegralNumber() && value.canConvertToInt() && value.asInt() >= 0 && value.asInt() < Integer.MAX_VALUE);
        return value.asInt();
    }

    private static double coordinate(JsonNode input, String field) {
        JsonNode value = input.path(field);
        check(value.isNumber() && Double.isFinite(value.asDouble()) && Math.abs(value.asDouble()) <= 100000);
        return value.asDouble();
    }

    static boolean safeUrl(String value) {
        try {
            URI uri = URI.create(value);
            return Set.of("https", "http").contains(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null;
        } catch (IllegalArgumentException | NullPointerException ex) { return false; }
    }

    static void check(boolean condition) { if (!condition) throw invalid(); }
    static ResponseStatusException invalid() { return new ResponseStatusException(HttpStatus.BAD_REQUEST, "스터디맵 입력을 확인하세요."); }
    static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "스터디맵 항목을 찾을 수 없습니다."); }
    static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
