package com.kafka.backend.workrecord;

import com.kafka.backend.calendar.ActualSourceType;
import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.supplementalwork.SupplementalWorkEntryRepository;
import com.kafka.backend.worktimeentry.WorkTimeEntryRepository;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

@Service
public class WorkRecordActuals {
    private final CurrentUserProvider userProvider;
    private final WorkTimeEntryRepository regular;
    private final SupplementalWorkEntryRepository supplemental;

    public WorkRecordActuals(
            CurrentUserProvider userProvider,
            WorkTimeEntryRepository regular,
            SupplementalWorkEntryRepository supplemental
    ) {
        this.userProvider = userProvider;
        this.regular = regular;
        this.supplemental = supplemental;
    }

    public record Actual(UUID id, ActualSourceType sourceType, String item, int minutes) {}

    /** Calendar-owned WORK entries have a date and no attendance record FK. */
    Map<LocalDate, List<Actual>> completedStandalone(LocalDate from, LocalDate to, OffsetDateTime now) {
        UUID owner = userProvider.getCurrentUserId();
        Map<LocalDate, List<Actual>> results = new TreeMap<>();
        if (from.isAfter(now.toLocalDate())) return results;

        Set<UUID> regularIds = new HashSet<>();
        for (var entry : regular.findByUserIdAndCalendarDateBetweenOrderByCalendarDateAscStartAtAsc(owner, from, to)) {
            LocalDate date = entry.getCalendarDate();
            if (entry.getWorkRecordId() == null && completed(date, entry.getEndAt(), now)
                    && entry.getMinutes() > 0 && regularIds.add(entry.getId())) {
                results.computeIfAbsent(date, ignored -> new ArrayList<>()).add(
                        new Actual(entry.getId(), ActualSourceType.WORK_TIME_ENTRY, entry.getItem(), entry.getMinutes()));
            }
        }

        Set<UUID> supplementalIds = new HashSet<>();
        for (var entry : supplemental.findByUserIdAndCalendarDateBetweenOrderByCalendarDateAscStartAtAsc(owner, from, to)) {
            LocalDate date = entry.getCalendarDate();
            if (entry.getWorkRecordId() == null && completed(date, entry.getEndAt(), now)
                    && entry.getTotalMinutes() > 0 && supplementalIds.add(entry.getId())) {
                results.computeIfAbsent(date, ignored -> new ArrayList<>()).add(
                        new Actual(entry.getId(), ActualSourceType.SUPPLEMENTAL_WORK_ENTRY, entry.getItem(), entry.getTotalMinutes()));
            }
        }
        return results;
    }

    static boolean completed(LocalDate date, OffsetDateTime end, OffsetDateTime now) {
        return date != null && !date.isAfter(now.toLocalDate()) && (end == null || !end.isAfter(now));
    }
}
