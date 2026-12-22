package com.kafka.backend.workrecord;

import com.kafka.backend.checklist.ChecklistSnapshotService;
import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.common.InvalidRequestException;
import com.kafka.backend.common.OptimisticLockConflictException;
import com.kafka.backend.common.ResourceNotFoundException;
import com.kafka.backend.leaveallowance.LeaveAllowanceService;
import com.kafka.backend.starttimecriterion.StartTimeCriterion;
import com.kafka.backend.starttimecriterion.StartTimeCriterionRepository;
import com.kafka.backend.supplementalwork.SupplementalWorkEntryService;
import com.kafka.backend.worktimeentry.WorkTimeEntryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WorkRecordServiceTest {

    private static final UUID USER_ID = UUID.randomUUID();
    private static final LocalDate WORK_DATE = LocalDate.of(2026, 8, 24);
    private static final LocalDate TODAY = LocalDate.now(com.kafka.backend.common.AppTimeZone.ZONE);

    @Mock
    private WorkRecordRepository repository;

    @Mock
    private StartTimeCriterionRepository criterionRepository;

    @Mock
    private WorkTimeEntryService workTimeEntryService;

    @Mock
    private SupplementalWorkEntryService supplementalWorkEntryService;

    @Mock
    private LeaveAllowanceService leaveAllowanceService;

    @Mock
    private ChecklistSnapshotService checklistSnapshotService;

    @Mock
    private CurrentUserProvider currentUserProvider;

    @Mock
    private jakarta.persistence.EntityManager entityManager;

    @Mock
    private com.kafka.backend.calendar.ActualOverlapChecker overlapChecker;

    private WorkRecordService newService() {
        return new WorkRecordService(repository, criterionRepository, workTimeEntryService, supplementalWorkEntryService, leaveAllowanceService, checklistSnapshotService, currentUserProvider, entityManager, overlapChecker);
    }

    private static WorkRecordRequest workingRequest(LocalTime clockIn, LocalTime clockOut, UUID criterionId, Integer expectedVersion) {
        return new WorkRecordRequest(WorkAttendanceStatus.WORK, clockIn, clockOut, "카프카 사무실", null, null, criterionId, expectedVersion, null, null, null);
    }

    @Test
    void createsANewWorkingRecordWhenNoneExists() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord created = newService().upsert(WORK_DATE, workingRequest(LocalTime.of(9, 0), null, null, null));

        assertThat(created.getUserId()).isEqualTo(USER_ID);
        assertThat(created.getWorkDate()).isEqualTo(WORK_DATE);
        assertThat(created.getStatus()).isEqualTo(WorkAttendanceStatus.WORK);
        assertThat(created.getClockInAt()).isNotNull();
    }

    @Test
    void updatesAnOwnedRecordWhenVersionMatches() {
        WorkRecord existing = new WorkRecord(USER_ID, WORK_DATE);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord updated = newService().upsert(WORK_DATE, workingRequest(LocalTime.of(9, 30), null, null, null));

        assertThat(updated.getClockInAt()).isNotNull();
    }

    @Test
    void rejectsUpdateWhenVersionIsStale() {
        WorkRecord existing = mock(WorkRecord.class);
        when(existing.getVersion()).thenReturn(3);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, workingRequest(LocalTime.of(9, 0), null, null, 2)))
                .isInstanceOf(OptimisticLockConflictException.class);
    }

    @Test
    void listInRangeIsScopedToCurrentUser() {
        LocalDate from = LocalDate.of(2026, 8, 1);
        LocalDate to = LocalDate.of(2026, 8, 31);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDateBetweenOrderByWorkDateAsc(USER_ID, from, to)).thenReturn(List.of());

        newService().listInRange(from, to);

        verify(repository).findByUserIdAndWorkDateBetweenOrderByWorkDateAsc(USER_ID, from, to);
    }

    @Test
    void rejectsListWhenToIsBeforeFrom() {
        LocalDate from = LocalDate.of(2026, 8, 31);
        LocalDate to = LocalDate.of(2026, 8, 1);

        assertThatThrownBy(() -> newService().listInRange(from, to))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void findNeverCreatesARecordForAMissingDate() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());

        Optional<WorkRecord> result = newService().find(WORK_DATE);

        assertThat(result).isEmpty();
        verify(repository, never()).save(any());
    }

    @Test
    void rejectsNonWorkingRecordCarryingClockTimes() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());

        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.DAY_OFF, LocalTime.of(9, 0), null, null, null, null, null, null, null, null, null
        );

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, request))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void rejectsANonWorkingRecordCarryingAWorkScore() {
        // Confirmed policy (pre-production fix pass): WORK/EARLY_LEAVE are
        // the only statuses that may retain a work score — a non-working
        // status must always persist workScore as null, never a leftover
        // or directly-requested non-null value.
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());

        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.PAID_LEAVE, null, null, null, 80, null, null, null, null, null, null
        );

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, request))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void allowsANonWorkingRecordWithNoWorkScore() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.PAID_LEAVE, null, null, null, null, null, null, null, null, null, null
        );

        WorkRecord created = newService().upsert(WORK_DATE, request);

        assertThat(created.getWorkScore()).isNull();
    }

    @Test
    void rejectsACriterionOwnedByAnotherUser() {
        UUID foreignCriterionId = UUID.randomUUID();

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(criterionRepository.findByIdAndUserId(foreignCriterionId, USER_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, workingRequest(LocalTime.of(9, 0), null, foreignCriterionId, null)))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void rejectsNewlyApplyingAnInactiveCriterion() {
        UUID criterionId = UUID.randomUUID();
        StartTimeCriterion inactiveCriterion = mock(StartTimeCriterion.class);
        when(inactiveCriterion.isSelectableForNewUse()).thenReturn(false);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(criterionRepository.findByIdAndUserId(criterionId, USER_ID)).thenReturn(Optional.of(inactiveCriterion));

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, workingRequest(LocalTime.of(9, 0), null, criterionId, null)))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void snapshotsTheCriterionNameAndStartTimeOnFirstApplication() {
        UUID criterionId = UUID.randomUUID();
        StartTimeCriterion criterion = new StartTimeCriterion(USER_ID, "오후 출근", LocalTime.of(15, 0), 0, 0, null);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(criterionRepository.findByIdAndUserId(criterionId, USER_ID)).thenReturn(Optional.of(criterion));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord created = newService().upsert(WORK_DATE, workingRequest(LocalTime.of(15, 10), null, criterionId, null));

        assertThat(created.getAppliedCriterionName()).isEqualTo("오후 출근");
        assertThat(created.getAppliedStartTime()).isEqualTo(LocalTime.of(15, 0));
    }

    @Test
    void preservesTheExistingSnapshotWhenTheSameCriterionIsResentUnchanged() {
        UUID criterionId = UUID.randomUUID();
        WorkRecord existing = new WorkRecord(USER_ID, WORK_DATE);
        existing.applyChanges(
                WorkAttendanceStatus.WORK, null, null, null, null, null, "old memo",
                criterionId, "오후 출근", LocalTime.of(15, 0), 0, false, null
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        // Same criterionId re-sent while only the memo actually changes —
        // the criterion repository must never be consulted, and the frozen
        // snapshot must survive untouched even though the mock criterion
        // repository has no stub for this id at all (proving it's never called).
        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.WORK, null, null, null, null, "new memo", criterionId, null, null, null, null
        );

        WorkRecord updated = newService().upsert(WORK_DATE, request);

        assertThat(updated.getAppliedCriterionName()).isEqualTo("오후 출근");
        assertThat(updated.getAppliedStartTime()).isEqualTo(LocalTime.of(15, 0));
        assertThat(updated.getMemo()).isEqualTo("new memo");
        verify(criterionRepository, never()).findByIdAndUserId(any(), any());
    }

    @Test
    void overnightClockOutBeforeClockInBelongsToTheNextDay() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord created = newService().upsert(WORK_DATE, workingRequest(LocalTime.of(19, 0), LocalTime.of(1, 0), null, null));

        assertThat(created.getClockOutAt().toLocalDate()).isEqualTo(WORK_DATE.plusDays(1));
        assertThat(created.getBasicWorkMinutes()).isEqualTo(6 * 60);
    }

    @Test
    void rejectsEqualClockInAndClockOut() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, workingRequest(LocalTime.of(9, 0), LocalTime.of(9, 0), null, null)))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void rejectsClockOutWithoutClockIn() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, workingRequest(null, LocalTime.of(18, 0), null, null)))
                .isInstanceOf(InvalidRequestException.class);
    }

    // --- Lateness (WorkRecordResponse.from) ---

    @Test
    void exactStartTimeIsNotLate() {
        WorkRecord record = new WorkRecord(USER_ID, WORK_DATE);
        record.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(15, 0)),
                null, null, null, null, null,
                UUID.randomUUID(), "오후 출근", LocalTime.of(15, 0), 0, false, null
        );

        WorkRecordResponse response = WorkRecordResponse.from(record, List.of(), List.of());

        assertThat(response.latenessMinutes()).isZero();
    }

    @Test
    void laterClockInProducesPositiveLatenessMinutes() {
        WorkRecord record = new WorkRecord(USER_ID, WORK_DATE);
        record.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(15, 10)),
                null, null, null, null, null,
                UUID.randomUUID(), "오후 출근", LocalTime.of(15, 0), 0, false, null
        );

        WorkRecordResponse response = WorkRecordResponse.from(record, List.of(), List.of());

        assertThat(response.latenessMinutes()).isEqualTo(10);
    }

    @Test
    void noCriterionProducesNotApplicableLateness() {
        WorkRecord record = new WorkRecord(USER_ID, WORK_DATE);
        record.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(9, 0)),
                null, null, null, null, null,
                null, null, null, null, false, null
        );

        WorkRecordResponse response = WorkRecordResponse.from(record, List.of(), List.of());

        assertThat(response.latenessMinutes()).isNull();
    }

    // --- Lateness grace period (pre-production final polish) ---
    // Criterion 09:00, grace 5: effective threshold 09:05. Boundary table
    // from the requirement: 09:00->0, 09:04->0, 09:05->0, 09:06->1, 09:10->5.

    private static WorkRecordResponse latenessResponseForGrace(LocalTime clockIn, LocalTime criterionStart, int graceMinutes) {
        WorkRecord record = new WorkRecord(USER_ID, WORK_DATE);
        record.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(clockIn)),
                null, null, null, null, null,
                UUID.randomUUID(), "오전 출근", criterionStart, graceMinutes, false, null
        );
        return WorkRecordResponse.from(record, List.of(), List.of());
    }

    @Test
    void clockInAtTheRawStartTimeIsOnTimeWithGrace() {
        assertThat(latenessResponseForGrace(LocalTime.of(9, 0), LocalTime.of(9, 0), 5).latenessMinutes()).isZero();
    }

    @Test
    void clockInBeforeTheEffectiveThresholdIsOnTimeWithGrace() {
        assertThat(latenessResponseForGrace(LocalTime.of(9, 4), LocalTime.of(9, 0), 5).latenessMinutes()).isZero();
    }

    @Test
    void clockInExactlyAtTheEffectiveThresholdIsOnTimeWithGrace() {
        assertThat(latenessResponseForGrace(LocalTime.of(9, 5), LocalTime.of(9, 0), 5).latenessMinutes()).isZero();
    }

    @Test
    void clockInOneMinuteBeyondTheEffectiveThresholdIsLateByOneMinute() {
        assertThat(latenessResponseForGrace(LocalTime.of(9, 6), LocalTime.of(9, 0), 5).latenessMinutes()).isEqualTo(1);
    }

    @Test
    void clockInWellBeyondTheEffectiveThresholdIsLateByTheFullOverage() {
        assertThat(latenessResponseForGrace(LocalTime.of(9, 10), LocalTime.of(9, 0), 5).latenessMinutes()).isEqualTo(5);
    }

    @Test
    void graceZeroPreservesThePreGracePeriodBehavior() {
        assertThat(latenessResponseForGrace(LocalTime.of(9, 1), LocalTime.of(9, 0), 0).latenessMinutes()).isEqualTo(1);
    }

    @Test
    void aRecordWithNoGraceSnapshotIsTreatedAsGraceZero() {
        // Simulates a row persisted before this feature existed — appliedGraceMinutes
        // is null, not 0, and must still behave exactly like grace 0.
        WorkRecord record = new WorkRecord(USER_ID, WORK_DATE);
        record.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(9, 1)),
                null, null, null, null, null,
                UUID.randomUUID(), "오전 출근", LocalTime.of(9, 0), null, false, null
        );

        WorkRecordResponse response = WorkRecordResponse.from(record, List.of(), List.of());

        assertThat(response.latenessMinutes()).isEqualTo(1);
    }

    @Test
    void snapshotsTheCriterionsGraceMinutesOnFirstApplication() {
        UUID criterionId = UUID.randomUUID();
        StartTimeCriterion criterion = new StartTimeCriterion(USER_ID, "오후 출근", LocalTime.of(15, 0), 0, 5, null);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(criterionRepository.findByIdAndUserId(criterionId, USER_ID)).thenReturn(Optional.of(criterion));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord created = newService().upsert(WORK_DATE, workingRequest(LocalTime.of(15, 4), null, criterionId, null));

        assertThat(created.getAppliedGraceMinutes()).isEqualTo(5);
        assertThat(WorkRecordResponse.from(created, List.of(), List.of()).latenessMinutes()).isZero();
    }

    @Test
    void historicalRecordKeepsItsOldGraceSnapshotAfterTheCriterionIsEditedToADifferentGrace() {
        // The record already snapshotted grace 5. The reusable criterion has
        // since been edited to grace 10 (represented here by the live
        // criterion repository stub reporting grace 10) — re-sending the
        // *same* criterion id on an unrelated edit (e.g. a memo change) must
        // preserve the record's own frozen grace 5, never re-read the live
        // criterion's now-different grace.
        UUID criterionId = UUID.randomUUID();
        WorkRecord existing = new WorkRecord(USER_ID, WORK_DATE);
        existing.applyChanges(
                WorkAttendanceStatus.WORK, null, null, null, null, null, "old memo",
                criterionId, "오후 출근", LocalTime.of(15, 0), 5, false, null
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.WORK, null, null, null, null, "new memo", criterionId, null, null, null, null
        );

        WorkRecord updated = newService().upsert(WORK_DATE, request);

        assertThat(updated.getAppliedGraceMinutes()).isEqualTo(5);
        assertThat(updated.getMemo()).isEqualTo("new memo");
        verify(criterionRepository, never()).findByIdAndUserId(any(), any());
    }

    @Test
    void aNewRecordAppliedAfterTheCriterionIsEditedUsesTheNewGrace() {
        // A *different* record (or the same record re-selecting the
        // criterion as a genuinely new application) must pick up whatever
        // the criterion's grace is right now — snapshot immutability only
        // protects a record that already applied the old value.
        UUID criterionId = UUID.randomUUID();
        StartTimeCriterion editedCriterion = new StartTimeCriterion(USER_ID, "오후 출근", LocalTime.of(15, 0), 0, 10, null);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(criterionRepository.findByIdAndUserId(criterionId, USER_ID)).thenReturn(Optional.of(editedCriterion));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord created = newService().upsert(WORK_DATE, workingRequest(LocalTime.of(15, 8), null, criterionId, null));

        assertThat(created.getAppliedGraceMinutes()).isEqualTo(10);
        assertThat(WorkRecordResponse.from(created, List.of(), List.of()).latenessMinutes()).isZero();
    }

    @Test
    void onTimeOverrideEligibilityUsesTheGraceAdjustedLateness() {
        // A clock-in inside the grace window is already on time — the
        // backend must reject requesting an override for it, exactly like
        // rejectsOnTimeOverrideWhenNotActuallyLate does for the no-grace case.
        UUID criterionId = UUID.randomUUID();
        StartTimeCriterion criterion = new StartTimeCriterion(USER_ID, "오후 출근", LocalTime.of(15, 0), 0, 5, null);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(criterionRepository.findByIdAndUserId(criterionId, USER_ID)).thenReturn(Optional.of(criterion));

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, workingRequestWithOverride(LocalTime.of(15, 4), criterionId, null, true)))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void onTimeOverrideIsEligibleOnlyBeyondTheGraceAdjustedThreshold() {
        UUID criterionId = UUID.randomUUID();
        StartTimeCriterion criterion = new StartTimeCriterion(USER_ID, "오후 출근", LocalTime.of(15, 0), 0, 5, null);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(criterionRepository.findByIdAndUserId(criterionId, USER_ID)).thenReturn(Optional.of(criterion));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord created = newService().upsert(WORK_DATE, workingRequestWithOverride(LocalTime.of(15, 6), criterionId, null, true));

        assertThat(created.isOnTimeOverride()).isTrue();
    }

    // --- On-time override ("정시 출근 처리") ---

    private static WorkRecordRequest workingRequestWithOverride(LocalTime clockIn, UUID criterionId, Integer expectedVersion, Boolean isOnTimeOverride) {
        return new WorkRecordRequest(WorkAttendanceStatus.WORK, clockIn, null, null, null, null, criterionId, expectedVersion, null, isOnTimeOverride, null);
    }

    @Test
    void appliesOnTimeOverrideWhenGenuinelyLateWithACriterion() {
        UUID criterionId = UUID.randomUUID();
        StartTimeCriterion criterion = new StartTimeCriterion(USER_ID, "오전 출근", LocalTime.of(9, 0), 0, 0, null);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(criterionRepository.findByIdAndUserId(criterionId, USER_ID)).thenReturn(Optional.of(criterion));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord created = newService().upsert(WORK_DATE, workingRequestWithOverride(LocalTime.of(9, 10), criterionId, null, true));

        assertThat(created.isOnTimeOverride()).isTrue();
    }

    @Test
    void appliesOnTimeOverrideWhenTheExistingClockInRoundTrippedThroughPostgresWithADifferentOffsetRepresentation() {
        // Regression test for a bug caught only by real end-to-end browser
        // testing against actual PostgreSQL — invisible to every mock-based
        // test, since a mock never round-trips a value through a real
        // TIMESTAMPTZ column. Two independent issues, both fixed by
        // WorkRecordService.toComparableMinute:
        //   1. TIMESTAMPTZ does not store an offset — Postgres/the JDBC
        //      driver returns an existing row's clock-in normalized to a UTC
        //      ("Z") offset, while a freshly computed value from the current
        //      request uses AppTimeZone's own +09:00. Same instant, but
        //      OffsetDateTime.equals() (unlike isEqual()) also compares the
        //      offset itself, so every resend of an *unchanged* clock-in
        //      looked like a change on the very next save after a real
        //      round-trip — the override could never actually be applied.
        //   2. The dedicated clock-in action stamps full second/nanosecond
        //      precision, but every clock time the client can ever resend
        //      through the generic upsert is "HH:MM" only, so a
        //      reconstruction from that string is always exactly zero-second.
        UUID criterionId = UUID.randomUUID();
        WorkRecord existing = new WorkRecord(USER_ID, WORK_DATE);
        // Same real instant as WORK_DATE 09:10 KST, but deliberately
        // represented with a UTC offset and non-zero seconds/nanos — exactly
        // what a real clock-in, read back from a TIMESTAMPTZ column, looks
        // like by the time it reaches this comparison.
        java.time.OffsetDateTime existingClockInAt = com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(9, 10))
                .withOffsetSameInstant(java.time.ZoneOffset.UTC)
                .plusSeconds(37)
                .plusNanos(123_000_000);
        existing.applyChanges(
                WorkAttendanceStatus.WORK,
                existingClockInAt,
                null, null, null, null, null,
                criterionId, "오전 출근", LocalTime.of(9, 0), 0, false, null
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord updated = newService().upsert(WORK_DATE, workingRequestWithOverride(LocalTime.of(9, 10), criterionId, null, true));

        assertThat(updated.isOnTimeOverride()).isTrue();
    }

    @Test
    void rejectsOnTimeOverrideWhenNotActuallyLate() {
        UUID criterionId = UUID.randomUUID();
        StartTimeCriterion criterion = new StartTimeCriterion(USER_ID, "오전 출근", LocalTime.of(9, 0), 0, 0, null);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(criterionRepository.findByIdAndUserId(criterionId, USER_ID)).thenReturn(Optional.of(criterion));

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, workingRequestWithOverride(LocalTime.of(9, 0), criterionId, null, true)))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void rejectsOnTimeOverrideWithoutAnAppliedCriterion() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, workingRequestWithOverride(LocalTime.of(9, 10), null, null, true)))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void invalidatesOnTimeOverrideWhenClockInChanges() {
        UUID criterionId = UUID.randomUUID();
        WorkRecord existing = new WorkRecord(USER_ID, WORK_DATE);
        existing.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(9, 10)),
                null, null, null, null, null,
                criterionId, "오전 출근", LocalTime.of(9, 0), 0, true, null
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        // Same criterion re-sent, but clockIn actually moves — the previous
        // override must not silently survive a materially different time.
        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.WORK, LocalTime.of(9, 20), null, null, null, null, criterionId, null, null, true, null
        );

        WorkRecord updated = newService().upsert(WORK_DATE, request);

        assertThat(updated.isOnTimeOverride()).isFalse();
    }

    @Test
    void invalidatesOnTimeOverrideWhenLeavingWorkdayStatus() {
        UUID criterionId = UUID.randomUUID();
        WorkRecord existing = new WorkRecord(USER_ID, WORK_DATE);
        existing.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(9, 10)),
                null, null, null, null, null,
                criterionId, "오전 출근", LocalTime.of(9, 0), 0, true, null
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.DAY_OFF, null, null, null, null, null, null, null, null, null, null
        );

        WorkRecord updated = newService().upsert(WORK_DATE, request);

        assertThat(updated.isOnTimeOverride()).isFalse();
    }

    // --- Dedicated clock-in / clock-out / clear actions ---

    @Test
    void clockInStampsTheCurrentTimeWhenEligible() {
        UUID criterionId = UUID.randomUUID();
        StartTimeCriterion criterion = mock(StartTimeCriterion.class);
        when(criterion.isSelectableForNewUse()).thenReturn(true);
        when(criterionRepository.findByIdAndUserId(criterionId, USER_ID)).thenReturn(Optional.of(criterion));
        WorkRecord existing = new WorkRecord(USER_ID, TODAY);
        existing.applyChanges(
                WorkAttendanceStatus.WORK, null, null, null, null, null, null,
                criterionId, "오전 출근", LocalTime.of(9, 0), 0, false, null
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, TODAY)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord result = newService().clockIn(TODAY, new WorkRecordActionRequest(null));

        assertThat(result.getClockInAt()).isNotNull();
    }

    @Test
    void clockInRejectsWhenNoCriterionApplied() {
        WorkRecord existing = new WorkRecord(USER_ID, TODAY);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, TODAY)).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> newService().clockIn(TODAY, new WorkRecordActionRequest(null)))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void clockInRejectsWhenAlreadyClockedIn() {
        WorkRecord existing = new WorkRecord(USER_ID, TODAY);
        existing.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(TODAY.atTime(9, 0)),
                null, null, null, null, null,
                UUID.randomUUID(), "오전 출근", LocalTime.of(9, 0), 0, false, null
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, TODAY)).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> newService().clockIn(TODAY, new WorkRecordActionRequest(null)))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void clockInRejectsForANonTodayDate() {
        assertThatThrownBy(() -> newService().clockIn(WORK_DATE, new WorkRecordActionRequest(null)))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void clockInRejectsWhenNoRecordExists() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, TODAY)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> newService().clockIn(TODAY, new WorkRecordActionRequest(null)))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void clockInRejectsStaleVersion() {
        WorkRecord existing = mock(WorkRecord.class);
        when(existing.getVersion()).thenReturn(3);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, TODAY)).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> newService().clockIn(TODAY, new WorkRecordActionRequest(1)))
                .isInstanceOf(OptimisticLockConflictException.class);
    }

    @Test
    void clockOutComputesDurationFromExistingClockIn() {
        var clockIn = java.time.OffsetDateTime.now(com.kafka.backend.common.AppTimeZone.ZONE).minusHours(2);
        WorkRecord existing = new WorkRecord(USER_ID, TODAY);
        existing.applyChanges(
                WorkAttendanceStatus.WORK,
                clockIn,
                null, null, null, null, null,
                UUID.randomUUID(), "오전 출근", LocalTime.of(9, 0), 0, false, null
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, TODAY)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord result = newService().clockOut(TODAY, new WorkRecordActionRequest(null));

        assertThat(result.getClockOutAt()).isNotNull();
        assertThat(result.getBasicWorkMinutes()).isEqualTo(
                (int) java.time.Duration.between(clockIn, result.getClockOutAt()).toMinutes());
    }

    @Test
    void clockOutRejectsWhenTheExistingClockInIsStillInTheFuture() {
        WorkRecord existing = new WorkRecord(USER_ID, TODAY);
        existing.applyChanges(
                WorkAttendanceStatus.WORK,
                java.time.OffsetDateTime.now(com.kafka.backend.common.AppTimeZone.ZONE).plusHours(1),
                null, null, null, null, null,
                UUID.randomUUID(), "오전 출근", LocalTime.of(9, 0), 0, false, null
        );
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, TODAY)).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> newService().clockOut(TODAY, new WorkRecordActionRequest(null)))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("cannot precede");
        verify(repository, never()).save(any());
    }

    @Test
    void clockOutRejectsWithoutAPriorClockIn() {
        WorkRecord existing = new WorkRecord(USER_ID, TODAY);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, TODAY)).thenReturn(Optional.of(existing));

        assertThatThrownBy(() -> newService().clockOut(TODAY, new WorkRecordActionRequest(null)))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void clearClockTimesResetsClockFieldsAndOverride() {
        WorkRecord existing = new WorkRecord(USER_ID, WORK_DATE);
        existing.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(9, 10)),
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(18, 0)),
                530, null, null, null,
                UUID.randomUUID(), "오전 출근", LocalTime.of(9, 0), 0, true, null
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(workTimeEntryService.findByWorkRecord(existing.getId())).thenReturn(List.of());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord result = newService().clearClockTimes(WORK_DATE, new WorkRecordActionRequest(null));

        assertThat(result.getClockInAt()).isNull();
        assertThat(result.getClockOutAt()).isNull();
        assertThat(result.getBasicWorkMinutes()).isNull();
        assertThat(result.isOnTimeOverride()).isFalse();
    }

    @Test
    void clearClockTimesBlockedWhileWorkTimeEntriesExist() {
        WorkRecord existing = new WorkRecord(USER_ID, WORK_DATE);
        existing.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(9, 10)),
                null, null, null, null, null, null, null, null, null, false, null
        );
        com.kafka.backend.worktimeentry.WorkTimeEntry entry = mock(com.kafka.backend.worktimeentry.WorkTimeEntry.class);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(workTimeEntryService.findByWorkRecord(existing.getId())).thenReturn(List.of(entry));

        assertThatThrownBy(() -> newService().clearClockTimes(WORK_DATE, new WorkRecordActionRequest(null)))
                .isInstanceOf(InvalidRequestException.class);
    }

    // --- Work-included -> non-work transition guard (post-production iteration 1) ---

    @Test
    void nonWorkingTransitionBlockedWhileWorkTimeEntriesExist() {
        WorkRecord existing = new WorkRecord(USER_ID, WORK_DATE);
        existing.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(9, 10)),
                null, null, null, null, null, null, null, null, null, false, null
        );
        com.kafka.backend.worktimeentry.WorkTimeEntry entry = mock(com.kafka.backend.worktimeentry.WorkTimeEntry.class);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(workTimeEntryService.findByWorkRecord(existing.getId())).thenReturn(List.of(entry));

        WorkRecordRequest nonWorkingRequest = new WorkRecordRequest(
                WorkAttendanceStatus.DAY_OFF, null, null, null, null, null, null, existing.getVersion(), null, null, null
        );

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, nonWorkingRequest))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void nonWorkingTransitionAllowedOnceWorkTimeEntriesAreGone() {
        WorkRecord existing = new WorkRecord(USER_ID, WORK_DATE);
        existing.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(9, 10)),
                null, null, null, null, null, null, null, null, null, false, null
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(workTimeEntryService.findByWorkRecord(existing.getId())).thenReturn(List.of());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecordRequest nonWorkingRequest = new WorkRecordRequest(
                WorkAttendanceStatus.DAY_OFF, null, null, null, null, null, null, existing.getVersion(), null, null, null
        );

        WorkRecord result = newService().upsert(WORK_DATE, nonWorkingRequest);

        assertThat(result.getStatus()).isEqualTo(WorkAttendanceStatus.DAY_OFF);
    }

    @Test
    void workIncludedToWorkIncludedTransitionIsNeverBlockedByExistingEntries() {
        WorkRecord existing = new WorkRecord(USER_ID, WORK_DATE);
        existing.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(9, 10)),
                null, null, null, null, null, null, null, null, null, false, null
        );
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        // HALF_DAY is itself work-included, so switching WORK -> HALF_DAY must
        // never even consult existing work-time entries as a transition guard
        // (workTimeEntryService.findByWorkRecord is intentionally not stubbed
        // here — reaching it for a workday-to-workday change would be a bug).
        WorkRecordRequest halfDayRequest = new WorkRecordRequest(
                WorkAttendanceStatus.HALF_DAY, null, null, null, null, null, null, existing.getVersion(), null, null, null
        );

        WorkRecord result = newService().upsert(WORK_DATE, halfDayRequest);

        assertThat(result.getStatus()).isEqualTo(WorkAttendanceStatus.HALF_DAY);
    }

    // --- Supplemental Work independence from Attendance (this iteration) ---
    // Supplemental Work is allowed under every Attendance status and must
    // never be treated as a blocker for a status transition, unlike
    // WorkTimeEntry above — supplementalWorkEntryService is a plain mock
    // here (never stubbed to return existing rows), so these tests would
    // fail loudly if WorkRecordService ever started consulting it as a
    // transition guard by mistake.

    @Test
    void nonWorkingTransitionIsNeverBlockedBySupplementalWorkEntries() {
        WorkRecord existing = new WorkRecord(USER_ID, WORK_DATE);
        existing.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(9, 10)),
                null, null, null, null, null, null, null, null, null, false, null
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(workTimeEntryService.findByWorkRecord(existing.getId())).thenReturn(List.of());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecordRequest nonWorkingRequest = new WorkRecordRequest(
                WorkAttendanceStatus.PAID_LEAVE, null, null, null, null, null, null, existing.getVersion(), null, null, null
        );

        WorkRecord result = newService().upsert(WORK_DATE, nonWorkingRequest);

        assertThat(result.getStatus()).isEqualTo(WorkAttendanceStatus.PAID_LEAVE);
    }

    @Test
    void supplementalWorkEntriesAreReplacedUnconditionallyRegardlessOfStatus() {
        // Every one of the major Attendance statuses must reach the
        // supplemental replaceAll call — proving Supplemental Work is never
        // gated on isWorkday(), unlike WorkTimeEntry.
        for (WorkAttendanceStatus status : List.of(
                WorkAttendanceStatus.WORK, WorkAttendanceStatus.DAY_OFF, WorkAttendanceStatus.PAID_LEAVE,
                WorkAttendanceStatus.SICK_LEAVE, WorkAttendanceStatus.ABSENT
        )) {
            when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
            when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
            when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

            WorkRecordRequest request = new WorkRecordRequest(
                    status, null, null, null, null, null, null, null, null, null, List.of()
            );

            newService().upsert(WORK_DATE, request);

            verify(supplementalWorkEntryService).replaceAll(any(), org.mockito.ArgumentMatchers.eq(WORK_DATE), org.mockito.ArgumentMatchers.eq(List.of()), any(), any());
            org.mockito.Mockito.clearInvocations(supplementalWorkEntryService, repository);
        }
    }

    // --- Actual work aggregation (Supplemental Work) ---

    @Test
    void actualWorkTotalsRegularAndSupplementalSeparatelyAndNeverFoldsThemTogether() {
        WorkRecord record = new WorkRecord(USER_ID, WORK_DATE);
        record.applyChanges(
                WorkAttendanceStatus.WORK,
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(9, 0)),
                com.kafka.backend.common.AppTimeZone.toStored(WORK_DATE.atTime(18, 0)),
                540, null, null, null,
                null, null, null, null, false, null
        );
        com.kafka.backend.worktimeentry.WorkTimeEntry regularEntry =
                new com.kafka.backend.worktimeentry.WorkTimeEntry(UUID.randomUUID(), USER_ID, record.getId(), UUID.randomUUID(), "정규 업무", 390, null, 0);
        com.kafka.backend.supplementalwork.SupplementalWorkEntry supplementalEntry =
                new com.kafka.backend.supplementalwork.SupplementalWorkEntry(UUID.randomUUID(), USER_ID, record.getId(), UUID.randomUUID(), "보강 업무", 120, null, null, null, 0);

        WorkRecordResponse response = WorkRecordResponse.from(record, List.of(regularEntry), List.of(supplementalEntry));

        assertThat(response.netWorkMinutes()).isEqualTo(390);
        assertThat(response.supplementalWorkMinutes()).isEqualTo(120);
        // Stay/presence duration is derived purely from clock-in/clock-out —
        // Supplemental Work must never leak into it.
        assertThat(response.basicWorkMinutes()).isEqualTo(540);
    }

    @Test
    void supplementalWorkMinutesIsZeroWhenNoSupplementalEntriesExist() {
        WorkRecord record = new WorkRecord(USER_ID, WORK_DATE);

        WorkRecordResponse response = WorkRecordResponse.from(record, List.of(), List.of());

        assertThat(response.supplementalWorkMinutes()).isZero();
        assertThat(response.supplementalWorkEntries()).isEmpty();
    }

    // --- Leave-balance validation delegation (post-production iteration 1) ---

    @Test
    void upsertDelegatesLeaveBalanceValidationToLeaveAllowanceService() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecordRequest paidLeaveRequest = new WorkRecordRequest(
                WorkAttendanceStatus.PAID_LEAVE, null, null, null, null, null, null, null, null, null, null
        );

        newService().upsert(WORK_DATE, paidLeaveRequest);

        verify(leaveAllowanceService).requireSufficientBalance(USER_ID, WORK_DATE, WorkAttendanceStatus.PAID_LEAVE);
    }

    @Test
    void upsertPropagatesAnInsufficientLeaveBalanceRejection() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        org.mockito.Mockito.doThrow(new InvalidRequestException("Not enough remaining leave this month."))
                .when(leaveAllowanceService).requireSufficientBalance(USER_ID, WORK_DATE, WorkAttendanceStatus.HALF_DAY);

        WorkRecordRequest halfDayRequest = new WorkRecordRequest(
                WorkAttendanceStatus.HALF_DAY, null, null, null, null, null, null, null, null, null, null
        );

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, halfDayRequest))
                .isInstanceOf(InvalidRequestException.class);
    }

    // --- Absence correction (결근 정정) ---

    @Test
    void correctsAnAbsenceRecordAndStampsCorrectedAt() {
        WorkRecord absence = WorkRecord.createAbsence(USER_ID, WORK_DATE);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(absence));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.WORK, LocalTime.of(9, 0), null, null, null, "실제로는 출근함", null, null, null, null, null
        );

        WorkRecord corrected = newService().correctAbsence(WORK_DATE, request);

        assertThat(corrected.getStatus()).isEqualTo(WorkAttendanceStatus.WORK);
        assertThat(corrected.getAbsenceCorrectedAt()).isNotNull();
        assertThat(corrected.isAbsenceAutoGenerated()).isTrue();
    }

    @Test
    void rejectsCorrectingARecordThatIsNotCurrentlyAbsent() {
        WorkRecord workingRecord = new WorkRecord(USER_ID, WORK_DATE);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(workingRecord));

        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.WORK, null, null, null, null, null, null, 0, null, null, null
        );

        assertThatThrownBy(() -> newService().correctAbsence(WORK_DATE, request))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void rejectsCorrectingWhenNoRecordExistsAtAll() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());

        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.WORK, null, null, null, null, null, null, 0, null, null, null
        );

        assertThatThrownBy(() -> newService().correctAbsence(WORK_DATE, request))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void repeatedCorrectionOfAnAlreadyCorrectedNonAbsentRecordIsRejectedNotSilentlyReapplied() {
        // Once corrected away from ABSENT, the record is no longer eligible
        // through this endpoint — a further edit is an ordinary upsert.
        WorkRecord alreadyCorrected = new WorkRecord(USER_ID, WORK_DATE);
        alreadyCorrected.applyChanges(
                WorkAttendanceStatus.WORK, null, null, null, null, null, null,
                null, null, null, null, false, java.time.OffsetDateTime.now()
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(alreadyCorrected));

        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.WORK, null, null, null, null, "again", null, 0, null, null, null
        );

        assertThatThrownBy(() -> newService().correctAbsence(WORK_DATE, request))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    void plainUpsertPreservesAnExistingCorrectionTimestamp() {
        java.time.OffsetDateTime correctedAt = java.time.OffsetDateTime.now();
        WorkRecord alreadyCorrected = new WorkRecord(USER_ID, WORK_DATE);
        alreadyCorrected.applyChanges(
                WorkAttendanceStatus.WORK, null, null, null, null, null, "old memo",
                null, null, null, null, false, correctedAt
        );

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(alreadyCorrected));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.WORK, null, null, null, null, "new memo", null, null, null, null, null
        );

        WorkRecord updated = newService().upsert(WORK_DATE, request);

        assertThat(updated.getAbsenceCorrectedAt()).isEqualTo(correctedAt);
        assertThat(updated.getMemo()).isEqualTo("new memo");
    }

    @Test
    void freshRecordCreatedByPlainUpsertHasNoCorrectionTimestamp() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord created = newService().upsert(WORK_DATE, workingRequest(LocalTime.of(9, 0), null, null, null));

        assertThat(created.getAbsenceCorrectedAt()).isNull();
    }

    // --- Explicit ownership / IDOR coverage ---
    // WorkRecord has no id-based lookup at all (only date, always paired
    // with CurrentUserProvider's own user id) — these lock in that every
    // repository call is scoped to the resolved current user, never any
    // other id, across every entry point.

    @Test
    void findIsScopedToTheCurrentUserOnly() {
        UUID otherUserId = UUID.randomUUID();
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());

        newService().find(WORK_DATE);

        verify(repository).findByUserIdAndWorkDate(USER_ID, WORK_DATE);
        verify(repository, never()).findByUserIdAndWorkDate(otherUserId, WORK_DATE);
    }

    @Test
    void upsertNeverPersistsARecordUnderAnotherUsersId() {
        UUID otherUserId = UUID.randomUUID();
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.empty());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        WorkRecord created = newService().upsert(WORK_DATE, workingRequest(LocalTime.of(9, 0), null, null, null));

        assertThat(created.getUserId()).isEqualTo(USER_ID);
        assertThat(created.getUserId()).isNotEqualTo(otherUserId);
        verify(repository, never()).findByUserIdAndWorkDate(otherUserId, WORK_DATE);
    }

    @Test
    void clockActionsNeverOperateOnAnotherUsersRecord() {
        UUID otherUserId = UUID.randomUUID();
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, TODAY)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> newService().clockIn(TODAY, new WorkRecordActionRequest(null)))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(repository, never()).findByUserIdAndWorkDate(otherUserId, TODAY);
    }

    // --- WorkTimeEntry-only optimistic locking (pre-production fix pass) ---
    // WorkTimeEntry rows have no @Version of their own, so a save that only
    // changes entries (every WorkRecord field resent unchanged) would
    // otherwise leave WorkRecord.version exactly as it was under Hibernate's
    // ordinary dirty-checking — silently defeating optimistic locking for a
    // second concurrent WorkTimeEntry-only edit. WorkRecordService now
    // forces a version increment via EntityManager.lock(...,
    // OPTIMISTIC_FORCE_INCREMENT) + flush() on every upsert, regardless of
    // which part of the aggregate actually changed.

    @Test
    void everyUpsertForcesTheAggregateVersionToAdvanceEvenWhenOnlyWorkTimeEntriesChanged() {
        WorkRecord existing = mock(WorkRecord.class);
        when(existing.getVersion()).thenReturn(5);
        when(existing.getStatus()).thenReturn(WorkAttendanceStatus.WORK);
        when(existing.getClockInAt()).thenReturn(null);
        when(existing.getAppliedCriterionId()).thenReturn(null);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        // Every field identical to what the record already had — only a
        // hypothetical work-time-entry change (not modeled by this mock-based
        // test directly, since WorkTimeEntryService is mocked) is the
        // "difference" a real caller would be making.
        WorkRecordRequest request = new WorkRecordRequest(
                WorkAttendanceStatus.WORK, null, null, null, null, null, null, 5, List.of(), null, null
        );

        newService().upsert(WORK_DATE, request);

        verify(entityManager).lock(existing, jakarta.persistence.LockModeType.OPTIMISTIC_FORCE_INCREMENT);
        verify(entityManager).flush();
    }

    @Test
    void staleWorkTimeEntryOnlyUpdateIsStillRejectedByTheExpectedVersionCheck() {
        // Because every upsert now advances the version (previous test),
        // a second client holding the pre-save version number is correctly
        // rejected on its next save — this is the concurrency gap itself
        // closing: before this fix, a WorkTimeEntry-only change never
        // advanced the version, so this exact scenario would NOT have been
        // rejected.
        WorkRecord existing = mock(WorkRecord.class);
        when(existing.getVersion()).thenReturn(5);

        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.findByUserIdAndWorkDate(USER_ID, WORK_DATE)).thenReturn(Optional.of(existing));

        WorkRecordRequest staleRequest = new WorkRecordRequest(
                WorkAttendanceStatus.WORK, null, null, null, null, null, null, 4, List.of(), null, null
        );

        assertThatThrownBy(() -> newService().upsert(WORK_DATE, staleRequest))
                .isInstanceOf(OptimisticLockConflictException.class);
        verify(entityManager, never()).lock(any(), any());
    }
    @Test
    void validatesGlobalActualOnlyAfterBothReplacementListsAreFlushed() {
        when(currentUserProvider.getCurrentUserId()).thenReturn(USER_ID);
        when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
        org.mockito.Mockito.doThrow(new InvalidRequestException("Life overlap"))
                .when(overlapChecker).assertDayHasNoNewConflict(org.mockito.ArgumentMatchers.eq(USER_ID), org.mockito.ArgumentMatchers.eq(WORK_DATE), org.mockito.ArgumentMatchers.anyList());
        assertThatThrownBy(() -> newService().upsert(WORK_DATE, workingRequest(LocalTime.of(9, 0), null, null, null)))
                .isInstanceOf(InvalidRequestException.class).hasMessage("Life overlap");
        var order = org.mockito.Mockito.inOrder(workTimeEntryService, supplementalWorkEntryService, entityManager, overlapChecker);
        order.verify(workTimeEntryService).replaceAll(any(), any());
        order.verify(supplementalWorkEntryService).replaceAll(any(), any(), any(), any(), org.mockito.ArgumentMatchers.isNull());
        order.verify(entityManager).flush();
        order.verify(overlapChecker).assertDayHasNoNewConflict(org.mockito.ArgumentMatchers.eq(USER_ID), org.mockito.ArgumentMatchers.eq(WORK_DATE), org.mockito.ArgumentMatchers.anyList());
    }
}
