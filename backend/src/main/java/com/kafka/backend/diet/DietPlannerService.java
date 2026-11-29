package com.kafka.backend.diet;

import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.common.InvalidRequestException;
import com.kafka.backend.common.OptimisticLockConflictException;
import com.kafka.backend.common.ResourceNotFoundException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
public class DietPlannerService {
    private final JdbcTemplate db;
    private final CurrentUserProvider users;

    public DietPlannerService(JdbcTemplate db, CurrentUserProvider users) {
        this.db = db;
        this.users = users;
    }

    public record Goal(String id, String title, LocalDate startDate, LocalDate endDate, Double targetWeight,
                       String strategy, String color, long revision, String source, boolean archived) {}
    public record Draft(String title, LocalDate startDate, LocalDate endDate, Double targetWeight,
                        String strategy, String color, Long revision) {}

    private static final String GOALS = """
        with own as (select ?::uuid as owner_id), combined as (
            select g.goal_key, g.title, g.start_date, g.end_date, g.target_weight, g.strategy,
                   g.color, g.revision, g.archived,
                   case left(g.goal_key, 1) when 'c' then 'CHALLENGE' when 'g' then 'SHARED_GOAL'
                       when 'm' then 'MILESTONE' else 'GOAL' end as source
              from diet_planner_goals g join own using (owner_id)
            union all
            select l.goal_key, l.title, l.start_date, l.end_date, l.target_weight, l.strategy,
                   l.color, 0, false, l.source
              from diet_planner_legacy_goals l join own using (owner_id)
             where not exists (select 1 from diet_planner_goals g
                          where g.owner_id = l.owner_id and g.goal_key = l.goal_key)
        )
        select * from combined
        """;

    @Transactional(readOnly = true)
    public List<Goal> list(LocalDate from, LocalDate to) {
        if ((from == null) != (to == null) || (from != null && to.isBefore(from))) {
            throw new InvalidRequestException("목표 조회 기간을 확인하세요.");
        }
        var owner = users.getCurrentUserId();
        var order = " order by start_date, end_date, goal_key";
        if (from == null) return db.query(GOALS + " where not archived" + order, DietPlannerService::goal, owner);
        return db.query(GOALS + " where not archived and start_date <= ? and end_date >= ?" + order,
                DietPlannerService::goal, owner, to, from);
    }

    public Goal save(String key, Draft draft) {
        verifyKey(key);
        var title = Objects.requireNonNullElse(draft.title(), "").trim();
        var strategy = Objects.requireNonNullElse(draft.strategy(), "");
        var weight = draft.targetWeight();
        if (draft.revision() == null || draft.revision() < 0 || title.isEmpty() || title.length() > 200
                || strategy.length() > 6000 || draft.startDate() == null || draft.endDate() == null
                || draft.startDate().getYear() < 1 || draft.endDate().getYear() > 9999
                || draft.endDate().isBefore(draft.startDate())
                || (weight != null && (!Double.isFinite(weight) || weight <= 0 || weight > 1000000))
                || draft.color() == null || !draft.color().matches("#[0-9a-fA-F]{6}")) {
            throw new InvalidRequestException("목표 이름, 기간, 체중, 색상과 버전을 확인하세요.");
        }
        var owner = users.getCurrentUserId();
        int written;
        if (draft.revision() == 0) {
            requireSource(owner, key);
            written = db.update("""
                insert into diet_planner_goals
                    (owner_id, goal_key, title, start_date, end_date, target_weight, strategy, color, revision)
                values (?, ?, ?, ?, ?, ?, ?, ?, 1) on conflict do nothing
                """, owner, key, title, draft.startDate(), draft.endDate(), weight, strategy, draft.color());
        } else {
            written = db.update("""
                update diet_planner_goals set title = ?, start_date = ?, end_date = ?, target_weight = ?,
                    strategy = ?, color = ?, revision = revision + 1
                where owner_id = ? and goal_key = ? and revision = ? and not archived
                """, title, draft.startDate(), draft.endDate(), weight, strategy, draft.color(),
                    owner, key, draft.revision());
        }
        var current = get(owner, key);
        // A retry after a lost response returns the saved result when it is identical.
        if (written == 0 && (current.archived() || current.revision() != draft.revision() + 1
                || !current.title().equals(title) || !current.startDate().equals(draft.startDate())
                || !current.endDate().equals(draft.endDate()) || !Objects.equals(current.targetWeight(), weight)
                || !current.strategy().equals(strategy) || !current.color().equals(draft.color()))) conflict();
        return current;
    }

    public void archive(String key, long revision) {
        verifyKey(key);
        var owner = users.getCurrentUserId();
        var current = get(owner, key);
        if (current.archived() && revision == current.revision() - 1) return;
        if (current.archived() || revision != current.revision()) conflict();
        int written;
        if (revision == 0) {
            written = db.update("""
                insert into diet_planner_goals
                    (owner_id, goal_key, title, start_date, end_date, target_weight, strategy, color, revision, archived)
                select owner_id, goal_key, title, start_date, end_date, target_weight, strategy, color, 1, true
                  from diet_planner_legacy_goals where owner_id = ? and goal_key = ?
                on conflict do nothing
                """, owner, key);
        } else {
            written = db.update("""
                update diet_planner_goals set archived = true, revision = revision + 1
                 where owner_id = ? and goal_key = ? and revision = ? and not archived
                """, owner, key, revision);
        }
        if (written == 0) conflict();
    }

    private Goal get(UUID owner, String key) {
        return db.query(GOALS + " where goal_key = ?", DietPlannerService::goal, owner, key)
                .stream().findFirst().orElseThrow(() -> new ResourceNotFoundException("목표를 찾을 수 없습니다."));
    }

    private void requireSource(UUID owner, String key) {
        if (key.startsWith("n:")) return;
        if (!Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from diet_planner_legacy_goals where owner_id = ? and goal_key = ?)
                """, Boolean.class, owner, key))) throw new ResourceNotFoundException("목표를 찾을 수 없습니다.");
    }

    private static Goal goal(ResultSet rs, int row) throws SQLException {
        return new Goal(rs.getString("goal_key"), rs.getString("title"), rs.getObject("start_date", LocalDate.class),
                rs.getObject("end_date", LocalDate.class), rs.getObject("target_weight", Double.class),
                rs.getString("strategy"), rs.getString("color"), rs.getLong("revision"),
                rs.getString("source"), rs.getBoolean("archived"));
    }

    private static void verifyKey(String key) {
        if (!key.matches("[ncgm]:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new InvalidRequestException("목표 ID 형식을 확인하세요.");
        }
    }

    private static void conflict() {
        throw new OptimisticLockConflictException("목표가 변경되었습니다. 다시 불러오세요.");
    }
}
