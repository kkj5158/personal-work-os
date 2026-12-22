import { addDays, parseLocalDateTime, startOfWeek, toDateKey } from "@/lib/date";
import { validLocalDate } from "@/lib/localDateBridge";
import { getActualWorkMinutes } from "../selectors";
import type { WorkLogRecord } from "../mockData";

export function normalizeWorkJournalDate(value: string | null, today: string): string {
  return validLocalDate(value) && value <= today ? value : today;
}

export function workJournalWeek(date: string) {
  const monday = startOfWeek(parseLocalDateTime(date));
  const current = Array.from({ length: 7 }, (_, index) => toDateKey(addDays(monday, index)));
  const previous = Array.from({ length: 7 }, (_, index) => toDateKey(addDays(monday, index - 7)));
  return { current, previous };
}

export function workJournalTotals(
  selected: string,
  current: string[],
  previous: string[],
  records: Map<string, WorkLogRecord> | undefined,
  preceding: Map<string, WorkLogRecord> | undefined,
) {
  const dayCount = current.indexOf(selected) + 1;
  const day = records?.get(selected);
  function sum(keys: string[], source: Map<string, WorkLogRecord> | undefined) {
    if (!source) return null;
    const found = keys.flatMap(key => source.get(key) ?? []);
    return found.length ? found.reduce((total, row) => total + getActualWorkMinutes(row), 0) : null;
  }
  const cumulative = sum(current.slice(0, dayCount), records);
  const comparable = sum(previous.slice(0, dayCount), preceding);
  return {
    day: day ? getActualWorkMinutes(day) : null,
    cumulative,
    previous: sum(previous, preceding),
    comparable,
    delta: cumulative !== null && comparable !== null ? cumulative - comparable : null,
  };
}
