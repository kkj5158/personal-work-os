package com.kafka.backend.log;

import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.shareddesk.storage.*;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * All mutations serialize per POS owner. Revisions protect edits made on another device. Every
 * identifier lookup includes BOTH owner and profile; DB composite FKs enforce the same boundary.
 */
@Service
public class LogService {
  final LogDatabase db;
  private final JdbcTemplate jdbc;
  private final boolean diet;
  private final boolean sharedDietJournal;
  final CurrentUserProvider users;
  final LogStorage storage;
  final TransactionTemplate tx;
  static final long MAX_IMAGE_BYTES = 18L * 1024 * 1024;

  @org.springframework.beans.factory.annotation.Value("${LOG_MAX_IMAGES_PER_POST:20}")
  int configuredMaxImagesPerPost = 20;

  int maxImagesPerPost() {
    return Math.clamp(configuredMaxImagesPerPost, 1, 100);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public LogService(
      JdbcTemplate db,
      CurrentUserProvider users,
      LogStorage storage,
      PlatformTransactionManager manager) {
    this(db, users, storage, new TransactionTemplate(manager), false, false, 20);
  }

  private LogService(JdbcTemplate jdbc, CurrentUserProvider users, LogStorage storage,
                     TransactionTemplate tx, boolean diet, boolean sharedDietJournal, int maxImages) {
    this.jdbc = jdbc;
    this.db = new LogDatabase(jdbc, diet, sharedDietJournal);
    this.users = users;
    this.storage = storage;
    this.tx = tx;
    this.diet = diet;
    this.sharedDietJournal = sharedDietJournal;
    this.configuredMaxImagesPerPost = maxImages;
  }

  LogService dietScope() {
    return new LogService(jdbc, users, storage, tx, true, sharedJournal(), configuredMaxImagesPerPost);
  }

  public boolean sharedJournal() {
    return Boolean.TRUE.equals(jdbc.queryForObject(
        "select activated_at is not null from diet_log.log_cutover", Boolean.class));
  }

  boolean lockCutoverForMaintenance() {
    return Boolean.TRUE.equals(jdbc.queryForObject(
        "select activated_at is not null from diet_log.log_cutover for share", Boolean.class));
  }

  boolean legacyDietJournal() {
    return diet && !sharedDietJournal;
  }

  String avatarColumn() {
    return legacyDietJournal() ? "diet_avatar_id" : "avatar_id";
  }

  UUID owner() {
    return users.getCurrentUserId();
  }

  <T> T locked(UUID owner, Supplier<T> work) {
    return tx.execute(status -> {
      jdbc.update(
          "insert into public.log_workspaces(owner_id) values(?) on conflict(owner_id) do nothing", owner);
      jdbc.queryForObject(
          "select owner_id from public.log_workspaces where owner_id=? for update", UUID.class, owner);
      if (legacyDietJournal() && sharedJournal())
        throw error(409, "LOG 저장 경로가 변경되었습니다. 다시 시도해주세요.");
      if (diet) jdbc.update(
          "insert into diet_log.log_workspaces(owner_id) values(?) on conflict(owner_id) do nothing", owner);
      return work.get();
    });
  }

  static LogException error(int status, String message) {
    return new LogException(status, message);
  }

  static UUID uuid(Object value) {
    try {
      return UUID.fromString(String.valueOf(value));
    } catch (RuntimeException e) {
      throw error(400, "올바른 기록 ID가 아닙니다.");
    }
  }

  static String text(Map<String, Object> body, String name, int max, boolean required) {
    Object value = body.get(name);
    if (value != null && !(value instanceof String)) throw error(400, "입력 형식을 확인해주세요.");
    String text = value == null ? "" : (String) value;
    if (text.length() > max || text.indexOf('\0') >= 0 || (required && text.isBlank()))
      throw error(400, "입력 길이와 필수 항목을 확인해주세요.");
    return text;
  }

  static long number(Object value) {
    if (!(value instanceof Number n)) throw error(400, "버전·크기를 확인해주세요.");
    try {
      long result = new java.math.BigDecimal(n.toString()).longValueExact();
      if (result < 0) throw new ArithmeticException();
      return result;
    } catch (ArithmeticException | NumberFormatException invalid) {
      throw error(400, "버전·크기를 확인해주세요.");
    }
  }

  static Instant date(Object value) {
    if (value == null) return Instant.now();
    try {
      Instant d =
          value instanceof Number n
              ? Instant.ofEpochMilli(n.longValue())
              : Instant.parse(value.toString());
      if (d.isBefore(Instant.parse("1900-01-01T00:00:00Z"))
          || d.isAfter(Instant.now().plusSeconds(86400))) throw new IllegalArgumentException();
      return d;
    } catch (RuntimeException e) {
      throw error(400, "기록 날짜를 확인해주세요.");
    }
  }

  Map<String, Object> one(String sql, Object... args) {
    var rows = db.queryForList(sql, args);
    if (rows.isEmpty()) throw error(404, "기록을 찾을 수 없습니다.");
    return rows.getFirst();
  }

  Map<String, Object> profile(UUID o, UUID p) {
    return one("select * from log_profiles where owner_id=? and id=? and deleted_at is null", o, p);
  }

  Map<String, Object> post(UUID o, UUID p, UUID id) {
    profile(o, p);
    return one("select * from log_posts where owner_id=? and profile_id=? and id=?", o, p, id);
  }

  static void revision(Map<String, Object> row, Map<String, Object> b) {
    if (number(b.get("revision")) != ((Number) row.get("revision")).longValue())
      throw error(409, "다른 기기에서 변경된 기록입니다. 입력을 복사한 뒤 새로고침해주세요.");
  }

  List<UUID> images(UUID o, UUID p, Map<String, Object> b) {
    Object raw = b.getOrDefault("images", List.of());
    if (!(raw instanceof List<?> arr) || arr.size() > maxImagesPerPost())
      throw error(400, "사진은 최대 " + maxImagesPerPost() + "장까지 첨부할 수 있습니다.");
    var ids = arr.stream().map(LogService::uuid).toList();
    if (new HashSet<>(ids).size() != ids.size()) throw error(400, "중복 사진을 확인해주세요.");
    for (UUID id : ids)
      one(
          "select id from log_images where owner_id=? and profile_id=? and id=? and state='READY'",
          o,
          p,
          id);
    return ids;
  }

  Map<String, Object> profileView(Map<String, Object> r) {
    var result = new LinkedHashMap<String, Object>();
    result.put("id", r.get("id"));
    result.put("name", r.get("name"));
    result.put("handle", r.get("handle"));
    result.put("bio", r.get("bio"));
    result.put("avatar", avatar(r));
    result.put("revision", r.get("revision"));
    return result;
  }

  private static UUID avatar(Map<String, Object> row) {
    for (String column : List.of("avatar_id", "diet_avatar_id", "journal_avatar_id")) {
      if (row.get(column) instanceof UUID id) return id;
    }
    return null;
  }

  private static final String PROFILE_ORDER = "manual_rank nulls last,created_at,id";
  private static final Set<String> ENTRY_KEYS = Set.of("BLOG", "DIET", "MONEY", "STUDY", "WORK", "TRAINING");

  public record EntryProfiles(UUID ownerId, long revision, Map<String, UUID> selections) {}

  private EntryProfiles entryProfiles(UUID owner) {
    var rows = jdbc.queryForList("""
        select coalesce(w.entry_profiles_revision,0) as revision,e.entry_key,p.id
        from (select cast(? as uuid) as owner_id) requested
        left join public.log_workspaces w using (owner_id)
        left join public.log_entry_profiles e using (owner_id)
        left join public.log_profiles p on p.owner_id=e.owner_id and p.id=e.profile_id and p.deleted_at is null
        """, owner);
    Map<String, UUID> selections = new LinkedHashMap<>();
    for (var row : rows) {
      if (row.get("id") instanceof UUID id) selections.put((String) row.get("entry_key"), id);
    }
    return new EntryProfiles(owner, ((Number) rows.getFirst().get("revision")).longValue(), selections);
  }

  public EntryProfiles updateEntryProfiles(Map<String, Object> body) {
    UUID owner = owner();
    long revision = number(body.get("revision"));
    if (!(body.get("changes") instanceof Map<?, ?> changes) || changes.isEmpty()
        || !ENTRY_KEYS.containsAll(changes.keySet()))
      throw error(400, "LOG 화면을 확인해주세요.");
    Map<String, UUID> requested = new LinkedHashMap<>();
    for (var change : changes.entrySet()) {
      requested.put((String) change.getKey(), change.getValue() == null ? null : uuid(change.getValue()));
    }
    return locked(owner, () -> {
      var current = entryProfiles(owner);
      for (UUID id : requested.values()) {
        if (id != null) profile(owner, id);
      }
      requested.entrySet().removeIf(change ->
          Objects.equals(change.getValue(), current.selections().get(change.getKey())));
      if (requested.isEmpty()) return current;
      if (revision != current.revision())
        throw error(409, "다른 곳에서 진입 프로필 설정을 변경했습니다. 최신 설정을 확인하고 다시 저장해주세요.");
      for (var change : requested.entrySet()) {
        if (change.getValue() == null) {
          jdbc.update("delete from public.log_entry_profiles where owner_id=? and entry_key=?", owner, change.getKey());
        } else {
          jdbc.update("""
              insert into public.log_entry_profiles(owner_id,entry_key,profile_id) values(?,?,?)
              on conflict(owner_id,entry_key) do update set profile_id=excluded.profile_id
              """, owner, change.getKey(), change.getValue());
        }
      }
      jdbc.update("update public.log_workspaces set entry_profiles_revision=entry_profiles_revision+1 where owner_id=?", owner);
      return entryProfiles(owner);
    });
  }

  public Map<String, Object> state() {
    UUID o = owner();
    var rows = db.queryForList("""
        select p.*,w.active_profile_id,coalesce(shared.profile_order_revision,0) as order_revision
        from (select cast(? as uuid) as owner_id) requested
        left join public.log_workspaces shared on shared.owner_id=requested.owner_id
        left join log_workspaces w on w.owner_id=requested.owner_id
        left join log_profiles p on p.owner_id=requested.owner_id and p.deleted_at is null
        order by p.manual_rank nulls last,p.created_at,p.id
        """, o);
    var result = new LinkedHashMap<String, Object>();
    result.put("ownerId", o);
    result.put("profileOrderRevision", rows.getFirst().get("order_revision"));
    result.put("profiles", rows.stream().filter(row -> row.get("id") != null).map(this::profileView).toList());
    result.put("activeProfileId", rows.getFirst().get("active_profile_id"));
    result.put("storageEnabled", storage.objects.enabled());
    result.put("maxImagesPerPost", maxImagesPerPost());
    result.put("maxImageBytes", MAX_IMAGE_BYTES);
    result.put("sharedJournal", sharedJournal());
    result.put("entryProfiles", entryProfiles(o));
    return result;
  }

  private void bumpProfileOrder(UUID owner) {
    jdbc.update("update public.log_workspaces set profile_order_revision=profile_order_revision+1 where owner_id=?", owner);
  }

  public Map<String, Object> reorderProfiles(Map<String, Object> body) {
    UUID owner = owner();
    return locked(owner, () -> {
      if (!(body.get("orderedProfileIds") instanceof List<?> values) || values.isEmpty() || values.size() > 30)
        throw error(400, "프로필 순서를 확인해주세요.");
      var ids = values.stream().map(LogService::uuid).toList();
      var live = jdbc.queryForList("select id from public.log_profiles where owner_id=? and deleted_at is null order by "
          + PROFILE_ORDER, UUID.class, owner);
      if (ids.size() != live.size() || !new HashSet<>(ids).equals(new HashSet<>(live)))
        throw error(409, "프로필 목록이 변경되었습니다. 현재 목록을 확인해주세요.");
      long expected = number(body.get("revision"));
      if (live.equals(ids)) return state();
      long current = jdbc.queryForObject(
          "select profile_order_revision from public.log_workspaces where owner_id=?", Long.class, owner);
      if (expected != current) throw error(409, "다른 기기에서 프로필 순서를 변경했습니다.");
      for (int index = 0; index < ids.size(); index++)
        jdbc.update("update public.log_profiles set manual_rank=? where owner_id=? and id=?",
            index, owner, ids.get(index));
      bumpProfileOrder(owner);
      return state();
    });
  }

  public Map<String, Object> createProfile(Map<String, Object> b) {
    UUID o = owner(), id = uuid(b.get("id"));
    return locked(
        o,
        () -> {
          var existing =
              db.queryForList(
                  "select * from log_profiles where owner_id=? and id=? and deleted_at is null",
                  o,
                  id);
          if (!existing.isEmpty()) return profileView(existing.getFirst());
          if (db.queryForObject(
                  "select count(*) from log_profiles where owner_id=? and deleted_at is null",
                  Integer.class,
                  o)
              >= 30) throw error(400, "프로필은 최대 30개입니다.");
          String name = text(b, "name", 100, true).strip(),
              handle = handle(o, id, b),
              bio = text(b, "bio", 4000, false);
          insertProfile(o, id, name, handle, bio);
          db.update(
              "update log_workspaces set active_profile_id=coalesce(active_profile_id,?) where"
                  + " owner_id=?",
              id,
              o);
          return profileView(profile(o, id));
        });
  }

  private void insertProfile(UUID owner, UUID id, String name, String handle, String bio) {
    jdbc.update("""
        insert into public.log_profiles(id,owner_id,name,handle,bio,manual_rank)
        values(?,?,?,?,?,(select max(manual_rank)+1 from public.log_profiles
                          where owner_id=? and deleted_at is null))
        """, id, owner, name, handle, bio, owner);
    jdbc.update("insert into public.log_drafts(owner_id,profile_id) values(?,?)", owner, id);
    jdbc.update("insert into diet_log.log_drafts(owner_id,profile_id) values(?,?)", owner, id);
    bumpProfileOrder(owner);
  }

  String handle(UUID o, UUID p, Map<String, Object> b) {
    String handle = text(b, "handle", 32, true).strip().replaceFirst("^@", "");
    if (!handle.matches("[a-zA-Z0-9_.가-힣]{1,32}"))
      throw error(400, "사용자 이름은 문자·숫자·점·밑줄만 사용할 수 있습니다.");
    if (db.queryForObject(
            "select count(*) from log_profiles where owner_id=? and lower(handle)=lower(?) and"
                + " id<>?",
            Integer.class,
            o,
            handle,
            p)
        > 0) throw error(409, "이미 사용 중인 사용자 이름입니다.");
    return handle;
  }

  public Map<String, Object> updateProfile(UUID p, Map<String, Object> b) {
    UUID o = owner();
    return locked(
        o,
        () -> {
          var r = profile(o, p);
          revision(r, b);
          UUID avatar = b.get("avatar") == null ? null : uuid(b.get("avatar"));
          var oldAvatar = avatar(r);
          if (avatar != null && !avatar.equals(oldAvatar))
            one(
                "select id from log_images where owner_id=? and profile_id=? and id=? and"
                    + " state='READY'",
                o,
                p,
                avatar);
          var requestedHandle = text(b, "handle", 32, true).strip().replaceFirst("^@", "");
          boolean sameImage = Objects.equals(avatar, oldAvatar);
          db.update(
              "update log_profiles set name=?,handle=?,bio=?,avatar_id=?,diet_avatar_id=?,journal_avatar_id=?,revision=revision+1 where"
                  + " owner_id=? and id=?",
              text(b, "name", 100, true).strip(),
              requestedHandle.equals(r.get("handle")) ? requestedHandle : handle(o, p, b),
              text(b, "bio", 4000, false),
              sameImage ? r.get("avatar_id") : legacyDietJournal() ? null : avatar,
              sameImage ? r.get("diet_avatar_id") : legacyDietJournal() ? avatar : null,
              sameImage ? r.get("journal_avatar_id") : null,
              o,
              p);
          return profileView(profile(o, p));
        });
  }

  public Map<String, Object> activate(UUID p) {
    UUID o = owner();
    return locked(
        o,
        () -> {
          profile(o, p);
          db.update("update log_workspaces set active_profile_id=? where owner_id=?", p, o);
          return state();
        });
  }

  public record DietIdentity(UUID id, String name, String bio, UUID journalAvatar, long revision) {}

  public DietIdentity dietIdentity() {
    return jdbc.query("""
        select p.id,p.name,p.bio,p.journal_avatar_id,p.revision from public.log_profiles p
        left join diet_log.log_workspaces w on w.owner_id=p.owner_id
        where p.owner_id=? and p.deleted_at is null
        order by (p.id=w.active_profile_id) desc nulls last,p.created_at,p.id limit 1
        """, (r, n) -> new DietIdentity(r.getObject("id", UUID.class), r.getString("name"),
        r.getString("bio"), r.getObject("journal_avatar_id", UUID.class), r.getLong("revision")), owner())
        .stream().findFirst().orElse(new DietIdentity(null, "", "", null, 0));
  }

  /** Compatibility writes from the DIET presentation API use the selected shared profile. */
  public void updateDietIdentity(UUID expectedId, Long expectedRevision, String name, String bio,
                                 boolean changePhoto, UUID mediaId) {
    UUID owner = owner();
    dietScope().locked(owner, () -> {
      var current = dietIdentity();
      if (expectedRevision != null && (!Objects.equals(expectedId, current.id()) ||
          expectedRevision != current.revision()))
        throw error(409, "프로필이 변경되었습니다. 다시 불러오세요.");
      UUID id = current.id();
      if (id == null) {
        if ((name == null || name.isBlank()) && (bio == null || bio.isBlank()) && mediaId == null) return null;
        id = UUID.randomUUID();
        String handle = "diet." + id.toString().replace("-", "").substring(0, 27);
        insertProfile(owner, id, name == null || name.isBlank() ? "다이어트 프로필" : name, handle, bio == null ? "" : bio);
        jdbc.update("update diet_log.log_workspaces set active_profile_id=? where owner_id=?", id, owner);
      } else if (name != null && (!current.name().equals(name) || !current.bio().equals(bio))) {
        jdbc.update("update public.log_profiles set name=?,bio=?,revision=revision+1 where owner_id=? and id=?",
            name.isBlank() ? "다이어트 프로필" : name, bio, owner, id);
      }
      if (changePhoto) {
        jdbc.update("""
            update public.log_profiles set avatar_id=null,diet_avatar_id=null,journal_avatar_id=?,revision=revision+1
            where owner_id=? and id=?
            """, mediaId, owner, id);
      }
      return null;
    });
  }

  public Map<String, Object> deleteProfile(UUID p, Map<String, Object> b) {
    UUID o = owner();
    return locked(
        o,
        () -> {
          var r = profile(o, p);
          revision(r, b);
          if (!Boolean.TRUE.equals(b.get("confirm"))) throw error(400, "프로필 삭제 확인이 필요합니다.");
          if (Boolean.TRUE.equals(jdbc.queryForObject("""
              select exists(select 1 from public.log_posts where owner_id=? and profile_id=?
                            union all select 1 from diet_log.log_posts where owner_id=? and profile_id=?
                              and not exists(select 1 from diet_log.log_cutover where activated_at is not null)
                            union all select 1 from public.log_drafts where owner_id=? and profile_id=? and (text<>'' or cardinality(thread_parts)>0)
                            union all select 1 from diet_log.log_drafts where owner_id=? and profile_id=? and (text<>'' or cardinality(thread_parts)>0)
                            union all select 1 from public.log_draft_images where owner_id=? and profile_id=?
                            union all select 1 from diet_log.log_draft_images where owner_id=? and profile_id=?
                            union all select 1 from diet_log.threads_publications where owner_id=? and profile_id=?)
              """, Boolean.class, o,p,o,p,o,p,o,p,o,p,o,p,o,p)))
            throw error(409, "LOG 또는 다이어트 LOG에 기록이 남아 있는 프로필은 삭제할 수 없습니다.");
          var rest =
              db.queryForList(
                  "select id from log_profiles where owner_id=? and deleted_at is null and id<>?"
                      + " order by " + PROFILE_ORDER,
                  o,
                  p);
          if (rest.isEmpty()) throw error(409, "마지막 프로필은 삭제할 수 없습니다. 새 프로필을 먼저 추가해주세요.");
          Object fallback = rest.getFirst().get("id");
          jdbc.update("update public.log_workspaces set active_profile_id=? where owner_id=? and active_profile_id=?", fallback, o, p);
          jdbc.update("update diet_log.log_workspaces set active_profile_id=? where owner_id=? and active_profile_id=?", fallback, o, p);
          db.update(
              "update log_profiles set deleted_at=current_timestamp,revision=revision+1 where"
                  + " owner_id=? and id=?",
              o,
              p);
          bumpProfileOrder(o);
          return state();
        });
  }

  List<UUID> postImages(UUID o, UUID p, UUID id) {
    return db.queryForList(
        "select image_id from log_post_images where owner_id=? and profile_id=? and post_id=? order"
            + " by position",
        UUID.class,
        o,
        p,
        id);
  }

  static Object millis(Object value) {
    return value instanceof Timestamp ts
        ? ts.getTime()
        : value instanceof java.time.OffsetDateTime d ? d.toInstant().toEpochMilli() : value;
  }

  Map<String, Object> replyView(Map<String, Object> r) {
    var v = new LinkedHashMap<String, Object>();
    for (String key : List.of("id", "text", "revision")) v.put(key, r.get(key));
    v.put("createdAt", millis(r.get("created_at")));
    v.put("updatedAt", millis(r.get("updated_at")));
    return v;
  }

  Map<String, Object> postView(UUID o, UUID p, Map<String, Object> r) {
    UUID id = (UUID) r.get("id");
    return postView(r, postImages(o, p, id),
        db.queryForObject("select count(*) from log_replies where owner_id=? and profile_id=? and post_id=?",
            Integer.class, o, p, id),
        db.queryForList("""
            select * from log_replies where owner_id=? and profile_id=? and post_id=?
            order by created_at,id limit 3
            """, o, p, id));
  }

  private Map<String, Object> postView(Map<String, Object> r, List<UUID> images, int count,
                                       List<Map<String, Object>> replies) {
    var v = new LinkedHashMap<String, Object>();
    for (String key : List.of("id", "text", "revision", "liked", "saved", "pinned", "archived"))
      v.put(key, r.get(key));
    for (var key :
        Map.of("createdAt", "created_at", "updatedAt", "updated_at", "repostedAt", "reposted_at")
            .entrySet()) v.put(key.getKey(), millis(r.get(key.getValue())));
    v.put("dietOrigin", legacyDietJournal() || Boolean.TRUE.equals(r.get("diet_origin")));
    v.put("images", images);
    v.put("replyCount", count);
    v.put("replies", replies.stream().map(this::replyView).toList());
    return v;
  }

  public Map<String, Object> feed(UUID p, String filter, String query, int offset, int limit) {
    return feed(p, filter, query, offset, limit, false);
  }

  public Map<String, Object> feed(
      UUID p, String filter, String query, int offset, int limit, boolean chronological) {
    UUID o = owner();
    profile(o, p);
    if (offset < 0 || offset > 1000000 || limit < 1 || limit > 50 || query.length() > 200)
      throw error(400, "검색 범위를 확인해주세요.");
    String clause =
        switch (filter) {
          case "threads" -> "not archived";
          case "media" ->
              "not archived and exists(select 1 from log_post_images m where"
                  + " m.post_id=log_posts.id)";
          case "replies" ->
              "not archived and exists(select 1 from log_replies r where r.post_id=log_posts.id)";
          case "reposts" -> "not archived and reposted_at is not null";
          case "saved" -> "not archived and saved";
          case "liked" -> "not archived and liked";
          case "archive" -> "archived";
          default -> throw error(400, "보기 항목을 확인해주세요.");
        };
    String where =
        " where owner_id=? and profile_id=? and "
            + clause
            + " and (position(lower(?) in lower(text))>0 or exists(select 1 from log_replies r"
            + " where r.post_id=log_posts.id and position(lower(?) in lower(r.text))>0))";
    var rows =
        db.queryForList(
            "select * from log_posts"
                + where
                + (chronological
                    ? " order by created_at desc,id desc limit ? offset ?"
                    : " order by pinned desc,created_at desc,id limit ? offset ?"),
            o,
            p,
            query,
            query,
            limit + 1,
            offset);
    boolean more = rows.size() > limit;
    var result = new LinkedHashMap<String, Object>();
    result.put("posts", rows.stream().limit(limit).map(r -> postView(o, p, r)).toList());
    result.put("nextOffset", more ? offset + limit : null);
    result.put(
        "total",
        db.queryForObject(
            "select count(*) from log_posts" + where, Integer.class, o, p, query, query));
    result.put("stats", stats(o, p));
    return result;
  }

  private static final int GROUP_PREVIEW = 8;
  private static final int GROUP_PAGE = 30;

  public Map<String, Object> groupedFeed(UUID p, int offset, int limit) {
    UUID o = owner();
    profile(o, p);
    if (legacyDietJournal() || offset < 0 || offset > 1000000 || limit < 1 || limit > 30)
      throw error(400, "스레드 보기 범위를 확인해주세요.");
    var rows = db.queryForList("""
        with groups as (
          select coalesce(thread_root_id,id) root, bool_or(pinned) pinned_group,
                 max(created_at) activity, count(*) part_count
          from log_posts where owner_id=? and profile_id=? and not archived
          group by coalesce(thread_root_id,id)
          order by pinned_group desc,activity desc,root
          limit ? offset ?
        )
        select member.*,g.root,g.part_count from groups g
        cross join lateral (
          select * from log_posts where owner_id=? and profile_id=? and not archived
          and coalesce(thread_root_id,id)=g.root
          order by coalesce(thread_position,0),id limit ?
        ) member
        order by g.pinned_group desc,g.activity desc,g.root,coalesce(member.thread_position,0),member.id
        """, o, p, limit + 1, offset, o, p, GROUP_PREVIEW);
    var byRoot = new LinkedHashMap<UUID, List<Map<String, Object>>>();
    for (var row : rows)
      byRoot.computeIfAbsent((UUID) row.get("root"), key -> new ArrayList<>()).add(row);
    var visible = byRoot.values().stream().limit(limit).flatMap(List::stream).toList();
    var posts = batchPostViews(o, p, visible);
    var groups = byRoot.entrySet().stream().limit(limit).map(entry -> {
      var members = entry.getValue();
      int total = ((Number) members.getFirst().get("part_count")).intValue();
      return groupView(entry.getKey(), members, posts, total, 0);
    }).toList();
    var stats = stats(o, p);
    var result = new LinkedHashMap<String, Object>();
    result.put("posts", List.of());
    result.put("groups", groups);
    result.put("nextOffset", byRoot.size() > limit ? offset + limit : null);
    result.put("total", stats.get("posts"));
    result.put("stats", stats);
    return result;
  }

  public Map<String, Object> group(UUID p, UUID id, int offset) {
    return group(p, id, offset, false);
  }

  public Map<String, Object> group(UUID p, UUID id, int offset, boolean around) {
    UUID o = owner(), root = threadRoot(o, p, id);
    if (offset < 0 || offset > 1000000) throw error(400, "스레드 보기 범위를 확인해주세요.");
    if (around) {
      int before = db.queryForObject("""
          select count(*) from log_posts member join log_posts target on target.id=?
          where member.owner_id=? and member.profile_id=? and not member.archived
            and coalesce(member.thread_root_id,member.id)=?
            and coalesce(member.thread_position,0)<coalesce(target.thread_position,0)
          """, Integer.class, id, o, p, root);
      offset = before / GROUP_PAGE * GROUP_PAGE;
    }
    var rows = db.queryForList("""
        select *,count(*) over() part_count from log_posts
        where owner_id=? and profile_id=? and not archived and coalesce(thread_root_id,id)=?
        order by coalesce(thread_position,0),id limit ? offset ?
        """, o, p, root, GROUP_PAGE, offset);
    int total = rows.isEmpty() ? offset : ((Number) rows.getFirst().get("part_count")).intValue();
    return groupView(root, rows, batchPostViews(o, p, rows), total, offset);
  }

  private Map<String, Object> groupView(UUID root, List<Map<String, Object>> rows,
      Map<UUID, Map<String, Object>> posts, int total, int offset) {
    var group = new LinkedHashMap<String, Object>();
    group.put("rootId", root);
    group.put("parts", rows.stream().map(row -> posts.get(row.get("id"))).toList());
    group.put("total", total);
    group.put("startOffset", offset);
    group.put("nextOffset", offset + rows.size() < total ? offset + rows.size() : null);
    return group;
  }

  private record Batch(Object[] args, String ids) {}

  private Batch batch(UUID o, UUID p, List<Map<String, Object>> rows) {
    var ids = rows.stream().map(row -> row.get("id")).toList();
    var args = new ArrayList<Object>();
    args.add(o);
    args.add(p);
    args.addAll(ids);
    return new Batch(args.toArray(), String.join(",", Collections.nCopies(ids.size(), "?")));
  }

  private Map<UUID, List<UUID>> batchImages(Batch batch) {
    var images = new HashMap<UUID, List<UUID>>();
    db.queryForList("select post_id,image_id from log_post_images where owner_id=? and profile_id=?"
        + " and post_id in (" + batch.ids() + ") order by post_id,position", batch.args())
        .forEach(row -> images.computeIfAbsent((UUID) row.get("post_id"), key -> new ArrayList<>())
            .add((UUID) row.get("image_id")));
    return images;
  }

  private Map<UUID, Map<String, Object>> batchPostViews(UUID o, UUID p, List<Map<String, Object>> rows) {
    if (rows.isEmpty()) return Map.of();
    var batch = batch(o, p, rows);
    var images = batchImages(batch);
    var previews = new HashMap<UUID, List<Map<String, Object>>>();
    var counts = new HashMap<UUID, Integer>();
    db.queryForList("""
        select * from (select r.*,count(*) over(partition by post_id) reply_count,
            row_number() over(partition by post_id order by created_at,id) position
            from log_replies r where owner_id=? and profile_id=? and post_id in (%s)
        ) ranked where position<=3 order by post_id,position
        """.formatted(batch.ids()), batch.args()).forEach(row -> {
          UUID id = (UUID) row.get("post_id");
          previews.computeIfAbsent(id, key -> new ArrayList<>()).add(row);
          counts.put(id, ((Number) row.get("reply_count")).intValue());
        });
    var result = new HashMap<UUID, Map<String, Object>>();
    for (var row : rows) {
      UUID id = (UUID) row.get("id");
      result.put(id, postView(row, images.getOrDefault(id, List.of()),
          counts.getOrDefault(id, 0), previews.getOrDefault(id, List.of())));
    }
    return result;
  }

  Map<String, Object> stats(UUID o, UUID p) {
    return Map.of(
        "posts",
        db.queryForObject(
            "select count(*) from log_posts where owner_id=? and profile_id=? and not archived",
            Integer.class,
            o,
            p),
        "replies",
        db.queryForObject(
            "select count(*) from log_replies r join log_posts p on r.post_id=p.id where"
                + " r.owner_id=? and r.profile_id=? and not p.archived",
            Integer.class,
            o,
            p),
        "media",
        db.queryForObject(
            "select count(*) from log_post_images m join log_posts p on m.post_id=p.id where"
                + " m.owner_id=? and m.profile_id=? and not p.archived",
            Integer.class,
            o,
            p),
        "liked",
        db.queryForObject(
            "select count(*) from log_posts where owner_id=? and profile_id=? and liked and not"
                + " archived",
            Integer.class,
            o,
            p),
        "days",
        db
            .queryForList(
                "select cast(created_at as date) as day,count(*) as count from log_posts where"
                    + " owner_id=? and profile_id=? and not archived and"
                    + " created_at>=current_timestamp-interval '7 days' group by cast(created_at as"
                    + " date) order by day",
                o,
                p)
            .stream()
            .map(r -> Map.of("day", r.get("day").toString(), "count", r.get("count")))
            .toList());
  }

  public Map<String, Object> getPost(UUID p, UUID id) {
    UUID o = owner();
    return postView(o, p, post(o, p, id));
  }

  private UUID threadRoot(UUID o, UUID p, UUID id) {
    if (legacyDietJournal()) throw error(404, "기록을 찾을 수 없습니다.");
    var target = post(o, p, id);
    return target.get("thread_root_id") instanceof UUID root ? root : id;
  }

  private void rejectDeletedEntry(UUID owner, UUID profile, UUID id, String kind) {
    if (Boolean.TRUE.equals(jdbc.queryForObject("""
        select exists(select 1 from diet_log.log_deleted_entries
          where owner_id=? and profile_id=? and id=? and kind=?
            and (origin=? or exists(select 1 from diet_log.log_cutover where activated_at is not null)))
        """, Boolean.class, owner, profile, id, kind, legacyDietJournal() ? "DIET" : "BLOG")))
      throw error(409, "삭제된 기록을 다시 저장할 수 없습니다.");
  }

  public Map<String, Object> thread(UUID p, UUID id) {
    return thread(p, id, null);
  }

  public Map<String, Object> thread(UUID p, UUID id, Integer offset) {
    UUID o = owner(), root = threadRoot(o, p, id);
    if (offset != null && (offset < 0 || offset > 1000000))
      throw error(400, "스레드 보기 범위를 확인해주세요.");
    var parts = db.queryForList("""
        select id,text,created_at,count(*) over() part_count from log_posts
        where owner_id=? and profile_id=? and not archived and coalesce(thread_root_id,id)=?
        order by coalesce(thread_position,0),id limit ? offset ?
        """, o, p, root, offset == null ? Integer.MAX_VALUE : GROUP_PAGE, offset == null ? 0 : offset);
    if (parts.isEmpty() && (offset == null || offset == 0)) throw error(404, "기록을 찾을 수 없습니다.");
    var images = parts.isEmpty() ? Map.<UUID,List<UUID>>of() : batchImages(batch(o, p, parts));
    var result = new LinkedHashMap<String, Object>();
    result.put("rootId", root);
    result.put("parts", parts.stream().map(row -> Map.of("id", row.get("id"), "text", row.get("text"),
        "createdAt", millis(row.get("created_at")), "images", images.getOrDefault(row.get("id"), List.of()))).toList());
    if (offset != null) {
      int total = parts.isEmpty() ? offset : ((Number) parts.getFirst().get("part_count")).intValue();
      result.put("total", total);
      result.put("nextOffset", offset + parts.size() < total ? offset + parts.size() : null);
    }
    return result;
  }

  public void appendThread(UUID p, UUID id, Map<String, Object> body) {
    UUID o = owner();
    locked(o, () -> {
      UUID root = threadRoot(o, p, id);
      if (Boolean.TRUE.equals(post(o, p, id).get("archived")))
        throw error(409, "보관된 기록을 복원한 뒤 이어 쓸 수 있습니다.");
      UUID request = uuid(body.get("requestId"));
      var texts = parseParts(body.get("parts"), false);
      if (texts.isEmpty()) throw error(400, "이어 쓸 글을 입력해주세요.");
      String fingerprint = threadFingerprint(texts);
      int inserted = db.update(
          """
          insert into public.log_thread_appends(owner_id,profile_id,root_id,request_id,fingerprint)
          values (?,?,?,?,?) on conflict do nothing
          """, o, p, root, request, fingerprint);
      if (inserted == 0) {
        String saved = db.queryForObject(
            """
            select fingerprint from public.log_thread_appends
            where owner_id=? and profile_id=? and root_id=? and request_id=?
            """, String.class, o, p, root, request);
        if (!fingerprint.equals(saved)) throw error(409, "이미 사용한 저장 요청입니다. 다시 저장해주세요.");
        return null;
      }
      long position = db.queryForObject(
          """
          select coalesce(max(thread_position),0) from log_posts
          where owner_id=? and profile_id=? and thread_root_id=?
          """, Long.class, o, p, root);
      insertParts(o, p, root, position, texts);
      return null;
    });
  }

  private void insertParts(UUID o, UUID p, UUID root, long position, List<String> texts) {
    for (String value : texts) {
      db.update(
            """
            insert into log_posts(id,owner_id,profile_id,text,thread_root_id,thread_position,diet_origin)
            values (?,?,?,?,?,?,?)
            """, UUID.randomUUID(), o, p, value, root, ++position, sharedDietJournal);
    }
  }

  private static String threadFingerprint(List<String> texts) {
    try {
      // The existing text validator rejects NUL, so separators cannot occur inside a part.
      byte[] payload = String.join("\0", texts).getBytes(StandardCharsets.UTF_8);
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  void setPostImages(UUID o, UUID p, UUID id, List<UUID> images) {
    db.update(
        "delete from log_post_images where owner_id=? and profile_id=? and post_id=?", o, p, id);
    for (int i = 0; i < images.size(); i++)
      db.update(
          "insert into log_post_images(owner_id,profile_id,post_id,image_id,position)"
              + " values(?,?,?,?,?)",
          o,
          p,
          id,
          images.get(i),
          i);
  }

  /**
   * Publish plain study text using the current owner configuration under the workspace lock.
   * The surrounding learning transaction also owns this write.
   */
  public Optional<UUID> createStudyPost(String text, Instant createdAt) {
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Study LOG requires the active learning transaction.");
    UUID owner = owner();
    return locked(owner, () -> Optional.ofNullable(entryProfiles(owner).selections().get("STUDY"))
        .map(profile -> (UUID) createPost(profile, Map.of("id", UUID.randomUUID().toString(),
            "text", text, "createdAt", createdAt.toString())).get("id")));
  }

  public Map<String, Object> createPost(UUID p, Map<String, Object> b) {
    UUID o = owner(), id = uuid(b.get("id"));
    return locked(
        o,
        () -> {
          profile(o, p);
          boolean modernDraft = b.containsKey("parts");
          boolean localDraft = Boolean.TRUE.equals(b.get("localDraft"));
          List<String> parts = modernDraft ? parseParts(b.get("parts"), false) : List.of();
          if (localDraft && (!modernDraft || b.get("draftRevision") != null || diet))
            throw error(400, "기기 임시저장 게시 요청을 확인해주세요.");
          if (modernDraft && ((!localDraft && b.get("draftRevision") == null) || b.get("legacyKey") != null ||
              (legacyDietJournal() && !parts.isEmpty())))
            throw error(400, "스레드 게시 요청을 확인해주세요.");
          String fingerprint = modernDraft ? publishFingerprint(b, parts) : null;
          String receipt = jdbc.query("""
              select fingerprint from public.log_thread_publishes where owner_id=? and profile_id=? and request_id=?
              """, (row, index) -> row.getString(1), o, p, id).stream().findFirst().orElse(null);
          if (receipt != null && !receipt.equals(fingerprint)) throw error(409, "이미 사용한 게시 요청입니다.");
          var existing =
              db.queryForList(
                  "select * from log_posts where owner_id=? and profile_id=? and id=?", o, p, id);
          if (!existing.isEmpty()) {
            if (modernDraft && receipt == null) throw error(409, "이미 사용한 게시 요청입니다.");
            return postView(o, p, existing.getFirst());
          }
          if (receipt != null) throw error(409, "이미 게시된 뒤 삭제된 기록입니다.");
          rejectDeletedEntry(o, p, id, "log_posts");
          String text = text(b, "text", 50000, false);
          var images = images(o, p, b);
          if (text.isBlank() && images.isEmpty()) throw error(400, "글 또는 사진을 추가해주세요.");
          if (b.get("draftRevision") != null) {
            var draft = draftRow(o, p);
            revision(draft, Map.of("revision", b.get("draftRevision")));
            var savedParts = draftParts(draft);
            int end = savedParts.size();
            while (end > 0 && savedParts.get(end - 1).isBlank()) end--;
            if (modernDraft ? !parts.equals(savedParts.subList(0, end)) : !savedParts.isEmpty())
              throw error(409, "스레드 임시저장이 변경되었습니다. 입력을 확인해주세요.");
            if (modernDraft && (!text.equals(draft.get("text")) || !images.equals(draftImages(o, p))))
              throw error(409, "임시저장이 변경되었습니다. 입력을 확인해주세요.");
          }
          db.update(
              "insert into log_posts(id,owner_id,profile_id,text,created_at,legacy_key)"
                  + " values(?,?,?,?,?,?)",
              id,
              o,
              p,
              text,
              Timestamp.from(date(b.get("createdAt"))),
              b.get("legacyKey") == null ? null : text(b, "legacyKey", 180, true));
          if (sharedDietJournal)
            db.update("update log_posts set diet_origin=true where owner_id=? and profile_id=? and id=?", o, p, id);
          setPostImages(o, p, id, images);
          if (b.get("legacyKey") != null) {
            // One imported record, its flags and its discussion commit together. A retry returns it
            // unchanged.
            Object replies = b.getOrDefault("replies", List.of());
            if (!(replies instanceof List<?> list) || list.size() > 5000)
              throw error(400, "백업 답글 목록을 확인해주세요.");
            db.update(
                "update log_posts set"
                    + " liked=?,saved=?,pinned=?,archived=?,reposted_at=?,updated_at=? where"
                    + " owner_id=? and profile_id=? and id=?",
                Boolean.TRUE.equals(b.get("liked")),
                Boolean.TRUE.equals(b.get("saved")),
                Boolean.TRUE.equals(b.get("pinned")),
                Boolean.TRUE.equals(b.get("archived")),
                b.get("repostedAt") == null ? null : Timestamp.from(date(b.get("repostedAt"))),
                b.get("updatedAt") == null ? null : Timestamp.from(date(b.get("updatedAt"))),
                o,
                p,
                id);
            for (Object raw : list) {
              if (!(raw instanceof Map<?, ?> map)) throw error(400, "백업 답글 형식을 확인해주세요.");
              Map<String, Object> reply = new HashMap<>();
              for (var e : map.entrySet()) {
                if (!(e.getKey() instanceof String key)) throw error(400, "백업 답글을 확인해주세요.");
                reply.put(key, e.getValue());
              }
              db.update(
                  "insert into"
                      + " log_replies(id,owner_id,profile_id,post_id,text,created_at,updated_at)"
                      + " values(?,?,?,?,?,?,?)",
                  uuid(reply.get("id")),
                  o,
                  p,
                  id,
                  text(reply, "text", 3000, true),
                  Timestamp.from(date(reply.get("createdAt"))),
                  reply.get("updatedAt") == null
                      ? null
                      : Timestamp.from(date(reply.get("updatedAt"))));
            }
          }
          if (modernDraft) {
            insertParts(o, p, id, 0, parts);
            jdbc.update("""
                insert into public.log_thread_publishes(owner_id,profile_id,request_id,fingerprint) values (?,?,?,?)
                """, o, p, id, fingerprint);
          }
          if (b.get("draftRevision") != null) {
            db.update("delete from log_draft_images where owner_id=? and profile_id=?", o, p);
            db.update(
                "update log_drafts set text='',thread_parts='{}',revision=revision+1,updated_at=current_timestamp"
                    + " where owner_id=? and profile_id=?",
                o,
                p);
          }
          return postView(o, p, post(o, p, id));
        });
  }

  private String publishFingerprint(Map<String, Object> body, List<String> parts) {
    Object raw = body.getOrDefault("images", List.of());
    if (!(raw instanceof List<?> images)) throw error(400, "사진 목록을 확인해주세요.");
    var content = new ArrayList<String>();
    content.add(diet ? "diet" : "blog");
    content.add(Boolean.TRUE.equals(body.get("localDraft"))
        ? "local" : Long.toString(number(body.get("draftRevision"))));
    content.add(body.get("createdAt") == null ? "" : date(body.get("createdAt")).toString());
    content.add(text(body, "text", 50000, false));
    content.add(String.join(",", images.stream().map(i -> uuid(i).toString()).toList()));
    content.addAll(parts);
    return threadFingerprint(content);
  }

  public Map<String, Object> updatePost(UUID p, UUID id, Map<String, Object> b) {
    UUID o = owner();
    return locked(
        o,
        () -> {
          var row = post(o, p, id);
          String text = text(b, "text", 50000, false);
          var images = b.containsKey("images") ? images(o, p, b) : postImages(o, p, id);
          // Equivalent retry after a lost response acknowledges the already persisted edit.
          if (number(b.get("revision")) + 1 == ((Number) row.get("revision")).longValue()
              && text.equals(row.get("text"))
              && images.equals(postImages(o, p, id))) return postView(o, p, row);
          revision(row, b);
          if (text.isBlank() && images.isEmpty()) throw error(400, "글 또는 사진을 남겨주세요.");
          db.update(
              "update log_posts set text=?,revision=revision+1,updated_at=current_timestamp where"
                  + " owner_id=? and profile_id=? and id=?",
              text,
              o,
              p,
              id);
          setPostImages(o, p, id, images);
          return postView(o, p, post(o, p, id));
        });
  }

  public Map<String, Object> action(UUID p, UUID id, Map<String, Object> b) {
    UUID o = owner();
    return locked(
        o,
        () -> {
          var row = post(o, p, id);
          revision(row, b);
          String action = text(b, "action", 20, true);
          if (!(b.get("value") instanceof Boolean value)) throw error(400, "변경 상태를 확인해주세요.");
          if (Set.of("liked", "saved", "pinned", "archived").contains(action))
            db.update(
                "update log_posts set "
                    + action
                    + "=?,revision=revision+1 where owner_id=? and profile_id=? and id=?",
                value,
                o,
                p,
                id);
          else if (action.equals("reposted"))
            db.update(
                "update log_posts set reposted_at=?,revision=revision+1 where owner_id=? and"
                    + " profile_id=? and id=?",
                value ? Timestamp.from(Instant.now()) : null,
                o,
                p,
                id);
          else throw error(400, "지원하지 않는 동작입니다.");
          return postView(o, p, post(o, p, id));
        });
  }

  public void deletePost(UUID p, UUID id, Map<String, Object> b) {
    UUID o = owner();
    locked(
        o,
        () -> {
          revision(post(o, p, id), b);
          if (!Boolean.TRUE.equals(b.get("confirm"))) throw error(400, "삭제 확인이 필요합니다.");
          db.update("delete from log_posts where owner_id=? and profile_id=? and id=?", o, p, id);
          return null;
        });
  }

  public Map<String, Object> replies(UUID p, UUID id, int offset) {
    UUID o = owner();
    post(o, p, id);
    if (offset < 0 || offset > 100000) throw error(400, "답글 범위를 확인해주세요.");
    var rows =
        db.queryForList(
            "select * from log_replies where owner_id=? and profile_id=? and post_id=? order by"
                + " created_at,id limit 51 offset ?",
            o,
            p,
            id,
            offset);
    var v = new LinkedHashMap<String, Object>();
    v.put("replies", rows.stream().limit(50).map(this::replyView).toList());
    v.put("nextOffset", rows.size() > 50 ? offset + 50 : null);
    return v;
  }

  public Map<String, Object> createReply(UUID p, UUID postId, Map<String, Object> b) {
    UUID o = owner(), id = uuid(b.get("id"));
    return locked(
        o,
        () -> {
          post(o, p, postId);
          var existing =
              db.queryForList(
                  "select * from log_replies where owner_id=? and profile_id=? and post_id=? and"
                      + " id=?",
                  o,
                  p,
                  postId,
                  id);
          if (!existing.isEmpty()) return replyView(existing.getFirst());
          rejectDeletedEntry(o, p, id, "log_replies");
          if (db.queryForObject(
                  "select count(*) from log_replies where owner_id=? and profile_id=? and"
                      + " post_id=?",
                  Integer.class,
                  o,
                  p,
                  postId)
              >= 5000) throw error(400, "이 기록의 답글 한도에 도달했습니다.");
          db.update(
              "insert into log_replies(id,owner_id,profile_id,post_id,text,created_at)"
                  + " values(?,?,?,?,?,?)",
              id,
              o,
              p,
              postId,
              text(b, "text", 3000, true),
              Timestamp.from(date(b.get("createdAt"))));
          return replyView(
              one(
                  "select * from log_replies where owner_id=? and profile_id=? and id=?",
                  o,
                  p,
                  id));
        });
  }

  public Map<String, Object> replyFeed(UUID p, int offset, int limit) {
    UUID o = owner();
    profile(o, p);
    if (offset < 0 || offset > 1000000 || limit < 1 || limit > 50)
      throw error(400, "답글 범위를 확인해주세요.");
    var rows =
        db.queryForList(
            "select r.* from log_replies r join log_posts p on r.post_id=p.id where r.owner_id=?"
                + " and r.profile_id=? and not p.archived order by r.created_at desc,r.id limit ?"
                + " offset ?",
            o,
            p,
            limit + 1,
            offset);
    var result = new LinkedHashMap<String, Object>();
    result.put("posts", List.of());
    result.put(
        "replyEntries",
        rows.stream()
            .limit(limit)
            .map(r ->
                Map.of(
                    "reply",
                    replyView(r),
                    "post",
                    postView(o, p, post(o, p, (UUID) r.get("post_id")))))
            .toList());
    result.put("nextOffset", rows.size() > limit ? offset + limit : null);
    result.put("total", stats(o, p).get("replies"));
    result.put("stats", stats(o, p));
    return result;
  }

  public Map<String, Object> updateReply(
      UUID p, UUID postId, UUID id, Map<String, Object> b, boolean delete) {
    UUID o = owner();
    return locked(
        o,
        () -> {
          post(o, p, postId);
          var row =
              one(
                  "select * from log_replies where owner_id=? and profile_id=? and post_id=? and"
                      + " id=?",
                  o,
                  p,
                  postId,
                  id);
          revision(row, b);
          if (delete) {
            if (!Boolean.TRUE.equals(b.get("confirm"))) throw error(400, "삭제 확인이 필요합니다.");
            db.update(
                "delete from log_replies where owner_id=? and profile_id=? and post_id=? and id=?",
                o,
                p,
                postId,
                id);
            return Map.of("deleted", true);
          }
          db.update(
              "update log_replies set text=?,revision=revision+1,updated_at=current_timestamp where"
                  + " owner_id=? and profile_id=? and post_id=? and id=?",
              text(b, "text", 3000, true),
              o,
              p,
              postId,
              id);
          return replyView(
              one(
                  "select * from log_replies where owner_id=? and profile_id=? and id=?",
                  o,
                  p,
                  id));
        });
  }

  Map<String, Object> draftRow(UUID o, UUID p) {
    profile(o, p);
    return one("select * from log_drafts where owner_id=? and profile_id=?", o, p);
  }

  Map<String, Object> draftView(UUID o, UUID p) {
    var r = draftRow(o, p);
    return Map.of(
        "text",
        r.get("text"),
        "revision",
        r.get("revision"),
        "parts",
        draftParts(r),
        "images",
        draftImages(o, p));
  }

  private List<UUID> draftImages(UUID o, UUID p) {
    return db.queryForList(
        "select image_id from log_draft_images where owner_id=? and profile_id=? order by position",
        UUID.class, o, p);
  }

  private static List<String> draftParts(Map<String, Object> row) {
    try {
      return List.of((String[]) ((java.sql.Array) row.get("thread_parts")).getArray());
    } catch (java.sql.SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static List<String> parseParts(Object raw, boolean allowBlanks) {
    if (!(raw instanceof List<?> parts) || parts.size() > 20)
      throw error(400, "한 번에 최대 20개까지 이어 쓸 수 있습니다.");
    return parts.stream().map(part -> {
      if (!(part instanceof String value)) throw error(400, "입력 형식을 확인해주세요.");
      return text(Map.of("text", value), "text", 50000, !allowBlanks);
    }).toList();
  }

  public Map<String, Object> draft(UUID p) {
    return draftView(owner(), p);
  }

  public Map<String, Object> saveDraft(UUID p, Map<String, Object> b) {
    UUID o = owner();
    return locked(
        o,
        () -> {
          var row = draftRow(o, p);
          revision(row, b);
          if (!b.containsKey("parts") && !draftParts(row).isEmpty())
            throw error(409, "스레드 임시저장이 있습니다. 최신 웹에서 계속 작성해주세요.");
          var parts = parseParts(b.getOrDefault("parts", List.of()), true);
          if (legacyDietJournal() && !parts.isEmpty()) throw error(409, "공유 LOG에서 이어 쓸 수 있습니다.");
          var images = images(o, p, b);
          String text = text(b, "text", 50000, false);
          var args = new ArrayList<Object>();
          args.add(text);
          args.addAll(parts);
          args.add(o);
          args.add(p);
          db.update("update log_drafts set text=?,thread_parts=array["
                  + String.join(",", Collections.nCopies(parts.size(), "?"))
                  + "]::text[],revision=revision+1,updated_at=current_timestamp where owner_id=? and profile_id=?",
              args.toArray());
          db.update("delete from log_draft_images where owner_id=? and profile_id=?", o, p);
          for (int i = 0; i < images.size(); i++)
            db.update(
                "insert into log_draft_images(owner_id,profile_id,image_id,position)"
                    + " values(?,?,?,?)",
                o,
                p,
                images.get(i),
                i);
          return draftView(o, p);
        });
  }

  public Map<String, Object> ticket(UUID p, Map<String, Object> b) {
    UUID o = owner();
    return locked(
        o,
        () -> {
          profile(o, p);
          if (!storage.objects.enabled()) throw error(503, "사진 저장소를 사용할 수 없습니다.");
          String mime = text(b, "mime", 30, true);
          if (!Set.of("image/png", "image/jpeg", "image/webp").contains(mime))
            throw error(400, "PNG·JPEG·WebP 사진만 지원합니다.");
          long size = number(b.get("sizeBytes"));
          if (size < 1 || size > MAX_IMAGE_BYTES) throw error(413, "사진은 18MB 이하만 첨부할 수 있습니다.");
          String filename = text(b, "name", 180, true);
          FilePolicy.Claim claim;
          try {
            claim = new FilePolicy.Claim(filename, size, text(b, "sha256", 64, true), mime);
          } catch (StorageFailure invalid) {
            throw error(400, "사진 형식과 파일 이름을 확인해주세요.");
          }
          UUID id = uuid(b.get("id"));
          var existing = db.queryForList("select * from log_images where id=?", id);
          if (!existing.isEmpty()) {
            var image = existing.getFirst();
            if (!o.equals(image.get("owner_id")) || !p.equals(image.get("profile_id")))
              throw error(404, "사진을 찾을 수 없습니다.");
            if (!filename.equals(image.get("display_name"))
                || size != ((Number) image.get("size_bytes")).longValue()
                || !claim.sha256().equals(image.get("sha256"))
                || !mime.equals(image.get("mime")))
              throw error(409, "다른 사진에 사용된 전송 ID입니다. 다시 첨부해주세요.");
            if ("READY".equals(image.get("state"))) return Map.of("id", id, "ready", true);
            if (!"UPLOADING".equals(image.get("state"))
                || ((Timestamp) image.get("created_at"))
                    .toInstant()
                    .isBefore(Instant.now().minusSeconds(600)))
              throw error(410, "사진 전송 시간이 만료되었습니다. 다시 첨부해주세요.");
            return uploadTicket(o, id, image.get("staging_key").toString(), claim);
          }
          long total =
              db.queryForObject(
                  "select coalesce(sum(size_bytes),0) from log_images where owner_id=?",
                  Long.class,
                  o);
          if (total + size > 5L * 1024 * 1024 * 1024)
            throw error(413, "LOG 사진 저장 한도(5GB)에 도달했습니다.");
          if (db.queryForObject(
                  "select count(*) from log_images where owner_id=? and state='UPLOADING' and"
                      + " created_at>current_timestamp-interval '1 hour'",
                  Integer.class,
                  o)
              >= 100) throw error(429, "진행 중인 사진 전송이 많습니다. 잠시 후 다시 시도해주세요.");
          String staging = storage.objects.newStagingKey(o),
              finalKey = storage.objects.newFinalKey(o);
          var ticket = uploadTicket(o, id, staging, claim);
          db.update(
              "insert into"
                  + " log_images(id,owner_id,profile_id,display_name,size_bytes,sha256,mime,staging_key,final_key,state)"
                  + " values(?,?,?,?,?,?,?,?,?,'UPLOADING')",
              id,
              o,
              p,
              filename,
              size,
              claim.sha256(),
              mime,
              staging,
              finalKey);
          return ticket;
        });
  }

  Map<String, Object> uploadTicket(UUID o, UUID id, String staging, FilePolicy.Claim claim) {
    var signed = storage.objects.presignPut(o, staging, claim);
    return Map.of(
        "id",
        id,
        "url",
        signed.url().toString(),
        "headers",
        signed.requiredHeaders(),
        "expiresAt",
        signed.expiresAt().toString());
  }

  Map<String, Object> image(UUID o, UUID p, UUID id) {
    profile(o, p);
    return one("select * from log_images where owner_id=? and profile_id=? and id=?", o, p, id);
  }

  public void upload(UUID p, UUID id, byte[] bytes) {
    UUID o = owner();
    locked(
        o,
        () -> {
          var r = image(o, p, id);
          if ("READY".equals(r.get("state"))) {
            // A lost completion response may be retried, but READY assets are immutable.
            try {
              FilePolicy.verify(new java.io.ByteArrayInputStream(bytes), imageClaim(r));
            } catch (java.io.IOException invalid) {
              throw error(400, "사진을 읽지 못했습니다.");
            }
            return null;
          }
          if (!"UPLOADING".equals(r.get("state"))
              || ((Timestamp) r.get("created_at"))
                  .toInstant()
                  .isBefore(Instant.now().minusSeconds(600))) throw error(409, "사진 전송 상태를 확인해주세요.");
          var claim =
              new FilePolicy.Claim(
                  r.get("display_name").toString(),
                  ((Number) r.get("size_bytes")).longValue(),
                  r.get("sha256").toString(),
                  r.get("mime").toString());
          try {
            FilePolicy.verify(new java.io.ByteArrayInputStream(bytes), claim);
          } catch (java.io.IOException invalid) {
            throw error(400, "사진을 읽지 못했습니다.");
          }
          storage.objects.upload(
              o, r.get("staging_key").toString(), claim, new java.io.ByteArrayInputStream(bytes));
          return null;
        });
  }

  public Map<String, Object> complete(UUID p, UUID id) {
    UUID o = owner();
    return locked(
        o,
        () -> {
          var r = image(o, p, id);
          if ("READY".equals(r.get("state"))) return Map.of("id", id, "ready", true);
          if (!"UPLOADING".equals(r.get("state"))
              || ((Timestamp) r.get("created_at"))
                  .toInstant()
                  .isBefore(Instant.now().minusSeconds(600)))
            throw error(410, "사진 전송 시간이 만료되었습니다. 다시 첨부해주세요.");
          var verified =
              storage.objects.promoteAndVerify(
                  o,
                  r.get("staging_key").toString(),
                  r.get("final_key").toString(),
                  new FilePolicy.Claim(
                      r.get("display_name").toString(),
                      ((Number) r.get("size_bytes")).longValue(),
                      r.get("sha256").toString(),
                      r.get("mime").toString()));
          if (!verified.detectedMime().equals(r.get("mime"))) throw error(400, "사진 형식이 일치하지 않습니다.");
          // Validate the immutable final snapshot too: callers may use the existing signed upload.
          var bytes = new ByteArrayOutputStream();
          storage.objects.download(o, r.get("final_key").toString(), verified.sizeBytes(), bytes);
          LogImageValidation.verify(bytes.toByteArray(), r.get("mime").toString());
          db.update(
              "update log_images set state='READY' where owner_id=? and profile_id=? and id=?",
              o,
              p,
              id);
          return Map.of("id", id, "ready", true);
        });
  }

  public record ImageBytes(byte[] bytes, String mime) {}

  FilePolicy.Claim imageClaim(Map<String, Object> r) {
    return new FilePolicy.Claim(
        r.get("display_name").toString(),
        ((Number) r.get("size_bytes")).longValue(),
        r.get("sha256").toString(),
        r.get("mime").toString());
  }

  public ImageBytes download(UUID p, UUID id) {
    UUID o = owner();
    var shared = profile(o, p);
    var images = db.queryForList(
        "select * from log_images where owner_id=? and profile_id=? and id=? and state='READY'", o, p, id);
    if (!images.isEmpty()) return storedImage(o, images.getFirst());
    if (id.equals(shared.get("journal_avatar_id"))) {
      return jdbc.query("select data,mime_type from journal_media where diet_owner_id=? and id=?",
          (row, n) -> new ImageBytes(row.getBytes("data"), row.getString("mime_type")), o, id)
          .stream().findFirst().orElseThrow(() -> error(404, "사진을 찾을 수 없습니다."));
    }
    if (id.equals(shared.get(diet ? "avatar_id" : "diet_avatar_id"))) {
      var opposite = new LogDatabase(jdbc, !diet, false);
      var avatar = opposite.queryForList(
          "select * from log_images where owner_id=? and profile_id=? and id=? and state='READY'", o, p, id);
      if (!avatar.isEmpty()) return storedImage(o, avatar.getFirst());
    }
    throw error(404, "사진을 찾을 수 없습니다.");
  }

  private ImageBytes storedImage(UUID o, Map<String, Object> r) {
    var output = new ByteArrayOutputStream();
    storage.objects.download(
        o, r.get("final_key").toString(), ((Number) r.get("size_bytes")).longValue(), output);
    return new ImageBytes(output.toByteArray(), r.get("mime").toString());
  }
}
