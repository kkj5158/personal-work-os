import assert from "node:assert/strict";
import { test } from "node:test";
import type { RecordHeader } from "./learning";
import { addDays, kstDate } from "./model";
import { moveStudyDate, studyDuration, studyRanges, studyRecords, topicRanking, validHistoryDate, weeklyProgress } from "./studyLog";

const today = kstDate(new Date("2026-12-22T15:00:00Z"));
const allocations = [55, 40, 65, 0, 95, 85, 60, 110, 0, 85].map((minutes, i) => ({
  date: addDays("2026-12-14", i), effectiveSeconds: minutes * 60,
}));

test("study cards and same-weekday comparison use separate half-open ranges", () => {
  assert.equal(today, "2026-12-23");
  const { day, week, previous, difference, days } = weeklyProgress(allocations, today, today);
  assert.deepEqual([day, week, previous, difference], [85, 195, 400, 35].map(value => value * 60));
  assert.deepEqual(days.map(d => d.state), ["done", "missed", "done", "future", "future", "future", "future"]);
  const tuesday = weeklyProgress(allocations, "2026-12-22", today);
  assert.deepEqual([tuesday.day, tuesday.week, tuesday.difference], [0, 6600, 900]);
  assert.deepEqual(tuesday.days, days);
  assert.deepEqual(studyRanges(today, today).stats, { from: "2026-12-14", to: "2026-12-24" });
  assert.equal(moveStudyDate(today, -7, today), "2026-12-16");
  assert.equal(moveStudyDate("2026-12-20", 7, today), today);
  assert.equal(weeklyProgress([], today, today).days[2].state, "open");
});

test("year boundary and individual seconds stay visible on both calendar days", () => {
  const split = [{ date: "2026-12-31", effectiveSeconds: 30 }, { date: "2027-01-01", effectiveSeconds: 30 }];
  const value = weeklyProgress(split, "2027-01-01", "2027-01-05");
  assert.equal(value.day, 30);
  assert.equal(value.week, 60);
  assert.equal(studyDuration(value.day), "30초");
  assert.equal(studyDuration(value.week), "1분");
  assert.equal(studyDuration(0), "0분");
  assert.equal(value.days[3].state, "done");
  assert.equal(value.days[4].state, "done");
  assert.equal(studyRanges("2027-01-03", "2027-01-05").week.from, "2026-12-28");
  assert.equal(studyRanges("2027-01-04", "2027-01-05").week.from, "2027-01-04");
  assert.equal(validHistoryDate("2026-02-29"), false);
  assert.equal(validHistoryDate("2024-02-29"), true);
});

function row(sessionId: string, topics: string[], day: number, sliceSeconds = 30): RecordHeader {
  const effectiveStart = `2026-12-${day}T00:00:00Z`;
  return {
    sessionId, topics, sliceSeconds, effectiveStart, startedAt: effectiveStart, effectiveEnd: null, endedAt: null,
    title: sessionId, status: "COMPLETED", source: "MANUAL", revision: 1, deleted: false, provenance: "MANUAL",
  };
}

test("topic ranking uses positive, unique sessions across all result pages", async () => {
  const a = row("one", [" A ", "a", "", " Alpha   BETA "], 21);
  const b = row("two", ["B"], 21);
  const c = row("three", ["a", "B", "C", "D"], 23);
  const d = row("four", ["A", " C "], 23);
  const calls: string[] = [];
  const port = { async page(from: string, to: string, deleted: boolean, cursor?: string, topics?: boolean) {
    assert.deepEqual([from, to, deleted, topics], ["2026-12-21", "2026-12-24", false, true]);
    calls.push(cursor ?? "");
    return cursor ? { items: [b, a, row("zero", ["zero", "B"], 23, 0), row("untagged", [], 23)] } :
      { items: [c, d, a], nextCursor: "next" };
  } };
  const items = await studyRecords(port, { from: "2026-12-21", to: "2026-12-24" }, true, () => true);
  assert.deepEqual(calls, ["", "next"]);
  assert.equal(items.length, 6);
  assert.deepEqual(topicRanking(items).map(topic => [topic.name, topic.records.length]), [["a", 3], ["b", 2], ["c", 2]]);
  assert.deepEqual(topicRanking([a, c]).map(topic => topic.name), ["a", "b", "c"]);
  assert.equal(topicRanking([a])[1].name, "alpha beta");
  assert.deepEqual(topicRanking([row("old", ["b", "c"], 21), row("new", ["z"], 23)]).map(topic => topic.name), ["z", "b", "c"]);
});

test("invalidated study record requests stop paginating", async () => {
  let active = true;
  let calls = 0;
  const result = await studyRecords({ async page() {
    calls++;
    active = false;
    return { items: [row("stale", ["A"], 21)], nextCursor: "next" };
  } }, { from: "2026-12-21", to: "2026-12-24" }, true, () => active);
  assert.equal(calls, 1);
  assert.deepEqual(result, []);
});
