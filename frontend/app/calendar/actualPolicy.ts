export function calendarToday(now = new Date()): string {
  return new Intl.DateTimeFormat("en-CA", { timeZone: "Asia/Seoul", year: "numeric", month: "2-digit", day: "2-digit" }).format(now);
}
/** Date objects in the grid represent calendar dates in the browser, while the
 * source instant is always interpreted in Seoul. */
export const calendarTodayDate = (now = new Date()) => new Date(`${calendarToday(now)}T00:00:00`);
export function calendarNowMinute(now:Date):number {
  const parts=new Intl.DateTimeFormat("en-GB",{timeZone:"Asia/Seoul",hour:"2-digit",minute:"2-digit",hourCycle:"h23"}).formatToParts(now);
  return Number(parts.find(p=>p.type === "hour")!.value)*60+Number(parts.find(p=>p.type === "minute")!.value);
}

/** Calendar timestamps are local Asia/Seoul; untimed records use the local date. */
export function elapsedActual(block: { date: string; endAt?: string }, now: Date): boolean {
  return block.endAt
    ? Date.parse(`${block.endAt}+09:00`) <= now.getTime()
    : block.date <= calendarToday(now);
}
