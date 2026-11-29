package com.kafka.backend.diet;

import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.common.InvalidRequestException;
import com.kafka.backend.common.OptimisticLockConflictException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Service
@Transactional
public class DietStrategy {
    private final JdbcTemplate db;
    private final CurrentUserProvider users;

    public DietStrategy(JdbcTemplate db, CurrentUserProvider users) {
        this.db = db;
        this.users = users;
    }

    public record Line(UUID id, String name, String color, boolean visible, double startWeight,
                       Double endWeight, LocalDate startDate, LocalDate endDate, long revision) {}

    @Transactional(readOnly = true)
    public List<Line> list() {
        return db.query("select * from diet_strategy_lines where owner_id = ? order by name, id",
                DietStrategy::line, users.getCurrentUserId());
    }

    public Line save(UUID id, Line draft) {
        var name = Objects.requireNonNullElse(draft.name(), "").trim();
        boolean horizontal = draft.startDate() == null && draft.endDate() == null && draft.endWeight() == null;
        boolean trend = draft.startDate() != null && draft.endDate() != null && draft.endDate().isAfter(draft.startDate())
                && draft.endWeight() != null && weight(draft.endWeight());
        if (!id.equals(draft.id()) || draft.revision() < 0 || name.isEmpty() || name.length() > 200
                || draft.color() == null || !draft.color().matches("#[0-9a-fA-F]{6}")
                || !weight(draft.startWeight()) || (!horizontal && !trend)) {
            throw new InvalidRequestException("기준선 이름, 날짜, 체중과 색상을 확인하세요.");
        }
        var owner = users.getCurrentUserId();
        if (draft.revision() == 0) {
            int written = db.update("""
                    insert into diet_strategy_lines(owner_id,id,name,color,visible,start_weight,end_weight,start_date,end_date,revision)
                    values (?,?,?,?,?,?,?,?,?,1) on conflict do nothing
                    """, owner, id, name, draft.color(), draft.visible(), draft.startWeight(), draft.endWeight(), draft.startDate(), draft.endDate());
            if (written == 0) throw conflict();
        } else {
            int written = db.update("""
                    update diet_strategy_lines set name=?,color=?,visible=?,start_weight=?,end_weight=?,start_date=?,end_date=?,revision=revision+1
                    where owner_id=? and id=? and revision=?
                    """, name, draft.color(), draft.visible(), draft.startWeight(), draft.endWeight(), draft.startDate(), draft.endDate(),
                    owner, id, draft.revision());
            if (written == 0) throw conflict();
        }
        return db.queryForObject("select * from diet_strategy_lines where owner_id = ? and id = ?", DietStrategy::line, owner, id);
    }

    public void delete(UUID id, long revision) {
        if (db.update("delete from diet_strategy_lines where owner_id = ? and id = ? and revision = ?",
                users.getCurrentUserId(), id, revision) == 0) throw conflict();
    }

    private static boolean weight(double value) { return Double.isFinite(value) && value > 0 && value <= 1000000; }

    private static OptimisticLockConflictException conflict() {
        return new OptimisticLockConflictException("전략선이 변경되었습니다. 다시 불러오세요.");
    }

    private static Line line(ResultSet rs, int row) throws SQLException {
        return new Line(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("color"), rs.getBoolean("visible"),
                rs.getDouble("start_weight"), rs.getObject("end_weight", Double.class), rs.getObject("start_date", LocalDate.class),
                rs.getObject("end_date", LocalDate.class), rs.getLong("revision"));
    }
}

@RestController
@RequestMapping("/api/diet/strategy/lines")
class DietStrategyController {
    private final DietStrategy strategy;
    DietStrategyController(DietStrategy strategy) { this.strategy = strategy; }

    @GetMapping
    List<DietStrategy.Line> list() { return strategy.list(); }

    @PutMapping("/{id}")
    DietStrategy.Line save(@PathVariable UUID id, @RequestBody DietStrategy.Line draft) { return strategy.save(id, draft); }

    @PostMapping("/{id}/delete")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable UUID id, @RequestBody Delete request) { strategy.delete(id, request.revision()); }

    record Delete(long revision) {}
}
