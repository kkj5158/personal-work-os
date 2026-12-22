package com.kafka.backend.log;

import java.util.Map;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

/** Keep compatibility preferences and drafts scoped while the activated journal is shared. */
final class LogDatabase {
  private static final Pattern LEGACY_TABLES = Pattern.compile(
      "(?<![.])\\blog_(workspaces|images|posts|post_images|replies|drafts|draft_images)\\b");
  private static final Pattern PREFERENCE_TABLES = Pattern.compile(
      "(?<![.])\\blog_(workspaces|drafts|draft_images)\\b");
  private final JdbcTemplate jdbc;
  private final Pattern scopedTables;

  LogDatabase(JdbcTemplate jdbc, boolean diet, boolean sharedJournal) {
    this.jdbc = jdbc;
    this.scopedTables = !diet ? null : sharedJournal ? PREFERENCE_TABLES : LEGACY_TABLES;
  }

  private String sql(String statement) {
    return scopedTables == null ? statement : scopedTables.matcher(statement).replaceAll("diet_log.$0");
  }

  int update(String statement, Object... args) {
    return jdbc.update(sql(statement), args);
  }

  <T> T queryForObject(String statement, Class<T> type, Object... args) {
    return jdbc.queryForObject(sql(statement), type, args);
  }

  <T> List<T> queryForList(String statement, Class<T> type, Object... args) {
    return jdbc.queryForList(sql(statement), type, args);
  }

  List<Map<String, Object>> queryForList(String statement, Object... args) {
    return jdbc.queryForList(sql(statement), args);
  }
}
