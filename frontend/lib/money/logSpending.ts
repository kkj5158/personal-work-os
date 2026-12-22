import { presetPeriod } from "./period";

export type SpendingCategory = { categoryId: string | null; amount: number; count: number };
export type SpendingDay = {
  date: string;
  coverage: "AVAILABLE" | "PARTIAL" | "UNKNOWN";
  unresolvedCount: number;
  categories: SpendingCategory[];
};
export type SpendingRange = { currency: "KRW"; days: SpendingDay[] };

const dayMs = 86_400_000;
const seoulOffset = 9 * 3_600_000;

export function spendingToday(now = Date.now()) {
  return new Date(now + seoulOffset).toISOString().slice(0, 10);
}

export function nextSeoulMidnight(now: number) {
  return (Math.floor((now + seoulOffset) / dayMs) + 1) * dayMs - seoulOffset;
}

export function shiftSpendingDay(date: string, days: number) {
  return new Date(Date.parse(date) + days * dayMs).toISOString().slice(0, 10);
}

export function spendingDateValid(date: string) {
  return /^\d{4}-\d{2}-\d{2}$/.test(date) && date >= "0002-01-01" &&
    Number.isFinite(Date.parse(date)) && shiftSpendingDay(date, 0) === date;
}

export function spendingDates(date: string, today: string) {
  const week = presetPeriod("week", date);
  const end = week.to < today ? week.to : today;
  const current = Array.from({ length: 7 }, (_, i) => shiftSpendingDay(week.from, i));
  const previous = current.map(day => shiftSpendingDay(day, -7));
  const elapsed = current.filter(day => day <= end);
  return { current, previous, elapsed, matching: previous.slice(0, elapsed.length), end };
}

export function spendingTotal(dates: string[], days: Map<string, SpendingDay>) {
  let amount = 0;
  let resolved = 0;
  let complete = true;
  let unresolvedCount = 0;
  const categories = new Map<string | null, SpendingCategory>();
  for (const date of dates) {
    const day = days.get(date);
    complete &&= day?.coverage === "AVAILABLE";
    if (!day || day.coverage === "UNKNOWN") continue;
    unresolvedCount += day.unresolvedCount;
    if (day.coverage === "AVAILABLE" || day.categories.length) resolved++;
    for (const entry of day.categories) {
      amount += entry.amount;
      const existing = categories.get(entry.categoryId);
      categories.set(entry.categoryId, existing
        ? { ...existing, amount: existing.amount + entry.amount, count: existing.count + entry.count }
        : entry);
    }
  }
  return {
    amount: resolved ? amount : null,
    complete,
    unresolvedCount,
    categories: [...categories.values()].sort((a, b) => b.amount - a.amount),
  };
}

export function spendingDelta(
  current: ReturnType<typeof spendingTotal>,
  previous: ReturnType<typeof spendingTotal>,
) {
  return current.complete && previous.complete && current.amount !== null && previous.amount !== null
    ? current.amount - previous.amount : null;
}

export function spendingShare(amount: number, total: number | null, complete: boolean) {
  return complete && total !== null && total > 0 ? amount / total : null;
}
