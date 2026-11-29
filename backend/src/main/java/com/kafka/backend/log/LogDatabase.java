package com.kafka.backend.log;

import java.util.Map;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

/** Both LOG surfaces execute the same static statements against isolated relations. */
final class LogDatabase {
  private static final Pattern TABLE = Pattern.compile(
      "\\blog_(workspaces|profiles|images|posts|post_images|replies|drafts|draft_images)\\b");
  private final JdbcTemplate jdbc;
  private final boolean diet;

  LogDatabase(JdbcTemplate jdbc, boolean diet) {
    this.jdbc = jdbc;
    this.diet = diet;
  }

  private String sql(String statement) {
    return diet ? TABLE.matcher(statement).replaceAll("diet_log.$0") : statement;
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
