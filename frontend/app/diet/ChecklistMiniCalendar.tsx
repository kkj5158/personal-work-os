"use client";

import { useMemo, useState } from "react";
import type { DailyCheck, DietStore } from "@/lib/diet/types";
import { addDays, daysBetween, dietActiveOn, monthEnd, monthStart, today, weekStart } from "@/lib/diet/model";
import { WorkLogModal } from "../worklog/WorkLogModal";

const weekdays = ["월", "화", "수", "목", "금", "토", "일"];

const states = {
  SUCCESS: { mark: "O", label: "성공" },
  FAILURE: { mark: "X", label: "실패" },
  UNRECORDED: { mark: "–", label: "기록 못함" },
  MISSING: { mark: "", label: "미입력" },
} satisfies Record<DailyCheck["state"], { mark: string; label: string }>;

export function ChecklistMiniCalendar({ store, initialDate }: { store: DietStore; initialDate?: string }) {
  const { data } = store;
  const [month, setMonth] = useState(() => monthStart(initialDate ?? today()));
  const [editing, setEditing] = useState<{ itemId: string; title: string; date: string } | null>(null);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const last = monthEnd(month);
  const dates = daysBetween(weekStart(month), addDays(weekStart(last), 6));
  const activity = useMemo(() => {
    const byItem = new Map<string, Map<string, DailyCheck["state"]>>();
    for (const check of data.checks) {
      if (check.date < month || check.date > last) continue;
      if (!byItem.has(check.itemId)) byItem.set(check.itemId, new Map());
      byItem.get(check.itemId)?.set(check.date, check.state);
    }
    return byItem;
  }, [data.checks, month, last]);
  const items = data.items.filter(item => item.startDate <= last && (item.active || activity.has(item.id)));
  const now = today();

  async function save(state: DailyCheck["state"]) {
    if (!editing || saving || !store.saveChecks) return;
    setSaving(true);
    setError("");
    try {
      await store.saveChecks([{ itemId: editing.itemId, date: editing.date, state }]);
      setEditing(null);
    } catch (error) {
      setError(error instanceof Error ? error.message : "체크리스트를 저장하지 못했습니다.");
    } finally {
      setSaving(false);
    }
  }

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
        const recorded = activity.get(item.id);
        const marks = [...(recorded?.values() ?? [])];
        return <article key={item.id}>
          <h3>{item.title}</h3>
          <small>성공 {marks.filter(state => state === "SUCCESS").length}일 · 실패 {marks.filter(state => state === "FAILURE").length}일</small>
          <div className="diet-mini-days">
            {weekdays.map(day => <small key={day}>{day}</small>)}
            {dates.map(date => {
              if (date < month || date > last) return <span key={date} aria-hidden="true"/>;
              const state = recorded?.get(date) ?? "MISSING";
              const label = `${item.title} ${date} ${states[state].label}`;
              const editable = !!store.saveChecks && date <= now && dietActiveOn(item, date, data.archivePeriods ?? [], data.checks);
              return <button type="button" key={date} disabled={!editable} data-state={state} aria-label={label} title={label}
                onClick={() => { setError(""); setEditing({ itemId: item.id, title: item.title, date }); }}>
                <time dateTime={date}>{Number(date.slice(8))}</time>
                <span aria-hidden="true">{states[state].mark}</span>
              </button>;
            })}
          </div>
        </article>;
      })}
    </div>
    {!items.length && <p>이 달에 표시할 항목이 없습니다.</p>}
    {editing && <WorkLogModal titleId="diet-monthly-check-editor" title={editing.title + " · " + editing.date}
      size="compact"
      onClose={() => { if (!saving) setEditing(null); }}>
      <div className="diet diet-toolbar" role="group" aria-label="체크리스트 상태">
        {(Object.keys(states) as DailyCheck["state"][]).map(state => <button type="button" key={state} disabled={saving}
          aria-pressed={(activity.get(editing.itemId)?.get(editing.date) ?? "MISSING") === state}
          onClick={() => void save(state)}>{state === "MISSING" ? "초기화" : `${states[state].mark} ${states[state].label}`}</button>)}
        {error && <p role="alert">{error}</p>}
      </div>
    </WorkLogModal>}
  </section>;
}
