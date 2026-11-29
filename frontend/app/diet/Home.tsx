"use client";

import { useState } from "react";
import Link from "next/link";
import type { DietStore, DailyRecord } from "@/lib/diet/types";
import { addDays, daysBetween, display, monthEnd, monthStart, today, weekStart } from "@/lib/diet/model";
import DietPresentation from "./DietPresentation";
import WeightBoard from "./WeightBoard";

const weekdays = ["월", "화", "수", "목", "금", "토", "일"];
const signed = (value: number) => (value > 0 ? "+" : "") + display(value);

function WeightCalendar({ days }: { days: DailyRecord[] }) {
  const [month, setMonth] = useState(() => monthStart(today()));
  const first = weekStart(month);
  const last = addDays(weekStart(monthEnd(month)), 6);
  const readings = new Map(days.map(day => [day.date, day.morningWeight]));
  const weeks = daysBetween(first, last).filter((_, index) => index % 7 === 0);
  function shift(offset: number) {
    const next = new Date(month + "T00:00:00Z");
    next.setUTCMonth(next.getUTCMonth() + offset);
    setMonth(next.toISOString().slice(0, 10));
  }
  return <section className="diet-vision-panel" aria-label="다이어트 달력">
    <header><h2>다이어트 달력</h2></header>
    <div className="diet-toolbar">
      <button onClick={() => shift(-1)} aria-label="이전 달">‹</button><strong>{month.slice(0, 7)}</strong>
      <button onClick={() => shift(1)} aria-label="다음 달">›</button>
      <button onClick={() => setMonth(monthStart(today()))}>오늘</button>
    </div>
    <div className="diet-home-calendar-scroll"><table className="diet-home-calendar">
      <thead><tr>{weekdays.map(day => <th key={day} scope="col">{day}</th>)}<th scope="col">주간 요약</th></tr></thead>
      <tbody>{weeks.map(monday => {
        const dates = daysBetween(monday, addDays(monday, 6));
        const values = dates.map(date => readings.get(date)).filter(value => value != null);
        const change = values.length >= 2 ? values.at(-1)! - values[0] : null;
        return <tr key={monday}>
          {dates.map(date => {
            const value = readings.get(date);
            const previous = readings.get(addDays(date, -1));
            const difference = value != null && previous != null ? value - previous : null;
            return <td key={date} data-neighbor={month.slice(0, 7) !== date.slice(0, 7) || undefined} data-today={date === today() || undefined}>
              <Link href={"/diet/record?date=" + date} aria-label={date + " 수치 기록"}>
                <time dateTime={date}>{Number(date.slice(8))}</time>
                <strong>{value == null ? "—" : display(value) + " kg"}</strong>
                {difference != null && <small data-direction={Math.sign(difference)}>{signed(difference)} kg</small>}
              </Link>
            </td>;
          })}
          <td className="diet-week-summary"><strong>{values.length}일 기록</strong>
            {values.length > 0 && <small>평균 {display(values.reduce((sum, value) => sum + value, 0) / values.length)} kg</small>}
            {change != null && <small>변화 {signed(change)} kg</small>}
          </td>
        </tr>;
      })}</tbody>
    </table></div>
  </section>;
}

export default function Home({ store }: { store: DietStore }) {
  return <div className="diet-v1-home">
    <header className="diet-heading"><h1>홈</h1></header>
    <DietPresentation showProfile/>
    <WeightBoard data={store.data}/>
    <WeightCalendar days={store.data.days}/>
  </div>;
}
