package com.kafka.backend.calendar;

import com.kafka.backend.activitycategory.ActivityCategoryRepository;
import com.kafka.backend.common.*;
import com.kafka.backend.lifecategory.LifeCategoryRepository;
import com.kafka.backend.lifetime.*;
import com.kafka.backend.supplementalwork.*;
import com.kafka.backend.workrecord.*;
import com.kafka.backend.worktimeentry.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Edits original source rows without replacing siblings or inventing attendance. */
@Service
@Transactional
public class CalendarActualEditorService {
    @org.springframework.beans.factory.annotation.Autowired
    private CalendarCreationOperations creationOperations;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;
    @org.springframework.beans.factory.annotation.Autowired
    private com.kafka.backend.plannedtimeblock.PlannedTimeBlockRepository planRows;
    private final WorkTimeEntryRepository work;
    private final SupplementalWorkEntryRepository supplemental;
    private final LifeTimeEntryRepository life;
    private final WorkRecordRepository records;
    private final ActivityCategoryRepository workCategories;
    private final LifeCategoryRepository lifeCategories;
    private final CurrentUserProvider users;
    private final ActualOverlapChecker overlap;
    private final com.kafka.backend.project.PhaseRepository phases;
    private final Map<UUID, Deleted> undo = new ConcurrentHashMap<>();
    private record Deleted(UUID userId, ActualSourceType type, Object entity, com.kafka.backend.plannedtimeblock.PlannedTimeBlock retainedPlan, Instant expires) {}
    public record DeleteResult(UUID undoToken) {}
    private record Validated(int duration, WorkRecord target) {}
    public CalendarActualEditorService(WorkTimeEntryRepository work, SupplementalWorkEntryRepository supplemental,
            LifeTimeEntryRepository life, WorkRecordRepository records, ActivityCategoryRepository workCategories,
            LifeCategoryRepository lifeCategories, CurrentUserProvider users, ActualOverlapChecker overlap, com.kafka.backend.project.PhaseRepository phases) {
        this.work=work; this.supplemental=supplemental; this.life=life; this.records=records;
        this.workCategories=workCategories; this.lifeCategories=lifeCategories; this.users=users; this.overlap=overlap; this.phases=phases;
    }
    @Transactional(readOnly=true)
    public CalendarActualEditorDto get(ActualSourceType type, UUID id) { return dto(type,owned(type,id)); }
    public CalendarActualEditorDto save(ActualSourceType type, UUID id, CalendarActualEditRequest r) {
        return saveInternal(type,id,r,false);
    }
    public CalendarActualEditorDto create(ActualSourceType type, CalendarActualEditRequest r, UUID operationId) {
        return creationOperations.execute(operationId,"ACTUAL:"+type.name(),CalendarActualEditorDto.class,
            ()->saveInternal(type,null,r,false),value->true);
    }
    public CalendarActualEditorDto toWork(UUID id, ActualSourceType target, UUID category, UUID operationId) {
        if (target != ActualSourceType.WORK_TIME_ENTRY && target != ActualSourceType.SUPPLEMENTAL_WORK_ENTRY)
            throw new InvalidRequestException("업무 기록 종류를 선택하세요.");
        if (category == null) throw new InvalidRequestException("업무 카테고리를 선택하세요.");
        // Scope the receipt to this exact conversion, including the original source.
        UUID receipt = UUID.nameUUIDFromBytes((operationId + ":" + id + ":" + target + ":" + category)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return creationOperations.execute(receipt, "LIFE_TO_WORK", CalendarActualEditorDto.class,
                () -> transferLife(id, target, category), result -> true);
    }

    // Called under the per-owner lock and the same transaction as the replay receipt.
    CalendarActualEditorDto transferLife(UUID id, ActualSourceType target, UUID category) {
        UUID user = users.getCurrentUserId();
        var source = (LifeTimeEntry) owned(ActualSourceType.LIFE_TIME_ENTRY, id);
        var before = dto(ActualSourceType.LIFE_TIME_ENTRY, source);
        var request = new CalendarActualEditRequest(before.date(), category, before.title(),
                before.durationMinutes(), before.startTime(), before.endTime(), before.memo(), null);
        if (source.getStartAt() != null) {
            overlap.assertNoConflict(user, before.date(), source.getStartAt(), source.getEndAt(),
                    ActualSourceType.LIFE_TIME_ENTRY, id,
                    new ActualOverlapChecker.Content(before.title(), category, before.durationMinutes(), before.memo(), null));
        }
        // The interval was checked above excluding only this LIFE row.
        var saved = saveInternal(target, null, request, true);
        var retained = planRows.findByUserIdAndConvertedSourceTypeAndConvertedSourceId(user,
                ActualSourceType.LIFE_TIME_ENTRY.name(), id);
        if (retained.isEmpty()) {
            // Older Plans use the legacy FK, which cascades on LIFE deletion.
            var ids = entityManager.createNativeQuery(
                    "select plan_id from calendar_plan_executions where user_id = ?1 and life_id = ?2", UUID.class)
                    .setParameter(1, user).setParameter(2, id).getResultList();
            if (ids.size() > 1) throw new InvalidRequestException("여러 계획에 연결된 실행 블록입니다.");
            if (!ids.isEmpty()) retained = Optional.of(planRows.findByIdAndUserId((UUID) ids.getFirst(), user)
                    .orElseThrow(() -> new ResourceNotFoundException("Plan not found")));
        }
        retained.ifPresent(plan -> plan.convertToActual(target.name(), saved.id()));
        life.delete(source);
        entityManager.flush();
        return saved;
    }

    public CalendarActualEditorDto saveAllowOverlap(ActualSourceType type, UUID id, CalendarActualEditRequest r) {return saveInternal(type,id,r,true);}
    private CalendarActualEditorDto saveInternal(ActualSourceType type, UUID id, CalendarActualEditRequest r, boolean allowOverlap) {
        UUID user=users.getCurrentUserId();
        overlap.lockOwner(user);
        Object existing=id==null ? null : owned(type,id);
        var validated=validate(type,id,r,existing,user,allowOverlap);
        int duration=validated.duration();
        if(existing instanceof WorkTimeEntry e) bumpRecord(e.getWorkRecordId());
        if(existing instanceof SupplementalWorkEntry e) bumpRecord(e.getWorkRecordId());
        OffsetDateTime start=stored(r.date(),r.startTime()), end=stored(r.date(),r.endTime());
        String title=r.title().trim(), memo=r.memo()==null ? null : r.memo().trim();
        if(memo!=null && memo.isEmpty()) memo=null;
        Object saved;
        if(type==ActualSourceType.LIFE_TIME_ENTRY) {
            LifeTimeEntry e=existing==null ? new LifeTimeEntry(user,r.date(),r.categoryId(),title,duration,start,end,memo) : (LifeTimeEntry)existing;
            e.moveToDate(r.date()); e.applyChanges(r.categoryId(),title,duration,start,end,memo);
            saved=life.save(e);
        } else {
            WorkRecord target=validated.target();
            UUID targetId=target==null ? null : target.getId();
            bumpRecord(targetId);
            if(type==ActualSourceType.WORK_TIME_ENTRY) {
                WorkTimeEntry e=existing==null ? new WorkTimeEntry(UUID.randomUUID(),user,null,null,null,null,null,0) : (WorkTimeEntry)existing;
                int position=targetId==null ? 0 : targetId.equals(e.getWorkRecordId()) ? e.getPosition() : nextWorkPosition(targetId);
                if(targetId==null) e.moveToCalendarDate(r.date()); else e.moveToWorkRecord(targetId);
                e.applyChanges(r.categoryId(),title,duration,memo,position);
                e.schedule(start,end);
                if(r.phaseId()!=null) e.setPhaseId(r.phaseId());
                saved=work.save(e);
            } else {
                SupplementalWorkEntry e=existing==null ? new SupplementalWorkEntry(UUID.randomUUID(),user,null,null,null,null,null,null,null,0) : (SupplementalWorkEntry)existing;
                int position=targetId==null ? 0 : targetId.equals(e.getWorkRecordId()) ? e.getPosition() : nextSupplementalPosition(targetId);
                if(targetId==null) e.moveToCalendarDate(r.date()); else e.moveToWorkRecord(targetId);
                e.applyChanges(r.categoryId(),title,duration,start,end,memo,position);
                if(r.phaseId()!=null) e.setPhaseId(r.phaseId());
                saved=supplemental.save(e);
            }
        }
        return dto(type,saved);
    }
    /** Reuse new-source validation without writing or poisoning the batch transaction. */
    @Transactional(readOnly=true, noRollbackFor={InvalidRequestException.class,ResourceNotFoundException.class})
    public void validateNew(ActualSourceType type, CalendarActualEditRequest request) {
        validate(type,null,request,null,users.getCurrentUserId(),false);
    }
    public void validateNewAllowOverlap(ActualSourceType type, CalendarActualEditRequest r) {validate(type,null,r,null,users.getCurrentUserId(),true);}
    private Validated validate(ActualSourceType type, UUID id, CalendarActualEditRequest r, Object existing, UUID user, boolean allowOverlap) {
        if(r.date()==null || r.title()==null || r.title().isBlank())
            throw new InvalidRequestException("Date, title and a positive duration are required.");
        var previous=existing==null ? null : dto(type,existing);
        boolean sameTiming=previous!=null && previous.date().equals(r.date()) && Objects.equals(previous.startTime(),r.startTime()) && Objects.equals(previous.endTime(),r.endTime());
        int duration=(allowOverlap || sameTiming) && r.startTime()!=null && r.endTime()!=null && r.endTime().isAfter(r.startTime())
                ? (int)Math.max(1,Duration.between(r.startTime(),r.endTime()).toMinutes()) : ActivityTiming.duration(r.durationMinutes(),r.startTime(),r.endTime());
        if(type==ActualSourceType.SUPPLEMENTAL_WORK_ENTRY) duration=ActivityTiming.duration(r.durationMinutes(),(LocalTime)null,null);
        if((r.startTime()==null)!=(r.endTime()==null) || (r.startTime()!=null && !r.endTime().isAfter(r.startTime())))
            throw new InvalidRequestException("Start/end must be a same-day increasing pair, or both empty.");
        validateCategory(type,r.categoryId(),existing==null ? null : dto(type,existing).categoryId(),user);
        if(r.phaseId()!=null) phases.findByIdAndUserId(r.phaseId(),user).orElseThrow(()->new ResourceNotFoundException("Phase not found"));
        OffsetDateTime start=stored(r.date(),r.startTime()), end=stored(r.date(),r.endTime());
        UUID phase=type==ActualSourceType.LIFE_TIME_ENTRY?null:r.phaseId()!=null?r.phaseId():previous==null?null:previous.phaseId();
        if(start!=null && !allowOverlap && !sameTiming) overlap.assertNoConflict(user,r.date(),start,end,type,id,
            new ActualOverlapChecker.Content(r.title(),r.categoryId(),duration,r.memo(),phase));
        WorkRecord target=null;
        if(type!=ActualSourceType.LIFE_TIME_ENTRY && !r.date().isAfter(LocalDate.now(AppTimeZone.ZONE))) {
            LocalDate calendarDate=switch(existing) {
                case WorkTimeEntry e -> e.getCalendarDate();
                case SupplementalWorkEntry e -> e.getCalendarDate();
                case null, default -> null;
            };
            // An existing independent block remains editable after its date arrives.
            if(!r.date().equals(calendarDate)) {
                target=records.findByUserIdAndWorkDate(user,r.date())
                    .orElseThrow(()->new InvalidRequestException("이 날짜의 근무 기록을 먼저 저장한 뒤 WORK 기록을 추가하거나 이동하세요."));
                if(type==ActualSourceType.WORK_TIME_ENTRY && !target.getStatus().isWorkday())
                    throw new InvalidRequestException("정규 WORK 기록은 근무일의 근무 기록에만 추가하거나 이동할 수 있습니다.");
                if(type==ActualSourceType.SUPPLEMENTAL_WORK_ENTRY) validateSupplementalInterval(target,start,end);
            }
        }
        return new Validated(duration,target);
    }
    public DeleteResult delete(ActualSourceType type,UUID id) {
        overlap.lockOwner(users.getCurrentUserId());
        Object e=owned(type,id);
        if(e instanceof WorkTimeEntry w)bumpRecord(w.getWorkRecordId());
        if(e instanceof SupplementalWorkEntry w)bumpRecord(w.getWorkRecordId());
        var retainedPlan=planRows==null ? null : planRows.findByUserIdAndConvertedSourceTypeAndConvertedSourceId(users.getCurrentUserId(),type.name(),id).orElse(null);
        if(retainedPlan!=null)planRows.delete(retainedPlan);
        switch(type) {
            case WORK_TIME_ENTRY -> work.delete((WorkTimeEntry)e);
            case SUPPLEMENTAL_WORK_ENTRY -> supplemental.delete((SupplementalWorkEntry)e);
            case LIFE_TIME_ENTRY -> life.delete((LifeTimeEntry)e);
        }
        UUID token=UUID.randomUUID();
        Deleted value=new Deleted(users.getCurrentUserId(),type,e,retainedPlan,Instant.now().plusSeconds(30));
        afterCommit(()->{undo.entrySet().removeIf(x->x.getValue().expires().isBefore(Instant.now()));undo.put(token,value);});
        return new DeleteResult(token);
    }
    public CalendarActualEditorDto restore(UUID token) {return restoreInternal(token,false);}
    public CalendarActualEditorDto restoreAllowOverlap(UUID token) {return restoreInternal(token,true);}
    private CalendarActualEditorDto restoreInternal(UUID token,boolean allowOverlap) {
        overlap.lockOwner(users.getCurrentUserId());
        Deleted d=undo.get(token);
        if(d==null || !d.userId().equals(users.getCurrentUserId()) || d.expires().isBefore(Instant.now()))
            throw new ResourceNotFoundException("Undo has expired or is unavailable.");
        // Claim before doing any persistence: only one caller may consume a token.
        if (!undo.remove(token, d)) throw new ResourceNotFoundException("Undo is already in progress or consumed.");
        boolean transactional = TransactionSynchronizationManager.isSynchronizationActive();
        if (transactional) TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED && d.expires().isAfter(Instant.now())) undo.putIfAbsent(token, d);
            }
        });
        try {
            return restoreClaimed(d,allowOverlap);
        } catch (RuntimeException failure) {
            if (!transactional && d.expires().isAfter(Instant.now())) undo.putIfAbsent(token, d);
            throw failure;
        }
    }
    private CalendarActualEditorDto restoreClaimed(Deleted d,boolean allowOverlap) {
        CalendarActualEditorDto view=dto(d.type(),d.entity());
        if(d.entity() instanceof WorkTimeEntry e)bumpRecord(e.getWorkRecordId());
        if(d.entity() instanceof SupplementalWorkEntry e)bumpRecord(e.getWorkRecordId());
        OffsetDateTime start=stored(view.date(),view.startTime()),end=stored(view.date(),view.endTime());
        if(start!=null && !allowOverlap) overlap.assertNoConflict(d.userId(),view.date(),start,end,d.type(),null,
            new ActualOverlapChecker.Content(view.title(),view.categoryId(),view.durationMinutes(),view.memo(),view.phaseId()));
        switch(d.type()) {
            case WORK_TIME_ENTRY -> {
                WorkTimeEntry e=(WorkTimeEntry)d.entity();
                if(e.getWorkRecordId()!=null && !records.findById(e.getWorkRecordId()).orElseThrow(()->new ResourceNotFoundException("Work Log not found")).getStatus().isWorkday())
                    throw new InvalidRequestException("Regular Work Actual requires a working-day Work Log.");
                if(work.existsById(view.id())) throw new InvalidRequestException("Actual already exists");
                if(e.getWorkRecordId()!=null && work.findByWorkRecordIdOrderByPositionAsc(e.getWorkRecordId()).stream().anyMatch(x->x.getPosition().equals(e.getPosition())))
                    e.applyChanges(e.getCategoryId(),e.getItem(),e.getMinutes(),e.getMemo(),nextWorkPosition(e.getWorkRecordId()));
                work.save(e);
            }
            case SUPPLEMENTAL_WORK_ENTRY -> {
                SupplementalWorkEntry e=(SupplementalWorkEntry)d.entity();
                if(e.getWorkRecordId()!=null) validateSupplementalInterval(records.findById(e.getWorkRecordId()).orElseThrow(()->new ResourceNotFoundException("Work Log not found")),start,end);
                if(supplemental.existsById(view.id())) throw new InvalidRequestException("Actual already exists");
                if(e.getWorkRecordId()!=null && supplemental.findByWorkRecordIdOrderByPositionAsc(e.getWorkRecordId()).stream().anyMatch(x->x.getPosition().equals(e.getPosition())))
                    e.applyChanges(e.getCategoryId(),e.getItem(),e.getTotalMinutes(),e.getStartAt(),e.getEndAt(),e.getMemo(),nextSupplementalPosition(e.getWorkRecordId()));
                supplemental.save(e);
            }
            case LIFE_TIME_ENTRY -> {if(life.existsById(view.id())) throw new InvalidRequestException("Actual already exists");life.save((LifeTimeEntry)d.entity());}
        }
        if(d.retainedPlan()!=null)planRows.save(d.retainedPlan());
        return view;
    }
    private void bumpRecord(UUID id) {
        if(id!=null && entityManager!=null)entityManager.lock(records.findById(id).orElseThrow(()->new ResourceNotFoundException("Work Log not found")),jakarta.persistence.LockModeType.OPTIMISTIC_FORCE_INCREMENT);
    }
    private int nextWorkPosition(UUID recordId) {
        return work.findByWorkRecordIdOrderByPositionAsc(recordId).stream().mapToInt(WorkTimeEntry::getPosition).max().orElse(-1)+1;
    }
    private int nextSupplementalPosition(UUID recordId) {
        return supplemental.findByWorkRecordIdOrderByPositionAsc(recordId).stream().mapToInt(SupplementalWorkEntry::getPosition).max().orElse(-1)+1;
    }
    private void validateSupplementalInterval(WorkRecord record,OffsetDateTime start,OffsetDateTime end) {
        if(start!=null && record.getClockInAt()!=null && record.getClockOutAt()!=null
                && start.isBefore(record.getClockOutAt()) && end.isAfter(record.getClockInAt()))
            throw new InvalidRequestException(time(record.getClockInAt()) + "–" + time(record.getClockOutAt()) + " 기존 정규 근무시간과 겹칩니다.");
    }
    private void afterCommit(Runnable action) {
        if(!TransactionSynchronizationManager.isSynchronizationActive()) {action.run();return;}
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
            @Override public void afterCommit(){action.run();}
        });
    }
    private Object owned(ActualSourceType type,UUID id) {
        UUID user=users.getCurrentUserId();
        return switch(type) {
            case WORK_TIME_ENTRY -> work.findByIdAndUserId(id,user).orElseThrow(()->new ResourceNotFoundException("Work Actual not found"));
            case SUPPLEMENTAL_WORK_ENTRY -> supplemental.findByIdAndUserId(id,user).orElseThrow(()->new ResourceNotFoundException("Supplemental Actual not found"));
            case LIFE_TIME_ENTRY -> life.findByIdAndUserId(id,user).orElseThrow(()->new ResourceNotFoundException("Life Actual not found"));
        };
    }
    private CalendarActualEditorDto dto(ActualSourceType type,Object entity) {
        if(entity instanceof LifeTimeEntry e) return new CalendarActualEditorDto(type,e.getId(),e.getEntryDate(),e.getLifeCategoryId(),e.getTitle(),e.getDurationMinutes(),time(e.getStartAt()),time(e.getEndAt()),e.getMemo(),null);
        if(entity instanceof WorkTimeEntry e) return new CalendarActualEditorDto(type,e.getId(),date(e.getCalendarDate(),e.getWorkRecordId()),e.getCategoryId(),e.getItem(),e.getMinutes(),time(e.getStartAt()),time(e.getEndAt()),e.getMemo(),e.getPhaseId());
        SupplementalWorkEntry e=(SupplementalWorkEntry)entity;
        return new CalendarActualEditorDto(type,e.getId(),date(e.getCalendarDate(),e.getWorkRecordId()),e.getCategoryId(),e.getItem(),e.getTotalMinutes(),time(e.getStartAt()),time(e.getEndAt()),e.getMemo(),e.getPhaseId());
    }
    private LocalDate date(LocalDate calendarDate,UUID id) {
        if(calendarDate!=null) return calendarDate;
        WorkRecord record=records.findById(id).orElseThrow(()->new ResourceNotFoundException("Work Log not found"));
        if(!record.getUserId().equals(users.getCurrentUserId())) throw new ResourceNotFoundException("Work Log not found");
        return record.getWorkDate();
    }
    private LocalTime time(OffsetDateTime value){return value==null ? null : AppTimeZone.toDisplay(value).toLocalTime();}
    private OffsetDateTime stored(LocalDate date,LocalTime time){return time==null ? null : AppTimeZone.toStored(date.atTime(time));}
    private void validateCategory(ActualSourceType type,UUID category,UUID previous,UUID user) {
        if(type==ActualSourceType.LIFE_TIME_ENTRY) {
            if(category!=null && !category.equals(previous)) {
                var value=lifeCategories.findByIdAndUserId(category,user).orElseThrow(()->new ResourceNotFoundException("Life category not found"));
                if(!Boolean.TRUE.equals(value.getIsActive())) throw new InvalidRequestException("Select an active Life category");
            }
        } else {
            if(category==null) throw new InvalidRequestException("Work category is required");
            if(category.equals(previous)) return;
            var value=workCategories.findByIdAndUserId(category,user).orElseThrow(()->new ResourceNotFoundException("Work category not found"));
            if(!Boolean.TRUE.equals(value.getIsActive())) throw new InvalidRequestException("Select an active Work category");
        }
    }
}
