package com.kafka.backend.workrecord;

import com.kafka.backend.calendar.ActualSourceType;
import com.kafka.backend.supplementalwork.SupplementalWorkEntry;
import com.kafka.backend.supplementalwork.SupplementalWorkEntryRepository;
import com.kafka.backend.worktimeentry.WorkTimeEntry;
import com.kafka.backend.worktimeentry.WorkTimeEntryRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkRecordActualsTest {
    @Test
    void countsOwnedSourceOncePerTypeAndIncludesTimedWorkAtItsEnd() {
        var owner = UUID.randomUUID();
        var source = UUID.randomUUID();
        var now = OffsetDateTime.parse("2026-12-23T16:40:00+09:00");
        var date = now.toLocalDate();
        var tomorrow = date.plusDays(1);
        var regular = mock(WorkTimeEntryRepository.class);
        var supplemental = mock(SupplementalWorkEntryRepository.class);
        var service = new WorkRecordActuals(() -> owner, regular, supplemental);

        var duration = regular(owner, source, date, 269);
        var sameTitle = regular(owner, UUID.randomUUID(), date, 40);
        var running = regular(owner, UUID.randomUUID(), date, 0);
        running.schedule(now.minusMinutes(30), now.plusMinutes(5));
        var future = regular(owner, UUID.randomUUID(), tomorrow, 90);
        var linked = regular(owner, UUID.randomUUID(), date, 90);
        linked.moveToWorkRecord(UUID.randomUUID());
        var extra = mock(SupplementalWorkEntry.class);
        when(extra.getId()).thenReturn(source);
        when(extra.getCalendarDate()).thenReturn(date);
        when(extra.getItem()).thenReturn("합성 업무");
        when(extra.getTotalMinutes()).thenReturn(60);
        when(regular.findByUserIdAndCalendarDateBetweenOrderByCalendarDateAscStartAtAsc(owner, date, tomorrow))
                .thenReturn(List.of(duration, duration, sameTitle, linked, running, future));
        when(supplemental.findByUserIdAndCalendarDateBetweenOrderByCalendarDateAscStartAtAsc(owner, date, tomorrow))
                .thenReturn(List.of(extra));

        assertThat(service.completedStandalone(date, tomorrow, now)).containsOnlyKeys(date);
        var completed = service.completedStandalone(date, tomorrow, now).get(date);
        assertThat(completed).extracting(WorkRecordActuals.Actual::minutes).containsExactly(269, 40, 60);
        assertThat(completed).filteredOn(entry -> entry.id().equals(source)).extracting(WorkRecordActuals.Actual::sourceType)
                .containsExactly(ActualSourceType.WORK_TIME_ENTRY, ActualSourceType.SUPPLEMENTAL_WORK_ENTRY);
        assertThat(service.completedStandalone(date, tomorrow, now.plusMinutes(5)).get(date))
                .extracting(WorkRecordActuals.Actual::minutes).containsExactly(269, 40, 35, 60);
    }

    private WorkTimeEntry regular(UUID owner, UUID id, LocalDate date, int minutes) {
        var entry = new WorkTimeEntry(id, owner, null, UUID.randomUUID(), "합성 업무", minutes, null, 0);
        entry.moveToCalendarDate(date);
        return entry;
    }
}
