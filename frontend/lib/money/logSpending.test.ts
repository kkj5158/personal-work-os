import assert from "node:assert/strict";
import { test } from "node:test";
import { MoneyCache } from "./cache";
import {
  nextSeoulMidnight, spendingDates, spendingToday, spendingTotal, spendingDelta, spendingShare,
  type SpendingDay,
} from "./logSpending";

function day(date: string, amount: number): SpendingDay {
  return { date, coverage: "AVAILABLE", unresolvedCount: 0,
    categories: amount === 0 ? [] : [{ categoryId: "food", amount, count: 1 }] };
}

test("Tuesday totals, elapsed comparison, and earlier selection use the KST week", () => {
  const today = spendingToday(Date.parse("2026-12-21T15:00:00Z"));
  const dates = spendingDates(today, today);
  const amounts = [26800, 35600, 13000, 0, 28400, 42500, 18000, 31600, 18400];
  const rows = new Map([...dates.previous, ...dates.elapsed].map((date, i) => [date, day(date, amounts[i])]));
  const selected = spendingTotal([today], rows);
  const current = spendingTotal(dates.elapsed, rows);
  const matching = spendingTotal(dates.matching, rows);
  assert.equal(selected.amount, 18_400);
  assert.equal(current.amount, 50_000);
  assert.equal(spendingTotal(dates.previous, rows).amount, 164_300);
  assert.equal(matching.amount, 62_400);
  assert.equal(spendingDelta(current, matching), -12_400);
  assert.equal(spendingDelta(selected, spendingTotal(["2026-12-21"], rows)), -13_200);
  assert.equal(current.amount! / dates.elapsed.length, 25_000);
  assert.deepEqual(spendingDates("2026-12-21", today).elapsed, dates.elapsed);
  assert.equal(spendingDates("2026-12-19", today).matching.length, 7);
  assert.equal(spendingTotal(["2026-12-17"], rows).amount, 0);
  assert.equal(spendingTotal(["2026-12-23"], rows).amount, null);
  assert.equal(spendingTotal(["2026-12-13"], rows).amount, null);
});

test("midnight and week boundaries are independent of the browser timezone", () => {
  const before = Date.parse("2026-12-31T14:59:59.999Z");
  assert.equal(spendingToday(before), "2026-12-31");
  assert.equal(nextSeoulMidnight(before), before + 1);
  assert.equal(spendingToday(before + 1), "2027-01-01");
  const friday = spendingDates("2027-01-01", "2027-01-01");
  assert.equal(friday.current[0], "2026-12-28");
  assert.equal(friday.elapsed.length, 5);
  const monday = spendingDates("2027-01-04", "2027-01-04");
  assert.deepEqual(monday.elapsed, ["2027-01-04"]);
  assert.deepEqual(monday.matching, ["2026-12-28"]);
});

test("partial data cannot produce a comparison or a share, and refunds stay signed", () => {
  const refund = "2026-12-21";
  const zero = "2026-12-22";
  const rows = new Map([[refund, day(refund, -12_000)], [zero, day(zero, 0)]]);
  const complete = spendingTotal([refund, zero], rows);
  const partial = spendingTotal([refund, "2026-12-20"], rows);
  assert.equal(complete.amount, -12_000);
  assert.equal(complete.complete, true);
  assert.equal(partial.complete, false);
  assert.equal(partial.amount, -12_000);
  assert.equal(spendingDelta(complete, partial), null);
  assert.equal(spendingShare(-12_000, complete.amount, true), null);
  assert.equal(spendingShare(-2_000, 10_000, true), -0.2);
  assert.equal(spendingShare(2_000, 10_000, false), null);
});

test("an invalidated range cannot overwrite fresh results when responses arrive out of order", async () => {
  const finish: Array<(value: number) => void> = [];
  const cache = new MoneyCache(() => new Promise<number>(resolve => finish.push(resolve)));
  cache.setScope("fixture");
  const range = "/v4/consumption-days?from=2026-12-14&to=2026-12-22";
  const old = cache.load(range);
  cache.mutate("transaction");
  const fresh = cache.load(range);
  await Promise.resolve();
  finish[1](50_000);
  await fresh;
  finish[0](31_600);
  await old;
  assert.equal(cache.snapshot(range).data, 50_000);
});
