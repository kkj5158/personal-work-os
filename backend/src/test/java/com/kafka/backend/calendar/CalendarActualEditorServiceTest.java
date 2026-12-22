package com.kafka.backend.calendar;

import com.kafka.backend.activitycategory.*;
import com.kafka.backend.common.*;
import com.kafka.backend.lifecategory.*;
import com.kafka.backend.lifetime.*;
import com.kafka.backend.project.PhaseRepository;
import com.kafka.backend.supplementalwork.*;
import com.kafka.backend.workrecord.*;
import com.kafka.backend.worktimeentry.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.time.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CalendarActualEditorServiceTest {
    final UUID user=UUID.randomUUID();
    final LocalDate day=LocalDate.of(2026,9,9);
    final WorkTimeEntryRepository work=mock(WorkTimeEntryRepository.class);
    final SupplementalWorkEntryRepository supplemental=mock(SupplementalWorkEntryRepository.class);
    final LifeTimeEntryRepository life=mock(LifeTimeEntryRepository.class);
    final WorkRecordRepository records=mock(WorkRecordRepository.class);
    final ActivityCategoryRepository workCategories=mock(ActivityCategoryRepository.class);
    final LifeCategoryRepository lifeCategories=mock(LifeCategoryRepository.class);
    final CurrentUserProvider users=mock(CurrentUserProvider.class);
    final ActualOverlapChecker overlap=mock(ActualOverlapChecker.class);
    final PhaseRepository phases=mock(PhaseRepository.class);
    CalendarActualEditorService service=new CalendarActualEditorService(work,supplemental,life,records,workCategories,lifeCategories,users,overlap,phases);
    final ActivityCategory category=new ActivityCategory(user,"Work",UUID.randomUUID(),false);
    WorkRecord original=new WorkRecord(user,day),target=new WorkRecord(user,day.plusDays(1));
    @BeforeEach void setup(){
        when(users.getCurrentUserId()).thenReturn(user);
        when(records.findById(original.getId())).thenReturn(Optional.of(original));
        when(records.findById(target.getId())).thenReturn(Optional.of(target));
        when(records.findByUserIdAndWorkDate(user,day.plusDays(1))).thenReturn(Optional.of(target));
        when(workCategories.findByIdAndUserId(category.getId(),user)).thenReturn(Optional.of(category));
        when(work.save(any())).thenAnswer(i->i.getArgument(0));
        when(supplemental.save(any())).thenAnswer(i->i.getArgument(0));
        when(life.save(any())).thenAnswer(i->i.getArgument(0));
    }
    CalendarActualEditRequest request(ActualSourceType type){return new CalendarActualEditRequest(day.plusDays(1),type==ActualSourceType.LIFE_TIME_ENTRY ? null:category.getId()," Edited ",75,LocalTime.of(9,0),LocalTime.of(10,0)," Memo ",null);}
    UUID existing(ActualSourceType type){
        UUID id=UUID.randomUUID();
        switch(type){
            case WORK_TIME_ENTRY -> when(work.findByIdAndUserId(id,user)).thenReturn(Optional.of(new WorkTimeEntry(id,user,original.getId(),category.getId(),"Before",30,"Old",0)));
            case SUPPLEMENTAL_WORK_ENTRY -> when(supplemental.findByIdAndUserId(id,user)).thenReturn(Optional.of(new SupplementalWorkEntry(id,user,original.getId(),category.getId(),"Before",30,null,null,"Old",0)));
            case LIFE_TIME_ENTRY -> {LifeTimeEntry e=new LifeTimeEntry(user,day,null,"Before",30,null,null,"Old");id=e.getId();when(life.findByIdAndUserId(id,user)).thenReturn(Optional.of(e));}
        }
        return id;
    }
    @ParameterizedTest @EnumSource(ActualSourceType.class)
    void fullEditorMovesSourceIdentityAndDerivesScheduledWorkLifeDuration(ActualSourceType type){
        UUID id=existing(type);
        var result=service.save(type,id,request(type));
        assertThat(result.id()).isEqualTo(id);assertThat(result.date()).isEqualTo(day.plusDays(1));
        assertThat(result.title()).isEqualTo("Edited");assertThat(result.memo()).isEqualTo("Memo");
        assertThat(result.durationMinutes()).isEqualTo(type == ActualSourceType.SUPPLEMENTAL_WORK_ENTRY ? 75 : 60);
        verify(overlap).assertNoConflict(eq(user),eq(day.plusDays(1)),any(),any(),eq(type),eq(id),any());
        verify(records,never()).save(any());
    }
    @ParameterizedTest @EnumSource(ActualSourceType.class)
    void globalConflictPreventsMutation(ActualSourceType type){
        UUID id=existing(type);
        doThrow(new InvalidRequestException("overlap")).when(overlap).assertNoConflict(any(),any(),any(),any(),any(),any(),any());
        assertThatThrownBy(()->service.save(type,id,request(type))).isInstanceOf(InvalidRequestException.class);
        assertThat(service.get(type,id).title()).isEqualTo("Before");
        verify(work,never()).save(any());verify(supplemental,never()).save(any());verify(life,never()).save(any());
    }
    @ParameterizedTest @EnumSource(ActualSourceType.class)
    void deleteUndoRetainsSourceIdentityAndIsUserScoped(ActualSourceType type){
        UUID id=existing(type);UUID token=service.delete(type,id).undoToken();
        when(users.getCurrentUserId()).thenReturn(UUID.randomUUID());
        assertThatThrownBy(()->service.restore(token)).isInstanceOf(ResourceNotFoundException.class);
        when(users.getCurrentUserId()).thenReturn(user);
        var restored=service.restore(token);assertThat(restored.id()).isEqualTo(id);assertThat(restored.title()).isEqualTo("Before");
        assertThatThrownBy(()->service.restore(token)).isInstanceOf(ResourceNotFoundException.class);
    }
    @Test void workCreationNeverFabricatesAttendance(){
        when(records.findByUserIdAndWorkDate(user,day.plusDays(1))).thenReturn(Optional.empty());
        assertThatThrownBy(()->service.save(ActualSourceType.SUPPLEMENTAL_WORK_ENTRY,null,request(ActualSourceType.SUPPLEMENTAL_WORK_ENTRY))).isInstanceOf(InvalidRequestException.class);
        verify(records,never()).save(any());verify(supplemental,never()).save(any());
    }
    @Test void rejectsRegularWorkOnNonworkingDate(){
        target.applyChanges(WorkAttendanceStatus.DAY_OFF,null,null,null,null,null,null,null,null,null,null,false,null);
        UUID id=existing(ActualSourceType.WORK_TIME_ENTRY);
        assertThatThrownBy(()->service.save(ActualSourceType.WORK_TIME_ENTRY,id,request(ActualSourceType.WORK_TIME_ENTRY))).isInstanceOf(InvalidRequestException.class);
    }
    @Test void rejectsSupplementalOverlapWithRegularAttendance(){
        target.applyChanges(WorkAttendanceStatus.WORK,AppTimeZone.toStored(day.plusDays(1).atTime(8,0)),AppTimeZone.toStored(day.plusDays(1).atTime(18,0)),null,null,null,null,null,null,null,null,false,null);
        UUID id=existing(ActualSourceType.SUPPLEMENTAL_WORK_ENTRY);
        assertThatThrownBy(()->service.save(ActualSourceType.SUPPLEMENTAL_WORK_ENTRY,id,request(ActualSourceType.SUPPLEMENTAL_WORK_ENTRY))).isInstanceOf(InvalidRequestException.class);
    }
    @Test void foreignSourceCannotBeReadOrDeleted(){
        assertThatThrownBy(()->service.get(ActualSourceType.LIFE_TIME_ENTRY,UUID.randomUUID())).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(()->service.delete(ActualSourceType.LIFE_TIME_ENTRY,UUID.randomUUID())).isInstanceOf(ResourceNotFoundException.class);
    }
    @Test void partialScheduleRejected(){
        var r=new CalendarActualEditRequest(day,null,"Bad",30,LocalTime.NOON,null,null,null);
        assertThatThrownBy(()->service.save(ActualSourceType.LIFE_TIME_ENTRY,null,r)).isInstanceOf(InvalidRequestException.class);
    }
    @Test void appendAfterDeletionUsesMaximumPositionNotListSize(){
        when(work.findByWorkRecordIdOrderByPositionAsc(target.getId())).thenReturn(List.of(
            new WorkTimeEntry(UUID.randomUUID(),user,target.getId(),category.getId(),"Sibling",30,null,4)));
        var result=service.save(ActualSourceType.WORK_TIME_ENTRY,null,request(ActualSourceType.WORK_TIME_ENTRY));
        var captor=org.mockito.ArgumentCaptor.forClass(WorkTimeEntry.class);
        verify(work).save(captor.capture());assertThat(captor.getValue().getPosition()).isEqualTo(5);
    }
    @Test void undoConflictRetainsTokenForRetry(){
        UUID id=existing(ActualSourceType.LIFE_TIME_ENTRY);
        LifeTimeEntry entry=life.findByIdAndUserId(id,user).orElseThrow();
        entry.schedule(AppTimeZone.toStored(day.atTime(9,0)),AppTimeZone.toStored(day.atTime(10,0)));
        UUID token=service.delete(ActualSourceType.LIFE_TIME_ENTRY,id).undoToken();
        doThrow(new InvalidRequestException("overlap")).when(overlap).assertNoConflict(any(),any(),any(),any(),any(),isNull(),any());
        assertThatThrownBy(()->service.restore(token)).isInstanceOf(InvalidRequestException.class);
        verify(life,never()).save(any());
        doNothing().when(overlap).assertNoConflict(any(),any(),any(),any(),any(),isNull(),any());
        assertThat(service.restore(token).id()).isEqualTo(id);
    }
    @Test void concurrentUndoCannotConsumeTheSameTokenTwice() throws Exception {
        UUID id=existing(ActualSourceType.LIFE_TIME_ENTRY);
        UUID token=service.delete(ActualSourceType.LIFE_TIME_ENTRY,id).undoToken();
        var entered=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        when(life.save(any())).thenAnswer(i->{entered.countDown();
            if(!release.await(5,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Timed out");
            return i.getArgument(0);});
        try(var executor=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var first=executor.submit(()->service.restore(token));
            try {
                assertThat(entered.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(()->service.restore(token)).isInstanceOf(ResourceNotFoundException.class);
            } finally { release.countDown(); }
            assertThat(first.get(5,java.util.concurrent.TimeUnit.SECONDS).id()).isEqualTo(id);
        }
        verify(life,times(1)).save(any());
    }

    @ParameterizedTest @EnumSource(ActualSourceType.class)
    void bidirectionalSchedulingAndCrossDateMovementKeepSourceIdentityAndExactDuration(ActualSourceType type){
        UUID id=existing(type);UUID categoryId=type==ActualSourceType.LIFE_TIME_ENTRY ? null:category.getId();
        when(records.findByUserIdAndWorkDate(user,day)).thenReturn(Optional.of(original));
        var scheduled=service.save(type,id,new CalendarActualEditRequest(day.plusDays(1),categoryId,"Before",35,LocalTime.of(14,0),LocalTime.of(14,35),"Old",null));
        assertThat(scheduled.id()).isEqualTo(id);assertThat(scheduled.durationMinutes()).isEqualTo(35);
        var moved=service.save(type,id,new CalendarActualEditRequest(day,categoryId,"Before",35,LocalTime.of(14,5),LocalTime.of(14,40),"Old",null));
        assertThat(moved.id()).isEqualTo(id);assertThat(moved.date()).isEqualTo(day);assertThat(moved.startTime()).isEqualTo(LocalTime.of(14,5));assertThat(moved.durationMinutes()).isEqualTo(35);
        var unscheduled=service.save(type,id,new CalendarActualEditRequest(day.plusDays(1),categoryId,"Before",35,null,null,"Old",null));
        assertThat(unscheduled.id()).isEqualTo(id);assertThat(unscheduled.date()).isEqualTo(day.plusDays(1));
        assertThat(unscheduled.startTime()).isNull();assertThat(unscheduled.endTime()).isNull();assertThat(unscheduled.durationMinutes()).isEqualTo(35);
        assertThat(unscheduled.title()).isEqualTo("Before");assertThat(unscheduled.categoryId()).isEqualTo(categoryId);assertThat(unscheduled.memo()).isEqualTo("Old");
        verify(records,never()).save(any());
    }
    @Test void lifeActualCanBeCreatedForPastTodayAndFutureDates() {
        var today=LocalDate.now(AppTimeZone.ZONE);
        for(var date:List.of(today.minusDays(1),today,today.plusDays(1),today.plusWeeks(1))) {
            var saved=service.save(ActualSourceType.LIFE_TIME_ENTRY,null,new CalendarActualEditRequest(date,null,"Committed",60,LocalTime.of(22,0),LocalTime.of(23,0),null,null));
            assertThat(saved.date()).isEqualTo(date);
            assertThat(saved.durationMinutes()).isEqualTo(60);
        }
        verify(life,times(4)).save(any());
    }

    @Test void futureWorkActualUsesCalendarDateWithoutCreatingAttendance() {
        var date=LocalDate.now(AppTimeZone.ZONE).plusDays(1);
        for (var type : List.of(ActualSourceType.WORK_TIME_ENTRY,ActualSourceType.SUPPLEMENTAL_WORK_ENTRY)) {
            var saved=service.save(type,null,new CalendarActualEditRequest(date,category.getId(),"Scheduled",45,LocalTime.of(9,0),LocalTime.of(10,0),null,null));
            assertThat(saved.date()).isEqualTo(date);
            assertThat(saved.sourceType()).isEqualTo(type);
            assertThat(saved.durationMinutes()).isEqualTo(type==ActualSourceType.WORK_TIME_ENTRY ? 60 : 45);
        }
        verify(work).save(argThat(entry -> entry.getWorkRecordId()==null && date.equals(entry.getCalendarDate())));
        verify(supplemental).save(argThat(entry -> entry.getWorkRecordId()==null && date.equals(entry.getCalendarDate())));
        verify(records,never()).save(any());
    }
    @Test void deletingAndUndoingConvertedActualDeletesAndRestoresItsHiddenPlan() {
        UUID id=existing(ActualSourceType.LIFE_TIME_ENTRY);
        var rows=mock(com.kafka.backend.plannedtimeblock.PlannedTimeBlockRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"planRows",rows);
        var p=new com.kafka.backend.plannedtimeblock.PlannedTimeBlock(user,com.kafka.backend.plannedtimeblock.PlanDomainType.LIFE,"Plan",null,null,null,null,null,null);
        p.convertToActual(ActualSourceType.LIFE_TIME_ENTRY.name(),id);
        when(rows.findByUserIdAndConvertedSourceTypeAndConvertedSourceId(user,ActualSourceType.LIFE_TIME_ENTRY.name(),id)).thenReturn(Optional.of(p));
        var token=service.delete(ActualSourceType.LIFE_TIME_ENTRY,id).undoToken();verify(rows).delete(p);
        service.restore(token);verify(rows).save(p);
    }
    @Test void calendarWorkMutationAdvancesOwningWorkRecordVersion() {
        var manager=mock(jakarta.persistence.EntityManager.class);org.springframework.test.util.ReflectionTestUtils.setField(service,"entityManager",manager);
        service.save(ActualSourceType.WORK_TIME_ENTRY,null,request(ActualSourceType.WORK_TIME_ENTRY));
        verify(manager).lock(target,jakarta.persistence.LockModeType.OPTIMISTIC_FORCE_INCREMENT);
    }

    @ParameterizedTest
    @EnumSource(value=ActualSourceType.class, names={"WORK_TIME_ENTRY","SUPPLEMENTAL_WORK_ENTRY"})
    void lifeToWorkKeepsContentAndRepointsTheRetainedPlan(ActualSourceType type) {
        var start=AppTimeZone.toStored(day.plusDays(1).atTime(19,30));
        var end=AppTimeZone.toStored(day.plusDays(1).atTime(23,59));
        var source=new LifeTimeEntry(user,day.plusDays(1),null,"POS KEEP",269,start,end,"note");
        when(life.findByIdAndUserId(source.getId(),user)).thenReturn(Optional.of(source));
        var plans=mock(com.kafka.backend.plannedtimeblock.PlannedTimeBlockRepository.class);
        var plan=mock(com.kafka.backend.plannedtimeblock.PlannedTimeBlock.class);
        var em=mock(jakarta.persistence.EntityManager.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"planRows",plans);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"entityManager",em);
        when(plans.findByUserIdAndConvertedSourceTypeAndConvertedSourceId(user,"LIFE_TIME_ENTRY",source.getId()))
                .thenReturn(Optional.of(plan));
        var saved=service.transferLife(source.getId(),type,category.getId());
        assertThat(saved.sourceType()).isEqualTo(type);
        assertThat(saved.categoryId()).isEqualTo(category.getId());
        assertThat(saved.date()).isEqualTo(day.plusDays(1));
        assertThat(saved.title()).isEqualTo("POS KEEP");
        assertThat(saved.memo()).isEqualTo("note");
        assertThat(saved.startTime()).isEqualTo(LocalTime.of(19,30));
        assertThat(saved.endTime()).isEqualTo(LocalTime.of(23,59));
        assertThat(saved.durationMinutes()).isEqualTo(269);
        verify(overlap).assertNoConflict(eq(user),eq(saved.date()),eq(start),eq(end),
                eq(ActualSourceType.LIFE_TIME_ENTRY),eq(source.getId()),any());
        verify(plan).convertToActual(type.name(),saved.id());
        verify(life).delete(source);
        verify(em).flush();
    }

    @Test void rejectedLifeToWorkNeverDeletesTheOriginal() {
        var id=existing(ActualSourceType.LIFE_TIME_ENTRY);
        assertThatThrownBy(()->service.transferLife(id,ActualSourceType.WORK_TIME_ENTRY,UUID.randomUUID()))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(()->service.transferLife(UUID.randomUUID(),ActualSourceType.WORK_TIME_ENTRY,category.getId()))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(()->service.toWork(id,ActualSourceType.WORK_TIME_ENTRY,null,UUID.randomUUID()))
                .isInstanceOf(InvalidRequestException.class);
        verify(life,never()).delete(any());
        verify(work,never()).save(any());
    }
}
