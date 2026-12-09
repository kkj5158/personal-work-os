package com.kafka.backend.calendar;

import com.kafka.backend.activitycategory.ActivityCategoryRepository;
import com.kafka.backend.common.AppTimeZone;
import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.common.InvalidRequestException;
import com.kafka.backend.lifecategory.LifeCategoryRepository;
import com.kafka.backend.lifetime.LifeTimeEntry;
import com.kafka.backend.lifetime.LifeTimeEntryRepository;
import com.kafka.backend.project.PhaseRepository;
import com.kafka.backend.workrecord.WorkRecord;
import com.kafka.backend.workrecord.WorkRecordRepository;
import com.kafka.backend.worktimeentry.WorkTimeEntry;
import com.kafka.backend.worktimeentry.WorkTimeEntryRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Backs the Batch Actual Editor ("실행으로 가져오기") — multi-plan or whole-day
 * Plan-to-Actual import. Nothing is persisted unless every row validates;
 * see {@link BatchActualResponse#committed()}. This is a convenience/prefill
 * workflow only — no persistent Plan<->Actual link is ever created, and the
 * source PlanningBlock is never modified.
 */
@Service
public class BatchActualService {
    @org.springframework.beans.factory.annotation.Autowired
    private CalendarCreationOperations creationOperations;

    @Transactional
    public BatchActualResponse commit(LocalDate date,List<BatchActualItemRequest> items,UUID operationId) {
        return creationOperations.execute(operationId,"BATCH_ACTUAL",BatchActualResponse.class,
            ()->commit(date,items),BatchActualResponse::committed);
    }

    private final CurrentUserProvider currentUserProvider;
    private final WorkRecordRepository workRecordRepository;
    private final WorkTimeEntryRepository workTimeEntryRepository;
    private final LifeTimeEntryRepository lifeTimeEntryRepository;
    private final ActivityCategoryRepository activityCategoryRepository;
    private final LifeCategoryRepository lifeCategoryRepository;
    private final PhaseRepository phaseRepository;
    private final ActualOverlapChecker overlapChecker;

    public BatchActualService(
            CurrentUserProvider currentUserProvider,
            WorkRecordRepository workRecordRepository,
            WorkTimeEntryRepository workTimeEntryRepository,
            LifeTimeEntryRepository lifeTimeEntryRepository,
            ActivityCategoryRepository activityCategoryRepository,
            LifeCategoryRepository lifeCategoryRepository,
            PhaseRepository phaseRepository,
            ActualOverlapChecker overlapChecker
    ) {
        this.currentUserProvider = currentUserProvider;
        this.workRecordRepository = workRecordRepository;
        this.workTimeEntryRepository = workTimeEntryRepository;
        this.lifeTimeEntryRepository = lifeTimeEntryRepository;
        this.activityCategoryRepository = activityCategoryRepository;
        this.lifeCategoryRepository = lifeCategoryRepository;
        this.phaseRepository = phaseRepository;
        this.overlapChecker = overlapChecker;
    }

    @Transactional
    public BatchActualResponse commit(LocalDate date, List<BatchActualItemRequest> items) {
        if (date == null) {
            throw new InvalidRequestException("date is required");
        }
        if (items == null || items.isEmpty()) {
            throw new InvalidRequestException("items must not be empty");
        }

        UUID userId = currentUserProvider.getCurrentUserId();
        overlapChecker.lockOwner(userId);
        List<ActualOverlapChecker.Interval> simulated = new ArrayList<>(overlapChecker.scheduledIntervals(userId, date));
        List<BatchActualItemResult> validation = new ArrayList<>();
        boolean allValid = true;

        for (int index = 0; index < items.size(); index++) {
            BatchActualItemRequest item = items.get(index);
            String error = validateItem(item, userId);
            if (error == null && item.startTime() != null) {
                OffsetDateTime startAt = AppTimeZone.toStored(date.atTime(item.startTime()));
                OffsetDateTime endAt = AppTimeZone.toStored(date.atTime(item.endTime()));
                ActualSourceType type="WORK".equals(item.domainType())?ActualSourceType.WORK_TIME_ENTRY:ActualSourceType.LIFE_TIME_ENTRY;
                int duration=(int)Math.max(1,java.time.Duration.between(startAt,endAt).toMinutes());
                var candidate=new ActualOverlapChecker.Interval(type,null,item.title(),startAt,endAt,
                    new ActualOverlapChecker.Content(item.title(),item.categoryId(),duration,item.memo(),type==ActualSourceType.LIFE_TIME_ENTRY?null:item.phaseId()));
                boolean conflicts = simulated.stream()
                        .anyMatch(other -> startAt.isBefore(other.endAt()) && endAt.isAfter(other.startAt()) && !ActualOverlapChecker.identical(candidate,other));
                if (conflicts) {
                    error = "다른 항목과 시간이 겹칩니다.";
                } else {
                    simulated.add(candidate);
                }
            }
            if (error != null) {
                allValid = false;
            }
            validation.add(new BatchActualItemResult(index, error == null, error, null, null));
        }

        if (!allValid) {
            return new BatchActualResponse(false, validation);
        }

        // Future work is independent of attendance, just like a single Calendar Actual.
        boolean future = date.isAfter(LocalDate.now(AppTimeZone.ZONE));
        WorkRecord workRecord = future ? null : workRecordRepository.findByUserIdAndWorkDate(userId, date).orElse(null);
        boolean hasWorkItem = items.stream().anyMatch(item -> "WORK".equals(item.domainType()));
        if (hasWorkItem && !future && (workRecord == null || !workRecord.getStatus().isWorkday())) {
            List<BatchActualItemResult> results = new ArrayList<>();
            for (int index = 0; index < items.size(); index++) {
                boolean isWork = "WORK".equals(items.get(index).domainType());
                results.add(new BatchActualItemResult(
                        index, !isWork, isWork ? "이 날짜에 근무 근태가 설정되어 있지 않습니다. 먼저 근태를 설정해주세요." : null, null, null
                ));
            }
            return new BatchActualResponse(false, results);
        }

        int nextWorkPosition = workRecord == null ? 0 : workTimeEntryRepository.findByWorkRecordIdOrderByPositionAsc(workRecord.getId()).stream().mapToInt(WorkTimeEntry::getPosition).max().orElse(-1)+1;
        List<BatchActualItemResult> committed = new ArrayList<>();
        for (int index = 0; index < items.size(); index++) {
            BatchActualItemRequest item = items.get(index);
            OffsetDateTime startAt = item.startTime() == null ? null : AppTimeZone.toStored(date.atTime(item.startTime()));
            OffsetDateTime endAt = item.endTime() == null ? null : AppTimeZone.toStored(date.atTime(item.endTime()));

            if ("WORK".equals(item.domainType())) {
                WorkTimeEntry entry = new WorkTimeEntry(
                        UUID.randomUUID(), userId, workRecord == null ? null : workRecord.getId(), item.categoryId(),
                        item.title().trim(), item.durationMinutes(), normalizeMemo(item.memo()), workRecord == null ? 0 : nextWorkPosition++
                );
                if (future) entry.moveToCalendarDate(date);
                if (startAt != null) {
                    entry.schedule(startAt, endAt);
                }
                entry.setPhaseId(item.phaseId());
                workTimeEntryRepository.save(entry);
                committed.add(new BatchActualItemResult(index, true, null, ActualSourceType.WORK_TIME_ENTRY, entry.getId()));
            } else {
                LifeTimeEntry entry = new LifeTimeEntry(
                        userId, date, item.categoryId(), item.title().trim(), item.durationMinutes(), startAt, endAt, normalizeMemo(item.memo())
                );
                lifeTimeEntryRepository.save(entry);
                committed.add(new BatchActualItemResult(index, true, null, ActualSourceType.LIFE_TIME_ENTRY, entry.getId()));
            }
        }

        return new BatchActualResponse(true, committed);
    }

    private String validateItem(BatchActualItemRequest item, UUID userId) {
        if(item.planningBlockId()!=null)return "계획 가져오기는 실행 또는 사후 Actual 기록으로 대체되었습니다. Calendar를 새로고침하세요.";
        if (item.domainType() == null || (!item.domainType().equals("WORK") && !item.domainType().equals("LIFE"))) {
            return "domainType must be WORK or LIFE";
        }
        if (item.title() == null || item.title().isBlank()) {
            return "제목을 입력해주세요.";
        }
        try { com.kafka.backend.common.ActivityTiming.duration(item.durationMinutes(), item.startTime(), item.endTime()); }
        catch (InvalidRequestException e) { return e.getMessage(); }
        if ((item.startTime() == null) != (item.endTime() == null)) {
            return "시작/종료 시간을 함께 입력해주세요.";
        }
        if (item.startTime() != null && !item.endTime().isAfter(item.startTime())) {
            return "종료 시간은 시작 시간 이후여야 합니다.";
        }
        // WorkTimeEntry.category_id is NOT NULL at the database level (see
        // V8__create_work_time_entries.sql) — WorkTimeEntryService's own
        // replaceAll path enforces this too ("categoryId is required for
        // every work-time entry"); this batch path must reject the same
        // shape before it ever reaches the database, not after a raw
        // constraint-violation crash. LIFE items have no such requirement —
        // LifeTimeEntry.life_category_id is nullable.
        if ("WORK".equals(item.domainType()) && item.categoryId() == null) {
            return "업무 항목은 카테고리를 선택해야 합니다.";
        }
        if (item.categoryId() != null) {
            boolean ownsCategory = "WORK".equals(item.domainType())
                    ? activityCategoryRepository.findByIdAndUserId(item.categoryId(), userId).filter(c -> Boolean.TRUE.equals(c.getIsActive())).isPresent()
                    : lifeCategoryRepository.findByIdAndUserId(item.categoryId(), userId).filter(c -> Boolean.TRUE.equals(c.getIsActive())).isPresent();
            if (!ownsCategory) {
                return "카테고리를 찾을 수 없습니다.";
            }
        }
        if (item.phaseId() != null && phaseRepository.findByIdAndUserId(item.phaseId(), userId).isEmpty()) {
            return "Phase를 찾을 수 없습니다.";
        }
        return null;
    }

    private String normalizeMemo(String memo) {
        if (memo == null) return null;
        String trimmed = memo.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
