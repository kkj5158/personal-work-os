package com.kafka.backend.diet;

import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.common.InvalidRequestException;
import com.kafka.backend.common.OptimisticLockConflictException;
import com.kafka.backend.common.RasterMedia;
import com.kafka.backend.common.ResourceNotFoundException;
import com.kafka.backend.log.LogService;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@Service
@Transactional
public class DietPresentation {
    private final JdbcTemplate db;
    private final CurrentUserProvider users;
    private final DietBoardService board;
    private final LogService log;

    public DietPresentation(JdbcTemplate db, CurrentUserProvider users, DietBoardService board, LogService log) {
        this.db = db;
        this.users = users;
        this.board = board;
        this.log = log;
    }

    public record Profile(String name, String motto, String bio, String goals, List<Double> weights, long revision,
                          UUID identityId, Long identityRevision, Boolean updateIdentity) {}
    public record Image(int slot, UUID mediaId) {}
    public record State(Profile profile, List<Image> images) {}
    public record ImageChange(UUID mediaId, String data, Long revision, UUID identityId, Long identityRevision) {}

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public State read() {
        var owner = users.getCurrentUserId();
        var identity = log.dietIdentity();
        var profile = db.query("""
                select motto, goals, weights, revision from diet_presentation where owner_id = ?
                """, (rs, row) -> new Profile(identity.name(), rs.getString("motto"), identity.bio(),
                rs.getString("goals"), Arrays.asList((Double[]) rs.getArray("weights").getArray()), rs.getLong("revision"),
                identity.id(), identity.revision(), null), owner)
                .stream().findFirst().orElseGet(() -> new Profile(identity.name(), "", identity.bio(), "",
                        List.of(110d, 100d, 90d, 80d, 70d), 0, identity.id(), identity.revision(), null));
        var images = db.query("select slot, media_id from diet_presentation_images where owner_id = ? order by slot",
                (rs, row) -> new Image(rs.getInt("slot"), rs.getObject("media_id", UUID.class)), owner);
        if (identity.journalAvatar() != null) images.addFirst(new Image(-1, identity.journalAvatar()));
        return new State(profile, images);
    }

    public State profile(Profile draft) {
        var weights = draft.weights();
        if (weights == null || weights.size() != 5 || weights.stream().anyMatch(w -> w == null || !Double.isFinite(w) || w <= 0 || w > 1000000)) {
            throw new InvalidRequestException("체중 열 5개의 값을 확인하세요.");
        }
        var owner = lock(draft.revision());
        if (!Boolean.FALSE.equals(draft.updateIdentity())) {
            log.updateDietIdentity(draft.identityId(), draft.identityRevision(), text(draft.name(), 100),
                    text(draft.bio(), 4000), false, null);
        }
        db.update("""
                update diet_presentation set motto = ?, goals = ?, weights = array[?,?,?,?,?]::double precision[]
                where owner_id = ?
                """, text(draft.motto(), 200), text(draft.goals(), 4000),
                weights.get(0), weights.get(1), weights.get(2), weights.get(3), weights.get(4), owner);
        return read();
    }

    @Transactional(rollbackFor = IOException.class)
    public State image(int slot, ImageChange change) throws IOException {
        if (slot < -1 || slot > 14 || change.revision() == null || (change.mediaId() != null && change.data() != null)) {
            throw new InvalidRequestException("사진 위치와 저장 버전을 확인하세요.");
        }
        var raster = change.data() == null ? null : RasterMedia.decode(change.data());
        var owner = lock(change.revision());
        var id = change.mediaId();
        if (raster != null) {
            id = UUID.randomUUID();
            db.update("insert into journal_media(id,diet_owner_id,mime_type,width,height,data) values(?,?,?,?,?,?)",
                    id, owner, raster.mimeType(), raster.width(), raster.height(), raster.data());
        } else if (id != null && !Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from journal_media where id = ? and diet_owner_id = ?
                    and (exists(select 1 from diet_gallery_blocks where owner_id = ? and media_id = ?)
                    or exists(select 1 from diet_presentation_images where owner_id = ? and media_id = ?)
                    or exists(select 1 from public.log_profiles where owner_id = ? and journal_avatar_id = ?)))
                """, Boolean.class, id, owner, owner, id, owner, id, owner, id))) {
            throw new ResourceNotFoundException("갤러리 사진을 찾을 수 없습니다.");
        }
        if (slot == -1) {
            log.updateDietIdentity(change.identityId(), change.identityRevision(), null, null, true, id);
        } else if (id == null) {
            db.update("delete from diet_presentation_images where owner_id = ? and slot = ?", owner, slot);
        } else {
            db.update("""
                insert into diet_presentation_images(owner_id, slot, media_id) values (?, ?, ?)
                on conflict(owner_id, slot) do update set media_id = excluded.media_id
                """, owner, slot, id);
        }
        return read();
    }

    private UUID lock(long revision) {
        var owner = users.getCurrentUserId();
        board.lock();
        db.update("insert into diet_presentation(owner_id) values(?) on conflict do nothing", owner);
        if (db.update("update diet_presentation set revision = revision + 1 where owner_id = ? and revision = ?", owner, revision) == 0) {
            throw new OptimisticLockConflictException("프로필 또는 갤러리가 변경되었습니다. 다시 불러오세요.");
        }
        return owner;
    }

    private static String text(String value, int length) {
        var clean = Objects.requireNonNullElse(value, "").strip();
        if (clean.length() > length) throw new InvalidRequestException("프로필의 글자 수를 확인하세요.");
        return clean;
    }
}

@RestController
@RequestMapping("/api/diet/presentation")
class DietPresentationController {
    private final DietPresentation presentation;

    DietPresentationController(DietPresentation presentation) {
        this.presentation = presentation;
    }

    @GetMapping
    DietPresentation.State read() { return presentation.read(); }

    @PutMapping
    DietPresentation.State profile(@RequestBody DietPresentation.Profile draft) { return presentation.profile(draft); }

    @PutMapping("/images/{slot}")
    DietPresentation.State image(@PathVariable int slot, @RequestBody DietPresentation.ImageChange change) throws IOException {
        return presentation.image(slot, change);
    }
}
