import { clearClockTimes, clockIn, clockOut, correctAbsence, upsertWorkRecord } from "@/lib/api/workRecords";
import { toDateKey } from "@/lib/date";
import { seoulToday } from "@/lib/seoulDate";
import { isWorkdayStatus } from "./attendance";
import { isDraftRecord, mapWorkRecordFromDto, mapWorkRecordToInput, toApiDateKey } from "./mapping";
import type { WorkLogRecord } from "./mockData";
import { isActiveCriterionSnapshot, type StartTimeCriterion } from "./startTimeCriterion";
import type { RecordSavePatch } from "./WorkLogRecordDetailModal";

const endpoints = { in: clockIn, out: clockOut, cancel: clearClockTimes };

export type ClockAction = keyof typeof endpoints;

export function canChangeTodayClock(
  record: WorkLogRecord | null,
  action: ClockAction,
  criteria: StartTimeCriterion[],
): boolean {
  if (!record || isDraftRecord(record) || !isWorkdayStatus(record.status)) return false;
  if (action === "in") return !record.clockIn && !record.clockOut && isActiveCriterionSnapshot(record.appliedStartTime, criteria);
  return !!record.clockIn && !record.clockOut && (action !== "cancel" || record.workTimeEntries.length === 0);
}

export function isStillToday(record: WorkLogRecord): boolean {
  return toApiDateKey(record.date) === toDateKey(seoulToday());
}

export async function saveClockAction(record: WorkLogRecord, action: ClockAction): Promise<WorkLogRecord> {
  const dto = await endpoints[action](toApiDateKey(record.date), { expectedVersion: record.version });
  return mapWorkRecordFromDto(dto, record.date);
}

export async function saveWorkRecord(baseline: WorkLogRecord, patch: RecordSavePatch): Promise<WorkLogRecord> {
  const input = mapWorkRecordToInput({ ...patch, location: baseline.location, version: baseline.version });
  const save = baseline.status === "결근" && !isDraftRecord(baseline) ? correctAbsence : upsertWorkRecord;
  const dto = await save(toApiDateKey(baseline.date), input);
  return mapWorkRecordFromDto(dto, baseline.date);
}
