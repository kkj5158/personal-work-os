package com.kafka.backend.study.map;

import com.kafka.backend.study.StudyMapLibrary;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.node.ObjectNode;

import static com.kafka.backend.study.map.StudyMapRepository.JSON;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "STUDY_TEST_DB", matches = "jdbc:postgresql://127\\.0\\.0\\.1:55452/postgres")
class StudyMapAutomaticPostgresTest {
    private final UUID owner = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private final ThreadLocal<UUID> user = ThreadLocal.withInitial(() -> owner);
    private JdbcTemplate db;
    private TransactionTemplate transaction;
    private StudyMapService maps;
    private StudyMapRepository repository;

    @BeforeEach void setup() throws Exception {
        var data = new DriverManagerDataSource(System.getenv("STUDY_TEST_DB") + "?currentSchema=auto_map_test,public",
            "study_test", "");
        db = new JdbcTemplate(data);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(data));
        db.execute("""
            CREATE SCHEMA IF NOT EXISTS auth;
            CREATE TABLE IF NOT EXISTS auth.users(id uuid PRIMARY KEY);
            """);
        db.update("INSERT INTO auth.users VALUES (?), (?)", owner, other);
        db.execute("DROP SCHEMA IF EXISTS auto_map_test CASCADE");
        db.execute("CREATE SCHEMA auto_map_test");
        for (String migration : List.of("V135__study_conversation_log", "V157__study_map", "V160__study_map_draft_session")) {
            db.execute(Files.readString(Path.of("src/main/resources/db/migration", migration + ".sql")));
        }
        StudyMapLibrary library = mock(StudyMapLibrary.class);
        when(library.coachPrompt()).thenReturn("Synthetic private coach");
        repository = new StudyMapRepository(db);
        maps = new StudyMapService(user::get, repository, library);
    }

    @Test void emptySearchAndInvalidSelectorsDoNotCreateAMap() throws Exception {
        assertThat(maps.search("합성", 8).path("items").size()).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM study_map", Integer.class)).isZero();
        var mockMvc = MockMvcBuilders.standaloneSetup(new StudyMapController(maps)).build();
        for (String mapId : List.of("", "null", "invalid")) {
            mockMvc.perform(get("/api/study/map/context").param("mapId", mapId).param("coach", "true"))
                .andExpect(status().isBadRequest());
        }
        mockMvc.perform(get("/api/study/map/context")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/study/map/context").param("mapId", other.toString()).param("coach", "true"))
            .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/study/map/context").param("sourceSessionId", UUID.randomUUID().toString())
            .param("coach", "true")).andExpect(status().isBadRequest());
        assertThat(maps.context(null, null, null, null, true).has("mapId")).isFalse();
        assertThat(maps.context(owner, null, null, null, true).path("mapId").asText()).isEqualTo(owner.toString());
    }

    @Test void searchRanksNormalizedTitlesAndKeepsPrivateFieldsOut() {
        UUID firstRoot = node("A root", "", null);
        UUID secondRoot = node("B root", "", null);
        UUID first = node("도구   MCP", "", firstRoot);
        node("도구 MCP", "", secondRoot);
        node("도구 MCP 확장", "", null);
        node("요약만", "도구 mcp 사례", null);
        UUID archived = node("도구 MCP", "", null);
        var archive = command().put("expectedDraftRevision", 0);
        archive.putArray("changes").addObject().put("id", archived.toString()).put("kind", "ARCHIVE")
            .put("baseVersion", repository.read(owner).path("nodes").path(archived.toString()).path("version").asInt());
        var archiveId = UUID.fromString(propose(archive).path("id").asText());
        tx(() -> maps.review(archiveId, "apply", command().put("expectedDraftRevision", 1).put("confirmed", true)));
        var subset = maps.search("  도구　ｍＣｐ ", 1);
        assertThat(subset.path("exactTitleCount").asInt()).isEqualTo(2);
        assertThat(subset.path("truncated").asBoolean()).isTrue();
        assertThat(subset.at("/items/0/id").asText()).isEqualTo(first.toString());
        assertThat(subset.at("/items/0/parentPath/0").asText()).isEqualTo("A root");
        var all = maps.search("도구 mcp", 8);
        assertThat(all.path("items").size()).isEqualTo(4);
        assertThat(all.at("/items/2/matchKind").asText()).isEqualTo("PARTIAL_TITLE");
        assertThat(all.at("/items/3/matchKind").asText()).isEqualTo("SUMMARY");
        assertThat(all.toString()).doesNotContain("private", "summary", "coach", "ownerId", archived.toString());
        assertThat(maps.context(null, first, null, null, false).has("coachPrompt")).isFalse();
        user.set(other);
        assertThat(maps.search("도구", 8).path("items").size()).isZero();
        assertThatThrownBy(() -> maps.context(null, first, null, null, false))
            .isInstanceOf(ResponseStatusException.class);
    }

    @Test void proposalRequiresOwnedCompletedSessionAndPreservesLegacyRequests() {
        for (UUID session : List.of(session(owner, "ACTIVE", false), session(owner, "COMPLETED", true),
            session(other, "COMPLETED", false))) {
            assertThatThrownBy(() -> propose(proposal(session))).isInstanceOf(ResponseStatusException.class);
            assertThat(maps.context(null, null, null, session, false).path("found").asBoolean()).isFalse();
        }
        assertThat(db.queryForObject("SELECT count(*) FROM study_map", Integer.class)).isZero();
        assertThatThrownBy(() -> propose(proposal(null).putNull("mapId"))).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> propose(proposal(null).put("mapId", other.toString())))
            .isInstanceOf(ResponseStatusException.class);
        var request = proposal(null).put("mapId", owner.toString());
        assertThat(propose(request)).isEqualTo(propose(request));
    }

    @Test void concurrentCallsAndLostResponsesReuseOneDraftAndNeverApply() throws Exception {
        UUID session = session(owner, "COMPLETED", false);
        ObjectNode original = proposal(session);
        var before = repository.read(owner);
        try (var pool = Executors.newFixedThreadPool(6)) {
            List<Callable<ObjectNode>> pending = IntStream.range(0, 10)
                .mapToObj(i -> (Callable<ObjectNode>) () -> propose(i % 2 == 0 ? original : proposal(session))).toList();
            var responses = pool.invokeAll(pending);
            String draftId = responses.getFirst().get().path("id").asText();
            for (var response : responses) assertThat(response.get().path("id").asText()).isEqualTo(draftId);
            assertThat(db.queryForObject("SELECT count(*) FROM study_map_draft", Integer.class)).isEqualTo(1);
            assertThat(repository.read(owner)).isEqualTo(before);
        }
        var receipt = propose(original);
        var lookup = maps.context(null, null, null, session, false);
        assertThat(lookup.at("/draft/id").asText()).isEqualTo(receipt.path("id").asText());
        assertThat(lookup.at("/draft/revision").asInt()).isEqualTo(1);
        assertThat(lookup.at("/draft/changes").isMissingNode()).isTrue();
        var revisedBody = original.deepCopy();
        ((ObjectNode) revisedBody.path("changes").get(0)).put("title", "Another body with the same key");
        assertThatThrownBy(() -> propose(revisedBody)).isInstanceOf(ResponseStatusException.class)
            .hasMessageContaining("409");
        user.set(other);
        assertThat(maps.context(null, null, null, session, false).path("found").asBoolean()).isFalse();
    }

    @Test void heldDraftReuseAndRevisionRespectWebReviewAndPrivacy() {
        UUID session = session(owner, "COMPLETED", false);
        var draft = propose(proposal(session));
        var id = UUID.fromString(draft.path("id").asText());
        tx(() -> maps.review(id, "note", command().put("expectedDraftRevision", 1)
            .put("note", "private review note").put("previousNote", "")));
        tx(() -> maps.review(id, "hold", command().put("expectedDraftRevision", 1)));
        var reused = propose(proposal(session));
        assertThat(reused.path("state").asText()).isEqualTo("HELD");
        assertThat(reused.path("reused").asBoolean()).isTrue();
        assertThat(maps.context(null, null, id, null, false).toString()).doesNotContain("private review note");
        assertThat(maps.draft(id, false).path("note").asText()).isEqualTo("private review note");
        var edit = proposal(session).put("draftId", id.toString()).put("expectedDraftRevision", 1);
        assertThat(propose(edit).path("revision").asInt()).isEqualTo(2);
        var stale = edit.deepCopy().put("operationKey", UUID.randomUUID().toString());
        assertThatThrownBy(() -> propose(stale)).isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        assertThat(repository.read(owner).path("revision").asInt()).isZero();
    }

    @Test void sevenNodeDraftChangesTheMapOnlyAfterSpecificWebConfirmation() {
        UUID existing = node("Existing", "", null);
        ObjectNode request = proposal(session(owner, "COMPLETED", false));
        String root = request.withArray("changes").get(0).path("id").asText();
        for (int i = 1; i < 7; i++) {
            request.withArray("changes").addObject().put("id", UUID.randomUUID().toString()).put("baseVersion", 0)
                .put("kind", "ADD").put("parentId", root).put("title", "Synthetic child " + i);
        }
        ObjectNode before = repository.read(owner);
        var proposed = propose(request);
        var id = UUID.fromString(proposed.path("id").asText());
        assertThat(proposed.path("changes").size()).isEqualTo(7);
        assertThat(repository.read(owner)).isEqualTo(before);
        tx(() -> maps.review(id, "apply", command().put("expectedDraftRevision", 1).put("confirmed", true)));
        ObjectNode after = repository.read(owner);
        assertThat(after.path("nodes").size()).isEqualTo(8);
        assertThat(after.path("nodes").path(existing.toString())).isEqualTo(before.path("nodes").path(existing.toString()));
        assertThat(propose(proposal(UUID.fromString(request.path("sourceSessionId").asText()))).path("state").asText())
            .isEqualTo("APPLIED");
    }

    @Test void sessionDraftsRejectBrokenParentGraphsBeforeSaving() {
        UUID session = session(owner, "COMPLETED", false);
        var request = proposal(session);
        var root = (ObjectNode) request.path("changes").get(0);
        root.put("parentId", UUID.randomUUID().toString());
        assertThatThrownBy(() -> propose(request)).isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        root.put("parentId", root.path("id").asText());
        assertThatThrownBy(() -> propose(request)).isInstanceOf(ResponseStatusException.class).hasMessageContaining("409");
        assertThat(maps.context(null, null, null, session, false).path("found").asBoolean()).isFalse();
        assertThat(repository.read(owner).path("revision").asInt()).isZero();
    }

    @Test void relationsKeepOneDirectedEdgePerPairAndPreserveThirtySixNodes() throws Exception {
        UUID a = node("Synthetic A", "", null), b = node("Synthetic B", "", a), c = node("Synthetic C", "", null);
        for (int i = 3; i < 36; i++) node("Synthetic " + i, "", null);
        var before = repository.read(owner);
        assertThat(before.has("edges")).isFalse();
        assertThat(maps.map().path("edges").size()).isZero();
        var ab = relation(a, b);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var receipts = executor.invokeAll(List.<Callable<ObjectNode>>of(
                () -> writeRelation(ab), () -> writeRelation(ab.deepCopy())));
            assertThat(receipts.get(0).get()).isEqualTo(receipts.get(1).get());
        }
        writeRelation(relation(a, c));
        writeRelation(relation(b, c));
        writeRelation(relation(c, a));
        assertThat(maps.map().path("edges").size()).isEqualTo(4);
        assertThat(maps.map().path("nodes")).isEqualTo(before.path("nodes"));
        assertThatThrownBy(() -> writeRelation(relation(a, b))).hasMessageContaining("409");
        assertThatThrownBy(() -> writeRelation(relation(a, a))).hasMessageContaining("400");
        assertThatThrownBy(() -> writeRelation(ab.deepCopy().put("label", "Changed request"))).hasMessageContaining("409");

        String edgeId = ab.path("id").asText();
        var rename = relationEdit(edgeId, "rename", 1).put("label", "Revised relation");
        assertThat(writeRelation(rename).path("label").asText()).isEqualTo("Revised relation");
        assertThatThrownBy(() -> writeRelation(relationEdit(edgeId, "remove", 1))).hasMessageContaining("409");
        assertThat(writeRelation(relationEdit(edgeId, "remove", 2)).path("removed").asBoolean()).isTrue();
        assertThat(maps.map().path("edges").has(edgeId)).isFalse();
        assertThat(writeRelation(relationEdit(edgeId, "restore", 3)).path("version").asInt()).isEqualTo(4);
        var renameNode = command().put("id", b.toString()).put("expectedVersion", 2)
            .put("title", "Renamed B").put("body", "private body").put("summary", "");
        tx(() -> maps.write("node", renameNode));
        assertThat(maps.map().path("edges").path(edgeId).path("targetId").asText()).isEqualTo(b.toString());

        user.set(other);
        UUID foreign = node("Other owner", "", null);
        assertThat(maps.map().path("edges").size()).isZero();
        assertThatThrownBy(() -> writeRelation(relationEdit(edgeId, "remove", 4))).hasMessageContaining("404");
        user.set(owner);
        assertThatThrownBy(() -> writeRelation(relation(a, foreign))).hasMessageContaining("404");
        assertThat(StudyMapRoutes.delegated("POST", "/api/study/map/commands/relation")).isFalse();
    }

    @Test void relationsHideWhileArchivedAndLoseNoEdgesWhenUndoRestoresAnEndpoint() {
        UUID a = node("Synthetic root", "", null), b = node("Synthetic endpoint", "", null);
        var ab = relation(a, b);
        writeRelation(ab);
        var archive = command().put("expectedDraftRevision", 0);
        archive.putArray("changes").addObject().put("id", b.toString()).put("kind", "ARCHIVE").put("baseVersion", 2);
        var archiveId = UUID.fromString(propose(archive).path("id").asText());
        var application = apply(archiveId);
        assertThat(maps.map().path("edges").size()).isZero();
        assertThatThrownBy(() -> writeRelation(relation(a, b))).hasMessageContaining("404");
        undoApplication(application);
        assertThat(maps.map().path("edges").has(ab.path("id").asText())).isTrue();

        var draft = proposal(null);
        UUID newNode = UUID.fromString(draft.path("changes").get(0).path("id").asText());
        var newDraftId = UUID.fromString(propose(draft).path("id").asText());
        assertThatThrownBy(() -> writeRelation(relation(a, newNode))).hasMessageContaining("404");
        var newApplication = apply(newDraftId);
        var newEdge = relation(a, newNode);
        writeRelation(newEdge);
        undoApplication(newApplication);
        assertThat(repository.read(owner).path("edges").has(newEdge.path("id").asText())).isFalse();
        assertThat(maps.map().path("edges").has(ab.path("id").asText())).isTrue();
    }

    private ObjectNode relation(UUID source, UUID target) {
        return relationEdit(UUID.randomUUID().toString(), "create", 0)
            .put("sourceId", source.toString()).put("targetId", target.toString()).put("label", "");
    }

    private ObjectNode relationEdit(String id, String operation, int version) {
        return command().put("id", id).put("operation", operation).put("expectedVersion", version);
    }

    private ObjectNode writeRelation(ObjectNode request) {
        return tx(() -> maps.write("relation", request));
    }

    private UUID apply(UUID draftId) {
        var result = tx(() -> maps.review(draftId, "apply", command().put("expectedDraftRevision", 1).put("confirmed", true)));
        return UUID.fromString(result.path("applicationId").asText());
    }

    private void undoApplication(UUID application) {
        tx(() -> maps.undo(application, command().put("confirmed", true)));
    }

    private UUID session(UUID owner, String status, boolean deleted) {
        UUID id = UUID.randomUUID();
        boolean complete = status.equals("COMPLETED");
        db.update("""
            INSERT INTO study_learning_session
              (id, owner_id, status, source, started, ended, effective_start, effective_end, deleted, provenance)
            VALUES (?, ?, ?, 'WEB', 10, ?, 10, ?, ?, 'fixture')
            """, id, owner, status, complete ? 20L : null, complete ? 20L : null, deleted);
        return id;
    }

    private UUID node(String title, String summary, UUID parent) {
        UUID id = UUID.randomUUID();
        var body = command().put("id", id.toString()).put("title", title).put("summary", summary)
            .put("body", "private body").put("expectedVersion", 0);
        if (parent != null) body.put("parentId", parent.toString());
        tx(() -> maps.write("node", body));
        return id;
    }

    private ObjectNode command() {
        return JSON.createObjectNode().put("operationKey", UUID.randomUUID().toString());
    }

    private ObjectNode proposal(UUID session) {
        var request = command().put("expectedDraftRevision", 0);
        if (session != null) request.put("sourceSessionId", session.toString());
        request.putArray("changes").addObject().put("id", UUID.randomUUID().toString()).put("baseVersion", 0)
            .put("kind", "ADD").put("title", "Synthetic root");
        return request;
    }

    private ObjectNode propose(ObjectNode body) {
        return tx(() -> maps.propose(body, true));
    }

    private ObjectNode tx(java.util.function.Supplier<ObjectNode> action) {
        return transaction.execute(status -> action.get());
    }
}
