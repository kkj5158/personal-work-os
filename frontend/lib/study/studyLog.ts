import type { Allocation, LearningPort, RecordHeader } from "./learning";
import { addDays } from "./model";

export const FIRST_LOG_DATE = "1900-01-01";
export const WEEKDAYS = ["월", "화", "수", "목", "금", "토", "일"];
export type StudyRange = { from: string; to: string };

export function validHistoryDate(date: string | null): date is string {
  if (!date || !/^\d{4}-\d{2}-\d{2}$/.test(date) || date < FIRST_LOG_DATE) return false;
  const timestamp = Date.parse(date + "T00:00:00Z");
  return Number.isFinite(timestamp) && new Date(timestamp).toISOString().startsWith(date + "T");
}

export const moveStudyDate = (date: string, days: number, today: string) =>
  [FIRST_LOG_DATE, addDays(date, days), today].sort()[1];

export function studyRanges(selected: string, today: string) {
  const weekday = (new Date(selected + "T00:00:00Z").getUTCDay() + 6) % 7;
  const monday = addDays(selected, -weekday);
  const lastMonday = addDays(monday, -7);
  const tomorrow = addDays(selected, 1);
  const weekEnd = addDays(monday, 7);
  const tomorrowKst = addDays(today, 1);

  return {
    day: { from: selected, to: tomorrow },
    week: { from: monday, to: tomorrow },
    previous: { from: lastMonday, to: monday },
    comparison: { from: lastMonday, to: addDays(tomorrow, -7) },
    stats: { from: lastMonday, to: weekEnd < tomorrowKst ? weekEnd : tomorrowKst },
  };
}

export function weeklyProgress(daily: Allocation[], selected: string, today: string) {
  const ranges = studyRanges(selected, today);
  const byDate = new Map(daily.map(row => [row.date, row.effectiveSeconds]));
  const days = WEEKDAYS.map((weekday, index) => {
    const date = addDays(ranges.week.from, index);
    const seconds = byDate.get(date) ?? 0;
    const previousSeconds = byDate.get(addDays(date, -7)) ?? 0;
    const state: "future" | "done" | "open" | "missed" =
      date > today ? "future" : seconds > 0 ? "done" : date === today ? "open" : "missed";
    return { date, weekday, seconds, previousSeconds, state };
  });
  const sum = ({ from, to }: StudyRange) => daily.reduce((total, row) =>
    row.date >= from && row.date < to ? total + row.effectiveSeconds : total, 0);
  const week = sum(ranges.week);
  return {
    days, max: Math.max(1, ...days.flatMap(day => [day.seconds, day.previousSeconds])),
    day: sum(ranges.day), week, previous: sum(ranges.previous), difference: week - sum(ranges.comparison),
  };
}

export function studyDuration(seconds: number) {
  if (seconds > 0 && seconds < 60) return seconds + "초";
  const minutes = Math.floor(seconds / 60);
  const hours = Math.floor(minutes / 60);
  return hours ? (minutes % 60 ? `${hours}시간 ${minutes % 60}분` : `${hours}시간`) : minutes + "분";
}

export function topicRanking(rows: RecordHeader[]) {
  const topics = new Map<string, { name: string; recent: number; records: RecordHeader[] }>();
  const counted = new Set<string>();
  for (const row of rows) {
    if (row.sliceSeconds <= 0 || counted.has(row.sessionId)) continue;
    counted.add(row.sessionId);
    const names = new Set(row.topics?.map(name =>
      name.trim().replace(/\s+/g, " ").replace(/[A-Z]/g, letter => letter.toLowerCase())));
    for (const name of names) {
      if (!name) continue;
      const time = Date.parse(row.effectiveStart);
      const topic = topics.get(name) ?? { name, recent: time, records: [] };
      topic.records.push(row);
      topic.recent = Math.max(topic.recent, time);
      topics.set(name, topic);
    }
  }
  return [...topics.values()].sort((a, b) =>
    b.records.length - a.records.length || b.recent - a.recent || a.name.localeCompare(b.name, "ko")
  ).slice(0, 3);
}

export async function studyRecords(port: Pick<LearningPort, "page">, range: StudyRange, includeTopics: boolean, active: () => boolean) {
  const rows = new Map<string, RecordHeader>();
  const cursors = new Set<string>();
  let cursor = "";
  do {
    const page = await port.page(range.from, range.to, false, cursor, includeTopics);
    if (!active()) return [];
    for (const row of page.items) {
      if (!rows.has(row.sessionId)) rows.set(row.sessionId, row);
    }
    cursor = page.nextCursor ?? "";
    if (cursor && cursors.has(cursor)) throw new Error("학습 기록 페이지가 반복되었습니다.");
    cursors.add(cursor);
  } while (cursor);
  return [...rows.values()];
}
