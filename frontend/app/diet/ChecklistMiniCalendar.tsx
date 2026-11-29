"use client";

import { useMemo, useState } from "react";
import type { DietData } from "@/lib/diet/types";
import { addDays, daysBetween, monthEnd, monthStart, today, weekStart } from "@/lib/diet/model";

const weekdays = ["월", "화", "수", "목", "금", "토", "일"];

export function ChecklistMiniCalendar({ data, initialDate }: { data: DietData; initialDate?: string }) {
  const [month, setMonth] = useState(() => monthStart(initialDate ?? today()));
  const last = monthEnd(month);
  const dates = daysBetween(weekStart(month), addDays(weekStart(last), 6));
  const activity = useMemo(() => {
    const byItem = new Map<string, Set<string>>();
    for (const check of data.checks) {
      if (check.date < month || check.date > last) continue;
      if (!byItem.has(check.itemId)) byItem.set(check.itemId, new Set());
      if (check.state === "SUCCESS") byItem.get(check.itemId)?.add(check.date);
    }
    return byItem;
  }, [data.checks, month, last]);
  const items = data.items.filter(item => item.startDate <= last && (item.active || activity.has(item.id)));

  function move(offset: number) {
    const next = new Date(month + "T00:00:00Z");
    next.setUTCMonth(next.getUTCMonth() + offset);
    setMonth(next.toISOString().slice(0, 10));
  }

  return <section className="diet-section" aria-label="월간 체크리스트">
    <h2>월간 체크리스트</h2>
    <div className="diet-toolbar">
      <button aria-label="체크리스트 이전 달" onClick={() => move(-1)}>‹</button>
      <strong>{month.slice(0, 7)}</strong>
      <button aria-label="체크리스트 다음 달" onClick={() => move(1)}>›</button>
      <button onClick={() => setMonth(monthStart(today()))}>이번 달</button>
    </div>
    <div className="diet-mini-calendars">
      {items.map(item => {
        const successes = activity.get(item.id);
        return <article key={item.id}>
          <h3>{item.title}</h3>
          <small>성공 {successes?.size ?? 0}일</small>
          <div className="diet-mini-days">
            {weekdays.map(day => <small key={day}>{day}</small>)}
            {dates.map(date => {
              if (date < month || date > last) return <span key={date} aria-hidden="true"/>;
              const success = successes?.has(date);
              return <time key={date} dateTime={date} data-success={success || undefined}
                title={date + (success ? " 성공" : "")}>{Number(date.slice(8))}</time>;
            })}
          </div>
        </article>;
      })}
    </div>
    {!items.length && <p>이 달에 표시할 항목이 없습니다.</p>}
  </section>;
}
