package com.kafka.backend.log;

import static org.assertj.core.api.Assertions.*;

import com.kafka.backend.shareddesk.storage.*;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;

@EnabledIfEnvironmentVariable(
    named = "LOG_TEST_DB",
    matches = "jdbc:postgresql://127\\.0\\.0\\.1:55453/postgres")
class LogPostgresTest {
  static final UUID OWNER = UUID.fromString("a1070000-0000-4000-8000-000000000001"),
      OTHER = UUID.fromString("a1070000-0000-4000-8000-000000000002");
  final ThreadLocal<UUID> current = ThreadLocal.withInitial(() -> OWNER);
  JdbcTemplate db;
  LogService s;
  TestObjects objects;
  String database;
  DriverManagerDataSource source;

  @BeforeEach
  void setup(TestInfo info) throws Exception {
    database = "log_test_" + UUID.randomUUID().toString().replace("-", "");
    admin().execute("create database " + database);
    source = new DriverManagerDataSource(System.getenv("LOG_TEST_DB").replaceFirst("/postgres$", "/" + database), "log_test", "");
    db = new JdbcTemplate(source);
    db.execute("""
        create schema auth;
        create table auth.users(id uuid primary key);
        create table journal_media(id uuid primary key,diet_owner_id uuid,mime_type text,data bytea);
        """);
    migrate("V108__log_v4.sql");
    migrate("V114__log_multi_image_attachments.sql");
    migrate("V137__diet_presentation.sql");
    migrate("V139__diet_log_namespace.sql");
    migrate("V140__diet_threads.sql");
    String testName = info.getTestMethod().orElseThrow().getName();
    if (!testName.equals("sharedMigrationPreservesAllThreeLegacyIdentities")) {
      migrate("V141__shared_pos_profiles.sql");
      if (!testName.equals("legacyPostAndItsActionsAndAttachmentsSurviveOrderedContinuations")) {
        migrate("V144__log_thread_continuations.sql");
      }
      migrate("V145__log_shared_journal_cutover.sql");
      if (!testName.equals("legacyPostAndItsActionsAndAttachmentsSurviveOrderedContinuations")) {
        migrate("V146__log_thread_composition_and_profile_order.sql");
        migrate("V146_1__log_entry_profiles.sql");
      }
    }
    objects = new TestObjects();
    s =
        new LogService(
            db, current::get, new LogStorage(objects), new DataSourceTransactionManager(source));
  }

  private JdbcTemplate admin() {
    return new JdbcTemplate(new DriverManagerDataSource(System.getenv("LOG_TEST_DB"), "log_test", ""));
  }

  private void migrate(String file) throws IOException {
    db.execute(Files.readString(Path.of("src/main/resources/db/migration", file)));
  }

  @AfterEach
  void cleanup() {
    current.remove();
    if (database != null) admin().execute("drop database if exists " + database);
  }

  Map<String, Object> profile(String handle) {
    return s.createProfile(
        Map.of("id", UUID.randomUUID(), "name", handle, "handle", handle, "bio", "line1\nline2"));
  }

  UUID id(Map<String, Object> r) {
    return (UUID) r.get("id");
  }

  Map<String, Object> post(UUID p, String text) {
    return s.createPost(p, Map.of("id", UUID.randomUUID(), "text", text));
  }

  void denied(Runnable call, int code) {
    assertThatThrownBy(call::run)
        .isInstanceOfSatisfying(LogException.class, e -> assertThat(e.status).isEqualTo(code));
  }

  @Test
  void emptyReadDoesNotSeedOrWrite() {
    assertThat((List<?>) s.state().get("profiles")).isEmpty();
    assertThat(s.state().get("entryProfiles")).isEqualTo(new LogService.EntryProfiles(OWNER, 0, Map.of()));
    assertThat(db.queryForObject("select count(*) from log_workspaces", Integer.class)).isZero();
  }

  @Test
  void entryProfilesAreSharedAcrossScopesIndependentOfActiveProfileAndRevisionChecked() {
    UUID a = id(profile("entry_a")), b = id(profile("entry_b"));
    var initial = Map.<String, Object>of("revision", 0, "changes", Map.of("STUDY", a, "MONEY", b, "TRAINING", a));
    var saved = s.updateEntryProfiles(initial);
    assertThat(saved).isEqualTo(new LogService.EntryProfiles(OWNER, 1, Map.of("STUDY", a, "MONEY", b, "TRAINING", a)));
    assertThat(s.updateEntryProfiles(initial)).isEqualTo(saved);
    assertThat(s.dietScope().state().get("entryProfiles")).isEqualTo(saved);
    Object active = s.state().get("activeProfileId");
    denied(() -> s.updateEntryProfiles(Map.of("revision", 0, "changes", Map.of("WORK", a))), 409);

    Map<String, UUID> changes = new LinkedHashMap<>();
    changes.put("STUDY", null);
    changes.put("DIET", b);
    var updated = s.updateEntryProfiles(Map.of("revision", 1, "changes", changes));
    assertThat(updated.selections()).containsExactlyInAnyOrderEntriesOf(Map.of("MONEY", b, "TRAINING", a, "DIET", b));
    assertThat(s.state().get("activeProfileId")).isEqualTo(active);
  }

  @Test
  void invalidEntrySelectionIsAtomicAndDeletionCannotReviveIt() {
    UUID a = id(profile("owned_a")), b = id(profile("owned_b"));
    current.set(OTHER);
    UUID foreign = id(profile("foreign"));
    assertThat(s.state().get("entryProfiles")).isEqualTo(new LogService.EntryProfiles(OTHER, 0, Map.of()));
    current.set(OWNER);
    denied(() -> s.updateEntryProfiles(Map.of("revision", 0, "changes", Map.of("BLOG", a, "WORK", foreign))), 404);
    denied(() -> s.updateEntryProfiles(Map.of("revision", 0, "changes", Map.of("/blog", a))), 400);
    assertThat(s.state().get("entryProfiles")).isEqualTo(new LogService.EntryProfiles(OWNER, 0, Map.of()));
    s.updateEntryProfiles(Map.of("revision", 0, "changes", Map.of("BLOG", a, "WORK", b)));
    s.deleteProfile(a, Map.of("revision", 1, "confirm", true));
    db.update("update public.log_profiles set deleted_at=null where owner_id=? and id=?", OWNER, a);
    assertThat(s.state().get("entryProfiles")).isEqualTo(new LogService.EntryProfiles(OWNER, 2, Map.of("WORK", b)));
  }

  @Test
  void publishesOneAtomicGroupAndReplaysWithoutConsumingANewerDraft() {
    assertThat(activateShared()).isTrue();
    UUID profile = id(profile("thread_fixture")), root = UUID.randomUUID();
    var diet = s.dietScope();
    var draft = diet.saveDraft(profile, Map.of("revision", 1, "text", "A", "parts", List.of("B", "C", "")));
    assertThat(draft).containsEntry("parts", List.of("B", "C", ""));
    assertThat(s.draft(profile)).containsEntry("parts", List.of());
    var request = Map.<String,Object>of("id", root, "text", "A", "parts", List.of("B", "C"),
        "draftRevision", draft.get("revision"));
    denied(() -> diet.saveDraft(profile, Map.of("revision", draft.get("revision"), "text", "legacy edit")), 409);
    denied(() -> diet.createPost(profile, Map.of("id", root, "text", "legacy publish",
        "draftRevision", draft.get("revision"))), 409);
    // The second insert fails after the root and first continuation were written.
    db.execute("alter table public.log_posts add constraint synthetic_failure check (text <> 'C')");
    assertThatThrownBy(() -> diet.createPost(profile, request))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    assertThat(diet.draft(profile)).isEqualTo(draft);
    assertThat(s.feed(profile, "threads", "", 0, 10)).containsEntry("total", 0);
    db.execute("alter table public.log_posts drop constraint synthetic_failure");
    diet.createPost(profile, request);
    assertThat(threadTexts(profile, root)).containsExactly("A", "B", "C");
    assertThat(s.groupedFeed(profile, 0, 10)).isEqualTo(diet.groupedFeed(profile, 0, 10));
    var newer = diet.saveDraft(profile, Map.of("revision", diet.draft(profile).get("revision"), "text", "new draft"));
    assertThat(id(diet.createPost(profile, request))).isEqualTo(root);
    var changed = new HashMap<>(request);
    changed.put("parts", List.of("C", "B"));
    denied(() -> diet.createPost(profile, changed), 409);
    assertThat(diet.draft(profile)).isEqualTo(newer);
    diet.deletePost(profile, root, Map.of("revision", 1, "confirm", true));
    denied(() -> diet.createPost(profile, request), 409);
    assertThat(diet.draft(profile)).isEqualTo(newer);
    assertThat(s.feed(profile, "threads", "", 0, 10)).containsEntry("total", 2);
  }

  @SuppressWarnings("unchecked")
  private List<Map<String, Object>> groups(Map<String, Object> feed) {
    return (List<Map<String, Object>>) feed.get("groups");
  }

  @Test
  void groupedPagingKeepsVisibleMembersAndFiltersByPostOnLegacyLists() {
    UUID profile = id(profile("group_feed")), other = id(profile("other_feed"));
    UUID root = id(post(profile, "root"));
    var parts = java.util.stream.IntStream.range(0, 20).mapToObj(i -> "part " + i).toList();
    s.appendThread(profile, root, Map.of("requestId", UUID.randomUUID(), "parts", parts));
    for (int i = 0; i < 6; i++) post(profile, "singleton " + i);
    UUID member = db.queryForObject("select id from log_posts where thread_root_id=? and thread_position=1", UUID.class, root);
    s.createReply(profile, member, Map.of("id", UUID.randomUUID(), "text", "reply marker"));
    s.action(profile, member, Map.of("revision", 1, "action", "pinned", "value", true));
    var seen = new HashSet<Object>();
    for (int offset = 0; offset < 7; offset += 2) {
      var page = groups(s.groupedFeed(profile, offset, 2));
      assertThat(page).isNotEmpty();
      for (var group : page) assertThat(seen.add(group.get("rootId"))).isTrue();
    }
    assertThat(seen).hasSize(7);
    var pinned = groups(s.groupedFeed(profile, 0, 2)).getFirst();
    assertThat(pinned).containsEntry("rootId", root).containsEntry("total", 21).containsEntry("nextOffset", 8);
    assertThat((List<?>) pinned.get("parts")).hasSize(8);
    assertThat((List<?>) s.group(profile, member, 8).get("parts")).hasSize(13);
    assertThat(s.feed(profile, "threads", "reply marker", 0, 10)).containsEntry("total", 1);
    denied(() -> s.group(other, member, 0), 404);
    s.action(profile, root, Map.of("revision", 1, "action", "archived", "value", true));
    assertThat(threadTexts(profile, member)).containsExactlyElementsOf(parts);
    s.deletePost(profile, member, Map.of("revision", 2, "confirm", true));
    assertThat(groups(s.groupedFeed(profile, 0, 30))).anySatisfy(
        group -> assertThat(group).containsEntry("rootId", root).containsEntry("total", 19));
    current.set(OTHER);
    denied(() -> s.groupedFeed(profile, 0, 10), 404);
  }

  @SuppressWarnings("unchecked")
  private List<UUID> order(Map<String, Object> state) {
    return ((List<Map<String, Object>>) state.get("profiles")).stream().map(this::id).toList();
  }

  @Test
  void profileOrderValidatesPermutationAndMembershipRevisionAcrossScopes() {
    var initial = java.util.stream.IntStream.range(1, 8).mapToObj(i -> id(profile("fixture" + i))).toList();
    var diet = s.dietScope();
    UUID active = initial.get(4), sixth = initial.get(5);
    s.activate(active);
    diet.activate(active);
    long revision = ((Number) s.state().get("profileOrderRevision")).longValue();
    assertThat(order(s.state())).containsExactlyElementsOf(initial);
    var target = new ArrayList<>(initial);
    target.remove(sixth);
    target.addFirst(sixth);
    var request = Map.<String,Object>of("orderedProfileIds", target, "revision", revision);
    var saved = diet.reorderProfiles(request);
    assertThat(order(saved)).containsExactlyElementsOf(target);
    assertThat(order(s.state()).subList(0, 5)).containsExactly(sixth, initial.get(0), initial.get(1), initial.get(2), initial.get(3));
    assertThat(s.state()).containsEntry("activeProfileId", active);
    assertThat(diet.reorderProfiles(request)).isEqualTo(saved);
    denied(() -> s.reorderProfiles(Map.of("orderedProfileIds", initial, "revision", revision)), 409);
    denied(() -> s.reorderProfiles(Map.of("orderedProfileIds", target.subList(0, 6), "revision", revision)), 409);
    var invalid = new ArrayList<>(target);
    invalid.set(0, active);
    denied(() -> s.reorderProfiles(Map.of("orderedProfileIds", invalid, "revision", revision)), 409);
    current.set(OTHER);
    invalid.set(0, id(profile("foreign")));
    current.set(OWNER);
    denied(() -> s.reorderProfiles(Map.of("orderedProfileIds", invalid, "revision", revision)), 409);

    UUID created = id(profile("new_fixture"));
    denied(() -> diet.reorderProfiles(request), 409);
    assertThat(order(diet.state())).endsWith(created);
    s.updateProfile(sixth, Map.of("revision", 1, "name", "renamed", "handle", "fixture6"));
    assertThat(order(s.state())).startsWith(sixth);
    s.deleteProfile(sixth, Map.of("revision", 2, "confirm", true));
    assertThat(order(s.state())).containsExactly(initial.get(0), initial.get(1), initial.get(2),
        initial.get(3), active, initial.get(6), created);
    assertThat(s.draft(active)).containsEntry("revision", 1L);
  }

  @Test
  void competingReordersCannotBothReplaceTheSameVersion() throws Exception {
    var first = id(profile("first_fixture"));
    var second = id(profile("second_fixture"));
    var third = id(profile("third_fixture"));
    var current = s.state();
    var revision = current.get("profileOrderRevision");
    var left = List.of(second, first, third);
    var right = List.of(third, second, first);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var start = new CountDownLatch(1);
      java.util.function.Function<List<UUID>, Callable<Integer>> attempt = ids -> () -> {
        start.await();
        try {
          s.reorderProfiles(Map.of("orderedProfileIds", ids, "revision", revision));
          return 200;
        } catch (LogException conflict) {
          return conflict.status;
        }
      };
      var a = executor.submit(attempt.apply(left));
      var b = executor.submit(attempt.apply(right));
      start.countDown();
      assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(200, 409);
    }
    assertThat(order(s.state())).isIn(left, right);
    assertThat(s.state().get("activeProfileId")).isEqualTo(current.get("activeProfileId"));
  }

  @SuppressWarnings("unchecked")
  List<String> threadTexts(UUID profile, UUID post) {
    return ((List<Map<String, Object>>) s.thread(profile, post).get("parts")).stream()
        .map(part -> (String) part.get("text"))
        .toList();
  }

  @Test
  void localThreadPublishRetriesWithoutTouchingTheWebDraft() {
    UUID p = id(profile("mobile_local")), root = UUID.randomUUID();
    var web = s.saveDraft(p, Map.of(
        "revision", s.draft(p).get("revision"), "text", "web draft", "parts", List.of("web continuation")));
    var request = Map.<String, Object>of(
        "id", root, "text", "mobile root", "parts", List.of("mobile continuation"), "localDraft", true);
    s.createPost(p, request);
    s.createPost(p, request);
    assertThat(threadTexts(p, root)).containsExactly("mobile root", "mobile continuation");
    assertThat(s.draft(p)).isEqualTo(web);
    var changed = new HashMap<>(request);
    changed.put("parts", List.of("changed continuation"));
    denied(() -> s.createPost(p, changed), 409);
    denied(() -> s.dietScope().createPost(p, request), 400);
  }

  @Test
  void legacyPostAndItsActionsAndAttachmentsSurviveOrderedContinuations() throws IOException {
    UUID p = UUID.randomUUID(), other = UUID.randomUUID(), a = UUID.randomUUID();
    db.update("insert into public.log_workspaces(owner_id) values(?)", OWNER);
    db.update("""
        insert into public.log_profiles(id,owner_id,name,handle) values (?,?,'Journal','journal'),(?,?,'Other','other')
        """, p, OWNER, other, OWNER);
    UUID image = readyImage(p);
    db.update("insert into public.log_posts(id,owner_id,profile_id,text) values (?,?,?,'A')", a, OWNER, p);
    s.setPostImages(OWNER, p, a, List.of(image));
    s.createReply(p, a, Map.of("id", UUID.randomUUID(), "text", "R"));
    var original = s.action(p, a, Map.of("action", "liked", "value", true,
        "revision", s.getPost(p, a).get("revision")));
    migrate("V144__log_thread_continuations.sql");
    migrate("V146__log_thread_composition_and_profile_order.sql");
    migrate("V146_1__log_entry_profiles.sql");
    assertThat(threadTexts(p, a)).containsExactly("A");

    var first = Map.<String, Object>of("requestId", UUID.randomUUID(), "parts", List.of("B", "C"));
    var invalid = Map.<String, Object>of("requestId", UUID.randomUUID(), "parts", List.of("B", " "));
    denied(() -> s.appendThread(p, a, invalid), 400);
    assertThat(threadTexts(p, a)).containsExactly("A");
    s.appendThread(p, a, first);
    s.appendThread(p, a, first); // Client retries after losing its success response.
    assertThat(threadTexts(p, a)).containsExactly("A", "B", "C");
    UUID b = db.queryForObject("select id from log_posts where thread_root_id=? and thread_position=1",
        UUID.class, a);
    assertThat(s.thread(p, b)).isEqualTo(s.thread(p, a));
    var second = Map.<String, Object>of("requestId", UUID.randomUUID(), "parts", List.of("D"));
    s.appendThread(p, b, second);
    s.appendThread(p, a, second);
    assertThat(threadTexts(p, a)).containsExactly("A", "B", "C", "D");
    assertThat(s.getPost(p, a)).isEqualTo(original);
    assertThat(s.getPost(p, b)).containsEntry("replyCount", 0);
    denied(() -> s.appendThread(p, a, Map.of("requestId", first.get("requestId"), "parts", List.of("E"))), 409);
    denied(() -> s.thread(other, a), 404);
    denied(() -> s.appendThread(other, b, second), 404);
    denied(() -> s.dietScope().thread(p, a), 404);
    current.set(OTHER);
    denied(() -> s.thread(p, b), 404);
    denied(() -> s.appendThread(p, a, second), 404);
  }

  @Test
  void appendRollsBackTogetherWithReceiptAndDeletionDoesNotReplayACompletedBatch() {
    UUID p = id(profile("journal")), a = id(post(p, "A"));
    var request = Map.<String, Object>of("requestId", UUID.randomUUID(), "parts", List.of("B", "C"));
    db.execute("alter table log_posts add constraint test_failure check (text <> 'C')");
    assertThatThrownBy(() -> s.appendThread(p, a, request))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    assertThat(threadTexts(p, a)).containsExactly("A");
    assertThat(db.queryForObject("select count(*) from log_thread_appends", Integer.class)).isZero();
    db.execute("alter table log_posts drop constraint test_failure");
    s.appendThread(p, a, request);
    UUID b = db.queryForObject("select id from log_posts where thread_root_id=? and thread_position=1",
        UUID.class, a);
    UUID c = db.queryForObject("select id from log_posts where thread_root_id=? and thread_position=2",
        UUID.class, a);
    s.deletePost(p, a, Map.of("revision", 1, "confirm", true));
    s.deletePost(p, b, Map.of("revision", 1, "confirm", true));
    s.appendThread(p, c, request);
    assertThat(threadTexts(p, c)).containsExactly("C");
    s.appendThread(p, c, Map.of("requestId", UUID.randomUUID(), "parts", List.of("D")));
    assertThat(threadTexts(p, c)).containsExactly("C", "D");
  }

  @Test
  void concurrentAppendsAndDuplicateRequestsSerializeWithoutInterleaving() throws Exception {
    UUID p = id(profile("journal")), a = id(post(p, "A"));
    var first = Map.<String, Object>of("requestId", UUID.randomUUID(), "parts", List.of("B", "C"));
    var second = Map.<String, Object>of("requestId", UUID.randomUUID(), "parts", List.of("D", "E"));
    var start = new CountDownLatch(1);
    try (var workers = Executors.newFixedThreadPool(3)) {
      var jobs = List.of(first, second, first).stream().map((batch) -> workers.submit(() -> {
        start.await();
        s.appendThread(p, a, batch);
        return null;
      })).toList();
      start.countDown();
      for (var job : jobs) job.get(15, TimeUnit.SECONDS);
    }
    assertThat(threadTexts(p, a)).isIn(List.of("A", "B", "C", "D", "E"), List.of("A", "D", "E", "B", "C"));
  }

  @Test
  void sharedCutoverPreservesLegacyIdentityMediaDraftsAndBothApiScopes() throws Exception {
    var legacyDiet = s.dietScope();
    UUID p = id(legacyDiet.createProfile(Map.of("id", UUID.randomUUID(), "name", "P", "handle", "journal")));
    UUID q = id(profile("other_profile"));
    byte[] imageBytes = TestObjects.PNG;
    UUID image = UUID.randomUUID();
    legacyDiet.ticket(p, claim(image, imageBytes));
    objects.bytes.put(legacyDiet.image(OWNER, p, image).get("staging_key").toString(), imageBytes);
    legacyDiet.complete(p, image);
    legacyDiet.updateProfile(p, Map.of("revision", 1, "name", "Shared", "handle", "journal", "avatar", image));
    assertThat(s.download(p, image).bytes()).isEqualTo(imageBytes);

    UUID a = UUID.randomUUID();
    Map<String, Object> original = legacyDiet.createPost(p,
        Map.of("id", a, "text", "same", "images", List.of(image), "createdAt", 1000L));
    UUID distinct = id(s.createPost(p, Map.of("id", UUID.randomUUID(), "text", "same", "createdAt", 1000L)));
    UUID shared = id(post(p, "existing BLOG entry"));
    UUID oldReply = id(legacyDiet.createReply(p, a, Map.of("id", UUID.randomUUID(), "text", "legacy reply")));
    legacyDiet.saveDraft(p, Map.of("revision", 1, "text", "private DIET draft", "images", List.of(image)));
    s.saveDraft(p, Map.of("revision", 1, "text", "private BLOG draft", "images", List.of()));
    assertThat(db.queryForObject("select sum(unresolved + dangling) from diet_log.log_cutover_check", Long.class))
        .isZero();
    denied(() -> s.getPost(p, a), 404);
    denied(() -> legacyDiet.getPost(p, distinct), 404);

    s.tx.executeWithoutResult(status -> {
      assertThat(activateShared()).isTrue();
      assertThat(s.getPost(p, a)).containsEntry("id", a);
      status.setRollbackOnly();
    });
    assertThat(s.sharedJournal()).isFalse();
    denied(() -> s.getPost(p, a), 404);
    assertThat(db.queryForObject("select count(*) from diet_log.log_origin_map", Long.class)).isZero();

    assertThat(activateShared()).isTrue();
    assertThat(activateShared()).isFalse();
    var diet = s.dietScope();
    assertThat(diet.state()).containsEntry("sharedJournal", true);
    assertThat(pageIds(s, p)).containsExactlyElementsOf(pageIds(diet, p)).containsExactlyInAnyOrder(a, distinct, shared);
    assertThat(s.feed(p, "threads", "same", 0, 10)).isEqualTo(diet.feed(p, "threads", "same", 0, 10));
    assertThat(s.getPost(p, a)).isEqualTo(diet.getPost(p, a))
        .containsEntry("createdAt", original.get("createdAt")).containsEntry("images", List.of(image))
        .containsEntry("replyCount", 1);
    assertThat(s.download(p, image).bytes()).isEqualTo(diet.download(p, image).bytes());
    assertThat(diet.state().get("profiles")).isEqualTo(s.state().get("profiles"));
    assertThat(diet.draft(p)).containsEntry("text", "private DIET draft");
    assertThat(s.draft(p)).containsEntry("text", "private BLOG draft");
    denied(() -> legacyDiet.createPost(p, Map.of("id", UUID.randomUUID(), "text", "in-flight old write")), 409);
    assertThatThrownBy(() -> db.update("update diet_log.log_posts set liked=true where id=?", a))
        .hasMessageContaining("read-only");

    var batch = Map.<String, Object>of("requestId", UUID.randomUUID(), "parts", List.of("B", "C"));
    s.appendThread(p, a, batch);
    diet.appendThread(p, a, batch);
    diet.appendThread(p, a, Map.of("requestId", UUID.randomUUID(), "parts", List.of("D")));
    assertThat(threadTexts(p, a)).containsExactly("same", "B", "C", "D");
    assertThat(diet.thread(p, a)).isEqualTo(s.thread(p, a));
    assertThat(diet.replies(p, a, 0).toString()).contains(oldReply.toString());
    diet.appendThread(p, distinct, Map.of("requestId", UUID.randomUUID(), "parts", List.of("from DIET")));
    assertThat(threadTexts(p, distinct)).containsExactly("same", "from DIET");

    Map<String, Object> edited = diet.updatePost(p, a, Map.of("revision", original.get("revision"), "text", "edited"));
    denied(() -> s.updatePost(p, a, Map.of("revision", original.get("revision"), "text", "stale")), 409);
    edited = s.action(p, a, Map.of("revision", edited.get("revision"), "action", "saved", "value", true));
    edited = diet.action(p, a, Map.of("revision", edited.get("revision"), "action", "archived", "value", true));
    assertThat(s.feed(p, "archive", "", 0, 10)).isEqualTo(diet.feed(p, "archive", "", 0, 10));
    denied(() -> diet.getPost(q, a), 404);
    denied(() -> diet.download(q, image), 404);
    denied(() -> diet.appendThread(q, a, batch), 404);
    current.set(OTHER);
    denied(() -> diet.getPost(p, a), 404);
    denied(() -> s.download(p, image), 404);
    denied(() -> diet.appendThread(p, a, batch), 404);
    current.set(OWNER);
    diet.deletePost(p, a, Map.of("revision", edited.get("revision"), "confirm", true));
    denied(() -> s.getPost(p, a), 404);
    denied(() -> diet.createPost(p, Map.of("id", a, "text", "old client retry")), 409);
    assertThat(activateShared()).isFalse();
    assertThat(db.queryForObject("select count(*) from diet_log.log_origin_map", Long.class)).isEqualTo(4);
    assertThat(db.queryForObject("select count(*) from diet_log.log_posts where id=?", Long.class, a)).isEqualTo(1);
  }

  @Test
  void scopedIdentityCollisionStopsCutoverWithoutMergingOrChangingOtherRows() {
    UUID p = id(profile("journal")), reused = UUID.randomUUID();
    s.createPost(p, Map.of("id", reused, "text", "first"));
    var diet = s.dietScope();
    diet.createPost(p, Map.of("id", reused, "text", "second"));
    UUID independent = id(diet.createPost(p, Map.of("id", UUID.randomUUID(), "text", "third")));
    assertThat(db.queryForObject("select sum(unresolved) from diet_log.log_cutover_check", Long.class)).isEqualTo(1);
    assertThatThrownBy(this::activateShared).hasMessageContaining("unresolved");
    assertThat(s.sharedJournal()).isFalse();
    assertThat(s.getPost(p, reused)).containsEntry("text", "first");
    assertThat(diet.getPost(p, reused)).containsEntry("text", "second");
    assertThat(diet.getPost(p, independent)).containsEntry("text", "third");
    assertThat(db.queryForObject("select count(*) from diet_log.log_origin_map", Long.class)).isZero();
  }

  private boolean activateShared() {
    return Boolean.TRUE.equals(db.queryForObject("select diet_log.activate_shared_journal()", Boolean.class));
  }

  @SuppressWarnings("unchecked")
  private List<UUID> pageIds(LogService service, UUID profile) {
    var ids = new ArrayList<UUID>();
    Integer offset = 0;
    while (offset != null) {
      var page = service.feed(profile, "threads", "", offset, 1);
      ids.addAll(((List<Map<String, Object>>) page.get("posts")).stream().map(this::id).toList());
      offset = (Integer) page.get("nextOffset");
    }
    return ids;
  }

  @Test
  void profilesAreUniqueWithinOwnerAndCaseInsensitive() {
    profile("Kafka");
    denied(() -> profile("kafka"), 409);
    current.set(OTHER);
    assertThat(profile("kafka")).containsEntry("handle", "kafka");
    assertThat((List<?>) s.state().get("profiles")).hasSize(1);
  }

  @Test
  void profileValidationAndFinalProfileDeletionPolicy() {
    var p = profile("first");
    denied(
        () ->
            s.updateProfile(
                id(p), Map.of("revision", 1, "name", "a", "handle", "<script>", "bio", "")),
        400);
    denied(() -> s.deleteProfile(id(p), Map.of("revision", 1, "confirm", true)), 409);
    var second = profile("second");
    s.deleteProfile(id(p), Map.of("revision", 1, "confirm", true));
    assertThat(s.state()).containsEntry("activeProfileId", id(second));
    denied(() -> s.activate(id(p)), 404);
  }

  @Test
  void sharedProfileSelectionContentAndAvatarStayCorrectAcrossBothScopes() throws Exception {
    var diet = s.dietScope();
    UUID first = id(profile("first")), second = id(profile("second"));
    assertThat(diet.state()).containsEntry("profiles", s.state().get("profiles"));
    diet.activate(second);
    assertThat(diet.dietIdentity().id()).isEqualTo(second);
    assertThat(s.state()).containsEntry("activeProfileId", first);
    UUID blogPost = id(post(second, "LOG"));
    UUID dietPost = id(diet.createPost(second, Map.of("id", UUID.randomUUID(), "text", "DIET")));
    denied(() -> diet.getPost(second, blogPost), 404);
    denied(() -> s.getPost(second, dietPost), 404);
    denied(() -> s.deleteProfile(second, Map.of("revision", 1, "confirm", true)), 409);

    UUID original = readyImage(second);
    denied(() -> diet.download(second, original), 404);
    var edited = s.updateProfile(second, Map.of("revision", 1, "name", "공유 이름", "handle", "second", "avatar", original));
    assertThat(diet.dietIdentity().name()).isEqualTo("공유 이름");
    assertThat(diet.download(second, original).bytes()).isEqualTo(TestObjects.PNG);
    UUID replacement = UUID.randomUUID();
    diet.ticket(second, claim(replacement, TestObjects.PNG));
    objects.bytes.put(diet.image(OWNER, second, replacement).get("staging_key").toString(), TestObjects.PNG);
    diet.complete(second, replacement);
    diet.updateProfile(second, Map.of("revision", edited.get("revision"), "name", "공유 이름", "handle", "second", "avatar", replacement));
    db.update("update diet_log.log_images set created_at=now()-interval '2 days' where id=?", replacement);
    new LogMaintenance(s).cleanupDiet();
    denied(() -> diet.download(second, original), 404);
    assertThat(s.download(second, replacement).bytes()).isEqualTo(TestObjects.PNG);
    s.updateProfile(second, Map.of("revision", 3, "name", "공유 이름", "handle", "second"));
    assertThat(s.profileView(s.profile(OWNER, second))).containsEntry("avatar", null);
    denied(() -> s.download(second, replacement), 404);
  }

  @Test
  void sharedMigrationPreservesAllThreeLegacyIdentities() throws Exception {
    UUID blog = UUID.randomUUID(), diet = UUID.randomUUID(), post = UUID.randomUUID(),
        reply = UUID.randomUUID(), media = UUID.randomUUID();
    db.update("insert into auth.users values (?)", OWNER);
    db.update("insert into public.log_workspaces(owner_id) values (?)", OWNER);
    db.update("insert into diet_log.log_workspaces(owner_id) values (?)", OWNER);
    db.update("insert into public.log_profiles(id,owner_id,name,handle) values (?,?,'표준','same')", blog, OWNER);
    db.update("insert into diet_log.log_profiles(id,owner_id,name,handle) values (?,?,'다이어트','same')", diet, OWNER);
    db.update("update public.log_workspaces set active_profile_id=? where owner_id=?", blog, OWNER);
    db.update("update diet_log.log_workspaces set active_profile_id=? where owner_id=?", diet, OWNER);
    db.update("insert into diet_log.log_posts(id,owner_id,profile_id,text) values (?,?,?,'게시물')", post, OWNER, diet);
    db.update("insert into diet_log.log_replies(id,owner_id,profile_id,post_id,text) values (?,?,?,?,'답글')", reply, OWNER, diet, post);
    db.update("insert into journal_media values (?,?,'image/png',?)", media, OWNER, TestObjects.PNG);
    db.update("insert into diet_presentation(owner_id,name,bio,motto,goals) values (?,'기존 홈',?,'동기','목표')", OWNER, "다".repeat(600));
    db.update("insert into diet_presentation_images values (?,-1,?),(?,0,?)", OWNER, media, OWNER, media);

    migrate("V141__shared_pos_profiles.sql");
    migrate("V144__log_thread_continuations.sql");
    migrate("V145__log_shared_journal_cutover.sql");
    migrate("V146__log_thread_composition_and_profile_order.sql");
    migrate("V146_1__log_entry_profiles.sql");

    assertThat(s.state()).containsEntry("activeProfileId", blog);
    assertThat(s.dietScope().state()).containsEntry("activeProfileId", diet);
    assertThat(db.queryForObject("select count(*) from log_profiles where handle='same'", Integer.class)).isEqualTo(2);
    assertThat(s.dietScope().getPost(diet, post)).containsEntry("text", "게시물");
    assertThat(db.queryForObject("select text from diet_log.log_replies where id=?", String.class, reply)).isEqualTo("답글");
    assertThat(db.queryForObject("select count(*) from diet_presentation_images where slot=0 and media_id=?", Integer.class, media)).isEqualTo(1);
    assertThat(db.queryForObject("select motto || goals from diet_presentation where owner_id=?", String.class, OWNER)).isEqualTo("동기목표");
    var home = db.queryForMap("select * from log_profiles where journal_avatar_id=?", media);
    assertThat(home).containsEntry("name", "기존 홈").containsEntry("bio", "다".repeat(600));
    assertThat(s.download(id(home), media).bytes()).isEqualTo(TestObjects.PNG);
  }

  @Test
  void allReadsAndWritesRejectOtherOwnerAndProfile() {
    UUID p = id(profile("one")), q = id(profile("two"));
    var record = post(p, "private");
    UUID post = id(record);
    UUID image = readyImage(p);
    var reply = s.createReply(p, post, Map.of("id", UUID.randomUUID(), "text", "reply"));
    for (UUID wrong : new UUID[] {q, UUID.randomUUID()}) {
      denied(() -> s.getPost(wrong, post), 404);
      denied(() -> s.updatePost(wrong, post, Map.of("revision", 1, "text", "attack")), 404);
      denied(
          () -> s.action(wrong, post, Map.of("revision", 1, "action", "liked", "value", true)),
          404);
      denied(() -> s.replies(wrong, post, 0), 404);
      denied(
          () ->
              s.updateReply(wrong, post, id(reply), Map.of("revision", 1, "text", "attack"), false),
          404);
      denied(() -> s.download(wrong, image), 404);
    }
    denied(
        () ->
            s.createPost(
                q, Map.of("id", UUID.randomUUID(), "text", "attack", "images", List.of(image))),
        404);
    denied(
        () -> s.saveDraft(q, Map.of("revision", 1, "text", "attack", "images", List.of(image))),
        404);
    current.set(OTHER);
    denied(() -> s.feed(p, "threads", "", 0, 30), 404);
    denied(() -> s.draft(p), 404);
    denied(
        () -> s.updateProfile(p, Map.of("revision", 1, "name", "attack", "handle", "attack")), 404);
    denied(() -> s.deleteProfile(p, Map.of("revision", 1, "confirm", true)), 404);
    denied(() -> s.download(p, image), 404);
    denied(() -> s.complete(p, image), 404);
    denied(() -> s.createPost(p, Map.of("id", UUID.randomUUID(), "text", "attack")), 404);
  }

  @Test
  void idempotentCreationAndRevisionsPreventLostUpdates() {
    UUID p = id(profile("one")), pid = UUID.randomUUID();
    var b = Map.<String, Object>of("id", pid, "text", "original", "createdAt", 1600000000000L);
    s.createPost(p, b);
    s.createPost(p, b);
    assertThat(s.feed(p, "threads", "", 0, 30).get("total")).isEqualTo(1);
    var updated =
        s.updatePost(p, pid, Map.of("revision", 1, "text", "new\nline", "images", List.of()));
    assertThat(updated).containsEntry("revision", 2L).containsEntry("text", "new\nline");
    denied(() -> s.updatePost(p, pid, Map.of("revision", 1, "text", "lost")), 409);
    assertThat(s.getPost(p, pid)).containsEntry("text", "new\nline");
  }

  @Test
  void flagsSearchArchivePinAndPaginationPersist() {
    UUID p = id(profile("one"));
    UUID first = id(post(p, "first unique"));
    s.createReply(p, first, Map.of("id", UUID.randomUUID(), "text", "replyneedle"));
    for (int i = 0; i < 35; i++) post(p, "record " + i);
    var pinned = s.action(p, first, Map.of("revision", 1, "action", "pinned", "value", true));
    assertThat((List<?>) s.feed(p, "threads", "", 0, 30).get("posts")).hasSize(30);
    assertThat(s.feed(p, "threads", "", 0, 30)).containsEntry("nextOffset", 30);
    assertThat(
            ((List<Map<String, Object>>) s.feed(p, "threads", "", 0, 30).get("posts")).getFirst())
        .containsEntry("id", first);
    var chronological = s.feed(p, "threads", "", 0, 30, true);
    assertThat((List<?>) chronological.get("posts")).hasSize(30);
    assertThat(chronological).containsEntry("nextOffset", 30);
    assertThat((List<Map<String, Object>>) chronological.get("posts"))
        .extracting(row -> row.get("id"))
        .doesNotContain(first);
    assertThat((List<?>) s.feed(p, "threads", "", 30, 30, true).get("posts"))
        .hasSize(6);
    assertThat(s.feed(p, "threads", "replyneedle", 0, 30)).containsEntry("total", 1);
    assertThat(s.feed(p, "replies", "", 0, 30)).containsEntry("total", 1);
    s.action(
        p, first, Map.of("revision", pinned.get("revision"), "action", "archived", "value", true));
    assertThat(s.feed(p, "archive", "", 0, 30)).containsEntry("total", 1);
    assertThat(s.feed(p, "threads", "unique", 0, 30)).containsEntry("total", 0);
  }

  @Test
  void draftsAreProfileScopedAndPublicationIsAtomic() {
    UUID p = id(profile("one")), q = id(profile("two"));
    UUID image = readyImage(p);
    var draft = s.saveDraft(p, Map.of("revision", 1, "text", "draft", "images", List.of(image)));
    assertThat(s.draft(q)).containsEntry("text", "");
    denied(() -> s.saveDraft(p, Map.of("revision", 1, "text", "stale")), 409);
    UUID postId = UUID.randomUUID();
    denied(() -> s.createPost(p, Map.of("id", postId, "text", "attempt", "draftRevision", 1)), 409);
    assertThat(s.feed(p, "threads", "", 0, 30)).containsEntry("total", 0);
    s.createPost(
        p,
        Map.of(
            "id",
            postId,
            "text",
            "draft",
            "images",
            List.of(image),
            "draftRevision",
            draft.get("revision")));
    assertThat(s.draft(p)).containsEntry("text", "").containsEntry("images", List.of());
    assertThat(s.getPost(p, postId)).containsEntry("images", List.of(image));
  }

  @Test
  void repliesHaveIndependentVersionsAndDates() {
    UUID p = id(profile("one")), post = id(post(p, "record")), rid = UUID.randomUUID();
    Map<String, Object> b = Map.of("id", rid, "text", "old", "createdAt", 1600000000000L);
    var r = s.createReply(p, post, b);
    s.createReply(p, post, b);
    assertThat(s.getPost(p, post)).containsEntry("replyCount", 1);
    var edited =
        s.updateReply(p, post, rid, Map.of("revision", r.get("revision"), "text", "edited"), false);
    assertThat(edited).containsEntry("text", "edited").containsEntry("createdAt", 1600000000000L);
    denied(() -> s.updateReply(p, post, rid, Map.of("revision", 1, "text", "bad"), false), 409);
    s.updateReply(p, post, rid, Map.of("revision", edited.get("revision"), "confirm", true), true);
    assertThat(s.getPost(p, post)).containsEntry("replyCount", 0);
  }

  @Test
  void attachmentCountOrderingRetentionAndPrivateBytes() {
    UUID p = id(profile("one"));
    List<UUID> images = new ArrayList<>();
    for (int i = 0; i < 21; i++) images.add(readyImage(p));
    denied(
        () -> s.createPost(p, Map.of("id", UUID.randomUUID(), "text", "", "images", images)), 400);
    var posted =
        s.createPost(
            p, Map.of("id", UUID.randomUUID(), "text", "photos", "images", images.subList(0, 20)));
    var reversed = new ArrayList<>(images.subList(0, 20));
    Collections.reverse(reversed);
    s.updatePost(
        p, id(posted), Map.of("revision", 1, "text", "text only edit", "images", reversed));
    assertThat(s.getPost(p, id(posted))).containsEntry("images", reversed);
    assertThat(s.download(p, images.getFirst()).bytes()).isEqualTo(TestObjects.PNG);
    assertThat(s.feed(p, "media", "", 0, 30)).containsEntry("total", 1);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1, 2, 3, 4, 20})
  void batchesPersistThroughDraftPublishEditAndIdempotentCreate(int count) {
    UUID p = id(profile("batch"));
    var images = new ArrayList<UUID>();
    for (int i = 0; i < count; i++) images.add(readyImage(p));
    var saved =
        s.saveDraft(p, Map.of("revision", 1, "text", count == 0 ? "text" : "", "images", images));
    assertThat(s.draft(p)).containsEntry("images", images);
    UUID postId = UUID.randomUUID();
    var body =
        Map.<String, Object>of(
            "id",
            postId,
            "text",
            count == 0 ? "text" : "",
            "images",
            images,
            "draftRevision",
            saved.get("revision"));
    var created = s.createPost(p, body);
    assertThat(created).containsEntry("images", images);
    assertThat(s.createPost(p, body)).containsEntry("images", images);
    assertThat(s.feed(p, "threads", "", 0, 30)).containsEntry("total", 1);
    assertThat(s.draft(p)).containsEntry("images", List.of());
    var reordered = new ArrayList<>(images);
    Collections.reverse(reordered);
    if (count > 0) reordered.removeLast();
    s.updatePost(p, postId, Map.of("revision", 1, "text", "edited", "images", reordered));
    assertThat(s.getPost(p, postId)).containsEntry("images", reordered);
    denied(
        () -> s.updatePost(p, postId, Map.of("revision", 1, "text", "stale", "images", images)),
        409);
    assertThat(s.getPost(p, postId))
        .containsEntry("images", reordered)
        .containsEntry("text", "edited");
  }

  @Test
  void configuredCapAndDuplicateListsFailAtomically() {
    UUID p = id(profile("limited"));
    UUID first = readyImage(p), second = readyImage(p);
    s.configuredMaxImagesPerPost = 1;
    assertThat(s.state())
        .containsEntry("maxImagesPerPost", 1)
        .containsEntry("maxImageBytes", 18L * 1024 * 1024);
    denied(
        () -> s.createPost(p, Map.of("id", UUID.randomUUID(), "images", List.of(first, second))),
        400);
    denied(() -> s.saveDraft(p, Map.of("revision", 1, "images", List.of(first, second))), 400);
    var post = s.createPost(p, Map.of("id", UUID.randomUUID(), "images", List.of(first)));
    denied(
        () -> s.updatePost(p, id(post), Map.of("revision", 1, "images", List.of(first, second))),
        400);
    assertThat(s.getPost(p, id(post)))
        .containsEntry("images", List.of(first))
        .containsEntry("revision", 1L);
    s.configuredMaxImagesPerPost = 20;
    denied(() -> s.saveDraft(p, Map.of("revision", 1, "images", List.of(first, first))), 400);
    assertThat(s.draft(p)).containsEntry("images", List.of()).containsEntry("revision", 1L);
  }

  @Test
  void textOnlyLegacyEditPreservesImagesAndEquivalentEditRetryDoesNotDuplicateRevision() {
    UUID p = id(profile("legacy")), image = readyImage(p);
    var post =
        s.createPost(p, Map.of("id", UUID.randomUUID(), "text", "old", "images", List.of(image)));
    var body = Map.<String, Object>of("revision", 1, "text", "new");
    assertThat(s.updatePost(p, id(post), body))
        .containsEntry("images", List.of(image))
        .containsEntry("revision", 2L);
    assertThat(s.updatePost(p, id(post), body))
        .containsEntry("images", List.of(image))
        .containsEntry("revision", 2L);
    assertThat(s.getPost(p, id(post)))
        .containsEntry("images", List.of(image))
        .containsEntry("text", "new");
  }

  Map<String, Object> claim(UUID id, byte[] bytes) throws Exception {
    return Map.of(
        "id",
        id,
        "name",
        "photo.png",
        "mime",
        "image/png",
        "sizeBytes",
        bytes.length,
        "sha256",
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
  }

  @Test
  void uploadReservationRetriesReuseObjectsAndCannotChangeClaimOrScope() throws Exception {
    UUID p = id(profile("retry")), q = id(profile("other")), image = UUID.randomUUID();
    var claim = claim(image, TestObjects.PNG);
    s.ticket(p, claim);
    var original = s.image(OWNER, p, image);
    s.ticket(p, claim);
    assertThat(s.image(OWNER, p, image)).containsEntry("staging_key", original.get("staging_key"));
    assertThat(db.queryForObject("select count(*) from log_images", Integer.class)).isEqualTo(1);
    var changed = new HashMap<>(claim);
    changed.put("sha256", "0".repeat(64));
    denied(() -> s.ticket(p, changed), 409);
    denied(() -> s.ticket(q, claim), 404);
    objects.bytes.put(original.get("staging_key").toString(), TestObjects.PNG);
    s.complete(p, image);
    assertThat(s.complete(p, image)).containsEntry("ready", true);
    assertThat(s.ticket(p, claim)).containsEntry("ready", true);
    s.upload(p, image, TestObjects.PNG);
    assertThatThrownBy(() -> s.upload(p, image, new byte[TestObjects.PNG.length]))
        .isInstanceOf(StorageFailure.class);
    assertThat(s.download(p, image).bytes()).isEqualTo(TestObjects.PNG);
    current.set(OTHER);
    denied(() -> s.ticket(p, claim), 404);
  }

  @Test
  void corruptImageNeverBecomesReadyOrVisibleAndReservationExpiresSafely() throws Exception {
    UUID p = id(profile("corrupt")), image = UUID.randomUUID();
    byte[] broken = Arrays.copyOf(TestObjects.PNG, TestObjects.PNG.length - 12);
    var claim = claim(image, broken);
    s.ticket(p, claim);
    var row = s.image(OWNER, p, image);
    objects.bytes.put(row.get("staging_key").toString(), broken);
    denied(() -> s.complete(p, image), 422);
    denied(() -> s.createPost(p, Map.of("id", UUID.randomUUID(), "images", List.of(image))), 404);
    denied(() -> s.download(p, image), 404);
    assertThat(s.feed(p, "threads", "", 0, 30)).containsEntry("total", 0);
    db.update(
        "update log_images set created_at=current_timestamp-interval '11 minutes' where id=?",
        image);
    denied(() -> s.ticket(p, claim), 410);
    denied(() -> s.complete(p, image), 410);
  }

  @Test
  void cleanupRetainsAnAssetReusedByAnotherPostAndDraft() {
    UUID p = id(profile("shared")), image = readyImage(p);
    var first = s.createPost(p, Map.of("id", UUID.randomUUID(), "images", List.of(image)));
    var second = s.createPost(p, Map.of("id", UUID.randomUUID(), "images", List.of(image)));
    db.update(
        "update log_images set created_at=current_timestamp-interval '2 days' where id=?", image);
    s.deletePost(p, id(first), Map.of("revision", 1, "confirm", true));
    new LogMaintenance(s).cleanup();
    assertThat(s.download(p, image).bytes()).isEqualTo(TestObjects.PNG);
    s.saveDraft(p, Map.of("revision", 1, "images", List.of(image)));
    s.deletePost(p, id(second), Map.of("revision", 1, "confirm", true));
    new LogMaintenance(s).cleanup();
    assertThat(s.download(p, image).bytes()).isEqualTo(TestObjects.PNG);
  }

  @Test
  void invalidMediaAndPayloadsFailBeforeStorage() {
    UUID p = id(profile("one"));
    denied(
        () ->
            s.ticket(
                p,
                Map.of(
                    "id",
                    UUID.randomUUID(),
                    "name",
                    "payload.svg",
                    "mime",
                    "image/svg+xml",
                    "sizeBytes",
                    100,
                    "sha256",
                    "0".repeat(64))),
        400);
    denied(
        () ->
            s.ticket(
                p,
                Map.of(
                    "id",
                    UUID.randomUUID(),
                    "name",
                    "x.png",
                    "mime",
                    "image/png",
                    "sizeBytes",
                    19000000,
                    "sha256",
                    "0".repeat(64))),
        413);
    denied(() -> s.createPost(p, Map.of("id", UUID.randomUUID(), "text", "a".repeat(50001))), 400);
    denied(() -> s.createPost(p, Map.of("id", UUID.randomUUID(), "text", "")), 400);
    denied(() -> s.feed(p, "threads", "", 0, 51), 400);
  }

  @Test
  void cleanupOnlyDeletesExpiredUnreferencedLogObjects() {
    UUID p = id(profile("one"));
    UUID kept = readyImage(p), orphan = readyImage(p);
    postWithImage(p, kept);
    db.update(
        "update log_images set created_at=current_timestamp-interval '2 days' where owner_id=?",
        OWNER);
    new LogMaintenance(s).cleanup();
    assertThat(s.download(p, kept).bytes()).isEqualTo(TestObjects.PNG);
    denied(() -> s.download(p, orphan), 404);
    assertThat(objects.deleted).noneMatch(key -> key.contains("shared-desk"));
  }

  @Test
  void concurrentEditHasExactlyOneWinner() throws Exception {
    UUID p = id(profile("one")), id = id(post(p, "base"));
    try (var executor = Executors.newFixedThreadPool(2)) {
      Callable<Boolean> edit =
          () -> {
            try {
              s.updatePost(p, id, Map.of("revision", 1, "text", Thread.currentThread().getName()));
              return true;
            } catch (LogException conflict) {
              assertThat(conflict.status).isEqualTo(409);
              return false;
            }
          };
      var futures = executor.invokeAll(List.of(edit, edit));
      assertThat(
              futures.stream()
                  .filter(f -> {
                    try {
                      return f.get();
                    } catch (Exception e) {
                      throw new RuntimeException(e);
                    }
                  })
                  .count())
          .isEqualTo(1);
    }
  }

  @Test
  void foreignKeysRejectDirectCrossProfileAttachments() {
    UUID p = id(profile("one")),
        q = id(profile("two")),
        image = readyImage(p),
        post = id(post(q, "safe"));
    assertThatThrownBy(() ->
            db.update(
                "insert into log_post_images(owner_id,profile_id,post_id,image_id,position)"
                    + " values(?,?,?,?,0)",
                OWNER,
                q,
                post,
                image))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
  }

  @Test
  void importedPostDiscussionFlagsAndDatesAreAtomicAndIdempotent() {
    UUID p = id(profile("one")), post = UUID.randomUUID(), reply = UUID.randomUUID();
    var body =
        new HashMap<String, Object>(
            Map.of(
                "id",
                post,
                "text",
                "imported",
                "legacyKey",
                "legacy-post",
                "createdAt",
                1600000000000L,
                "updatedAt",
                1600000100000L,
                "liked",
                true,
                "archived",
                true,
                "repostedAt",
                1600000200000L,
                "replies",
                List.of(Map.of("id", reply, "text", "child", "createdAt", 1600000300000L))));
    s.createPost(p, body);
    body.put("text", "must not replace");
    s.createPost(p, body);
    assertThat(s.getPost(p, post))
        .containsEntry("text", "imported")
        .containsEntry("liked", true)
        .containsEntry("archived", true)
        .containsEntry("replyCount", 1)
        .containsEntry("createdAt", 1600000000000L)
        .containsEntry("updatedAt", 1600000100000L);
    UUID invalid = UUID.randomUUID();
    body.put("id", invalid);
    body.put("legacyKey", "legacy-invalid");
    body.put("replies", List.of(Map.of("id", UUID.randomUUID(), "text", "")));
    denied(() -> s.createPost(p, body), 400);
    denied(() -> s.getPost(p, invalid), 404);
  }

  @Test
  void replyFeedUsesReplyChronologyAndOwnerBoundary() {
    UUID p = id(profile("one")), post = id(post(p, "post"));
    s.createReply(
        p, post, Map.of("id", UUID.randomUUID(), "text", "older", "createdAt", 1600000000000L));
    s.createReply(
        p, post, Map.of("id", UUID.randomUUID(), "text", "newer", "createdAt", 1600000300000L));
    var feed = s.replyFeed(p, 0, 1);
    assertThat(feed).containsEntry("nextOffset", 1).containsEntry("total", 2);
    var entries = (List<Map<String, Object>>) feed.get("replyEntries");
    assertThat((Map<String, Object>) entries.getFirst().get("reply"))
        .containsEntry("text", "newer");
    current.set(OTHER);
    denied(() -> s.replyFeed(p, 0, 30), 404);
  }

  @Test
  void rawUploadRevalidatesBytesAndOwnerBeforeProvider() {
    UUID p = id(profile("one")), id = UUID.randomUUID();
    try {
      String hash =
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(TestObjects.PNG));
      s.ticket(
          p,
          Map.of(
              "id",
              id,
              "name",
              "photo.png",
              "sizeBytes",
              TestObjects.PNG.length,
              "sha256",
              hash,
              "mime",
              "image/png"));
      assertThatThrownBy(() -> s.upload(p, id, "bad bytes".getBytes()))
          .isInstanceOf(StorageFailure.class);
      current.set(OTHER);
      denied(() -> s.upload(p, id, TestObjects.PNG), 404);
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new RuntimeException(impossible);
    }
  }

  @Test
  void migrationIsAdditiveAtomicAndFlywayValidated() throws Exception {
    String other = "log_upgrade_" + UUID.randomUUID().toString().replace("-", "");
    db.execute("create schema " + other);
    String url = System.getenv("LOG_TEST_DB") + "?currentSchema=" + other + ",public";
    Path dir = Files.createTempDirectory("log-v107-");
    String sql = Files.readString(Path.of("src/main/resources/db/migration/V108__log_v4.sql"));
    Files.writeString(dir.resolve("V108__log_v4.sql"), sql);
    try (var c = DriverManager.getConnection(url, "log_test", "");
        var statement = c.createStatement()) {
      statement.execute(
          "create table sentinel(id int primary key,body text);insert into sentinel"
              + " values(1,'preserved')");
      c.setAutoCommit(false);
      assertThatThrownBy(() -> statement.execute(sql + ";select 1/0"))
          .isInstanceOf(SQLException.class);
      c.rollback();
      c.setAutoCommit(true);
      var flyway =
          Flyway.configure()
              .dataSource(url, "log_test", "")
              .defaultSchema(other)
              .schemas(other)
              .locations("filesystem:" + dir.toString().replace('\\', '/'))
              .baselineOnMigrate(true)
              .baselineVersion("106")
              .cleanDisabled(true)
              .load();
      assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
      UUID upgradeOwner = UUID.randomUUID(),
          upgradeProfile = UUID.randomUUID(),
          upgradePost = UUID.randomUUID();
      statement.execute(
          "insert into log_workspaces(owner_id) values('"
              + upgradeOwner
              + "');"
              + "insert into log_profiles(id,owner_id,name,handle) values('"
              + upgradeProfile
              + "','"
              + upgradeOwner
              + "','existing','existing');"
              + "insert into log_drafts(owner_id,profile_id,text) values('"
              + upgradeOwner
              + "','"
              + upgradeProfile
              + "','draft preserved');"
              + "insert into log_posts(id,owner_id,profile_id,text) values('"
              + upgradePost
              + "','"
              + upgradeOwner
              + "','"
              + upgradeProfile
              + "','post preserved')");
      for (int i = 0; i < 4; i++) {
        UUID image = UUID.randomUUID();
        statement.execute(
            "insert into"
                + " log_images(id,owner_id,profile_id,display_name,size_bytes,sha256,mime,staging_key,final_key,state)"
                + " values('"
                + image
                + "','"
                + upgradeOwner
                + "','"
                + upgradeProfile
                + "','old.png',1,'"
                + "0".repeat(64)
                + "','image/png','s','f','READY');insert into"
                + " log_post_images(owner_id,profile_id,post_id,image_id,position) values('"
                + upgradeOwner
                + "','"
                + upgradeProfile
                + "','"
                + upgradePost
                + "','"
                + image
                + "',"
                + i
                + ");"
                + "insert into log_draft_images(owner_id,profile_id,image_id,position) values('"
                + upgradeOwner
                + "','"
                + upgradeProfile
                + "','"
                + image
                + "',"
                + i
                + ")");
      }
      Files.copy(
          Path.of("src/main/resources/db/migration/V114__log_multi_image_attachments.sql"),
          dir.resolve("V114__log_multi_image_attachments.sql"));
      assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
      flyway.validate();
      assertThat(flyway.migrate().migrationsExecuted).isZero();
      try (var r =
          statement.executeQuery(
              "select text,(select count(*) from log_post_images) n,(select count(*) from"
                  + " log_draft_images) d from log_posts")) {
        r.next();
        assertThat(r.getString("text")).isEqualTo("post preserved");
        assertThat(r.getInt("n")).isEqualTo(4);
        assertThat(r.getInt("d")).isEqualTo(4);
      }
      try (var r = statement.executeQuery("select body from sentinel where id=1")) {
        r.next();
        assertThat(r.getString(1)).isEqualTo("preserved");
      }
    } finally {
      db.execute("drop schema " + other + " cascade");
      Files.deleteIfExists(dir.resolve("V108__log_v4.sql"));
      Files.deleteIfExists(dir.resolve("V114__log_multi_image_attachments.sql"));
      Files.deleteIfExists(dir);
    }
  }

  void postWithImage(UUID p, UUID image) {
    s.createPost(p, Map.of("id", UUID.randomUUID(), "text", "kept", "images", List.of(image)));
  }

  UUID readyImage(UUID p) {
    try {
      UUID id = UUID.randomUUID();
      String hash =
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(TestObjects.PNG));
      s.ticket(
          p,
          Map.of(
              "id",
              id,
              "name",
              "photo.png",
              "sizeBytes",
              TestObjects.PNG.length,
              "sha256",
              hash,
              "mime",
              "image/png"));
      var row = s.image(OWNER, p, id);
      objects.bytes.put(row.get("staging_key").toString(), TestObjects.PNG);
      s.complete(p, id);
      return id;
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  static class TestObjects implements ObjectStorage {
    static final byte[] PNG =
        Base64.getDecoder()
            .decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII=");
    final Map<String, byte[]> bytes = new ConcurrentHashMap<>();
    final Set<String> deleted = ConcurrentHashMap.newKeySet();

    public boolean enabled() {
      return true;
    }

    public String newStagingKey(UUID o) {
      return "log/test/" + o + "/staging/" + UUID.randomUUID();
    }

    public String newFinalKey(UUID o) {
      return "log/test/" + o + "/final/" + UUID.randomUUID();
    }

    public SignedTicket presignPut(UUID o, String key, FilePolicy.Claim c) {
      return new SignedTicket(
          URI.create("https://example.invalid"), Instant.now().plusSeconds(600), Map.of());
    }

    public FilePolicy.Verified promoteAndVerify(
        UUID o, String staging, String key, FilePolicy.Claim c) {
      try {
        var data = bytes.get(staging);
        var verified = FilePolicy.verify(new ByteArrayInputStream(data), c);
        bytes.put(key, data);
        return verified;
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    }

    public SignedTicket presignGet(UUID o, String key, String name) {
      throw new UnsupportedOperationException();
    }

    public void download(UUID o, String key, long size, OutputStream destination) {
      try {
        destination.write(bytes.get(key));
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    }

    public void delete(UUID o, String key) {
      bytes.remove(key);
      deleted.add(key);
    }
  }
}
