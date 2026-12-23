package com.kafka.backend.worktimeentry;

import com.kafka.backend.common.AppTimeZone;

import java.time.LocalTime;
import java.util.UUID;

public record WorkTimeEntryResponse(
        UUID id,
        UUID categoryId,
        String item,
        Integer minutes,
        String memo,
        Integer position,
        LocalTime startTime,
        LocalTime endTime,
        UUID phaseId,
        boolean actualPending
) {
    public static WorkTimeEntryResponse from(WorkTimeEntry entry) {
        return from(entry, entry.getEndAt() != null && entry.getEndAt().isAfter(java.time.OffsetDateTime.now()));
    }

    public static WorkTimeEntryResponse from(WorkTimeEntry entry, boolean actualPending) {
        return new WorkTimeEntryResponse(
                entry.getId(),
                entry.getCategoryId(),
                entry.getItem(),
                entry.getMinutes(),
                entry.getMemo(),
                entry.getPosition(),
                entry.getStartAt() == null ? null : AppTimeZone.toDisplay(entry.getStartAt()).toLocalTime(),
                entry.getEndAt() == null ? null : AppTimeZone.toDisplay(entry.getEndAt()).toLocalTime(),
                entry.getPhaseId(), actualPending
        );
    }
}
