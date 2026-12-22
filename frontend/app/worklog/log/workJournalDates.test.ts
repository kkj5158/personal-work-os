import assert from "node:assert/strict";
import test from "node:test";
import { parseLocalDateTime, toDateKey } from "@/lib/date";
import { seoulToday } from "@/lib/seoulDate";
import { EMPTY_TABS, restoreTabs, tabTarget, visitTab } from "@/lib/globalTabs";
import { formatHoursMinutes } from "../format";
import { buildDraftRecord } from "../mapping";
import type { WorkLogRecord } from "../mockData";
import { computeStayMinutes, getActualWorkMinutes } from "../selectors";
import { canChangeTodayClock, isStillToday } from "../workRecordActions";
import { normalizeWorkJournalDate, workJournalTotals, workJournalWeek } from "./workJournalDates";

const today = "2026-12-23";
const day = (date: string, regular: number, supplemental = 0, status: WorkLogRecord["status"] = "근무"): WorkLogRecord => ({
  ...buildDraftRecord(parseLocalDateTime(date)), id: date, version: 0, status,
  workTimeEntries: regular ? [{ id: "regular", categoryId: "category", item: "정규 업무", minutes: regular }] : [],
  supplementalWorkEntries: supplemental ? [{ id: "supplemental", categoryId: "category", item: "보강 업무",
    totalMinutes: supplemental, startTime: null, endTime: null }] : [],
});

test("work journal shares worked minutes, partial week and same weekday comparison", () => {
  const { current, previous } = workJournalWeek(today);
  const records = new Map(current.slice(0, 3).map((date, index) => [
    date, day(date, [465, 450, 360][index], index === 2 ? 30 : 0),
  ]));
  const prior = new Map(previous.map((date, index) => [
    date, day(date, [450, 375, 405, 435, 465, 0, 0][index], index === 5 ? 150 : 0, index >= 5 ? "휴일" : "근무"),
  ]));
  assert.deepEqual(workJournalTotals(today, current, previous, records, prior), {
    day: 390, cumulative: 1305, previous: 2280, comparable: 1230, delta: 75,
  });
  assert.equal(getActualWorkMinutes(records.get(today)!), 390);
  assert.equal(computeStayMinutes("09:00", "16:40"), 460);
  assert.equal(computeStayMinutes("19:30", "02:00"), 390);
  assert.equal(computeStayMinutes("09:00", null), null);
  assert.deepEqual(workJournalTotals("2026-12-22", current, previous, records, prior), {
    day: 450, cumulative: 915, previous: 2280, comparable: 825, delta: 90,
  });
  records.set(today, day(today, 360, 60));
  assert.deepEqual(workJournalTotals(today, current, previous, records, prior), {
    day: 420, cumulative: 1335, previous: 2280, comparable: 1230, delta: 105,
  });
  assert.equal(formatHoursMinutes(2280), "38:00");
  assert.equal(formatHoursMinutes(6059), "100:59");
  assert.equal(workJournalTotals(today, current, previous, records, undefined).delta, null);
  assert.equal(workJournalTotals(today, current, previous, new Map(), prior).day, null);
  assert.equal(workJournalTotals(previous[6], previous, current, prior, records).day, 0);
});

test("standalone original IDs contribute once, pending times and stay do not count", () => {
  const record = day(today, 269, 60);
  record.calendarActuals = [
    { id: "regular", sourceType: "WORK_TIME_ENTRY", item: "정규 업무", minutes: 269 },
    { id: "same-label", sourceType: "WORK_TIME_ENTRY", item: "정규 업무", minutes: 269 },
  ];
  assert.equal(getActualWorkMinutes(record), 598);
  record.workTimeEntries[0].actualPending = true;
  assert.equal(getActualWorkMinutes(record), 329);
  assert.equal(getActualWorkMinutes({ ...record, status: "휴일" }), 60);
  assert.equal(getActualWorkMinutes({ ...day(today, 0), clockIn: "09:00", clockOut: "16:40", basicWorkMinutes: 460 }), 0);
});

test("Seoul rollover, invalid dates, ISO week boundary and stable tab identity", t => {
  let now = Date.parse("2026-12-23T14:59:59Z");
  t.mock.method(Date, "now", () => now);
  assert.equal(toDateKey(seoulToday()), today);
  assert.equal(normalizeWorkJournalDate("2026-02-30", today), today);
  assert.equal(normalizeWorkJournalDate("2026-12-24", today), today);
  assert.equal(normalizeWorkJournalDate("2024-02-29", today), "2024-02-29");
  assert.equal(workJournalWeek("2027-01-01").current[0], "2026-12-28");
  const first = visitTab(EMPTY_TABS, "/worklog/log?date=2026-12-22", true);
  const next = visitTab(first, "/worklog/log?date=2026-12-23", true);
  assert.equal(next.tabs.length, 1);
  assert.equal(next.activeTabId, first.activeTabId);
  assert.deepEqual(restoreTabs(JSON.stringify(next)), next);
  assert.equal(next.tabs[0].title, "근무 LOG");
  assert.equal(tabTarget("/worklog/log?date=2026-12-25")?.route, "/worklog/log?date=2026-12-23");
  assert.equal(isStillToday(day(today, 0)), true);
  now = Date.parse("2026-12-23T15:00:00Z");
  assert.equal(toDateKey(seoulToday()), "2026-12-24");
  assert.equal(isStillToday(day(today, 0)), false);
});

test("clock actions require an active saved criterion only for clock-in", () => {
  const record = day(today, 0);
  const criterion = { id: "criterion", name: "기본", startTime: "09:00", graceMinutes: 0, active: true, isDefault: true, memo: null };
  record.appliedStartTime = { criterionId: criterion.id, criterionName: criterion.name, startTime: criterion.startTime, graceMinutes: 0 };
  assert.equal(canChangeTodayClock(record, "in", []), false);
  assert.equal(canChangeTodayClock(record, "in", [criterion]), true);
  assert.equal(canChangeTodayClock({ ...record, status: "휴일" }, "in", [criterion]), false);
  assert.equal(canChangeTodayClock({ ...record, status: "반차" }, "in", [criterion]), true);
  const working = { ...record, clockIn: "09:00" };
  assert.equal(canChangeTodayClock(working, "out", []), true);
  assert.equal(canChangeTodayClock(working, "cancel", []), true);
  assert.equal(canChangeTodayClock({ ...working, workTimeEntries: day(today, 269).workTimeEntries }, "cancel", []), false);
  assert.equal(canChangeTodayClock({ ...working, clockOut: "16:40" }, "cancel", []), false);
});
