"use client";

import { useEffect, useMemo, useRef, useState, type PointerEvent } from "react";
import { addDays, daysBetween, monthEnd, monthStart, today, weekStart } from "@/lib/diet/model";
import { plannerApi, type PlannerGoal } from "@/lib/diet/planner";
import type { DailyRecord } from "@/lib/diet/types";
import { subscribeEntityChanges, publishEntityChange } from "@/lib/windowSync";
import { WorkLogModal } from "../worklog/WorkLogModal";
import "./goal-planner.css";

const weekdays = ["월", "화", "수", "목", "금", "토", "일"];
const views = [["week", "주"], ["month", "월"], ["timeline", "타임라인"]] as const;
const sourceLabel = { GOAL: "", CHALLENGE: "기존 목표", SHARED_GOAL: "공유 체중 목표", MILESTONE: "마일스톤" };
type View = typeof views[number][0];
type Gesture = { anchor: string; date: string; goal?: PlannerGoal; mode: "range" | "move" | "start" | "end" };

function newGoal(startDate: string, endDate = startDate): PlannerGoal {
  return { id: "n:" + crypto.randomUUID(), title: "", startDate, endDate, targetWeight: null,
    strategy: "", color: "#3676c5", revision: 0, source: "GOAL" };
}

function gestureDates(gesture: Gesture): [string, string] {
  const { anchor, date, goal, mode } = gesture;
  if (!goal) return anchor < date ? [anchor, date] : [date, anchor];
  if (mode === "start") return [date > goal.endDate ? goal.endDate : date, goal.endDate];
  if (mode === "end") return [goal.startDate, date < goal.startDate ? goal.startDate : date];
  const offset = Math.round((Date.parse(date) - Date.parse(anchor)) / 86_400_000);
  return [addDays(goal.startDate, offset), addDays(goal.endDate, offset)];
}

export function usePlannerGoals(enabled = true) {
  const [goals, setGoals] = useState<PlannerGoal[]>([]);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(enabled);
  const [generation, setGeneration] = useState(0);
  useEffect(() => {
    if (!enabled) return;
    const controller = new AbortController();
    plannerApi.list(controller.signal).then(result => {
      if (!controller.signal.aborted) {
        setGoals(result);
        setError("");
        setLoading(false);
      }
    }).catch(error => {
      if (!controller.signal.aborted) {
        setError(error.message);
        setLoading(false);
      }
    });
    return () => controller.abort();
  }, [enabled, generation]);
  useEffect(() => {
    if (!enabled) return;
    const refresh = () => setGeneration(value => value + 1);
    const unsubscribe = subscribeEntityChanges(event => { if (event.entityType === "diet") refresh(); });
    window.addEventListener("focus", refresh);
    return () => { unsubscribe(); window.removeEventListener("focus", refresh); };
  }, [enabled]);
  return { goals, setGoals, error, loading, reload: () => setGeneration(value => value + 1) };
}

export default function GoalPlanner({ initialDate, days }: { initialDate?: string; days: DailyRecord[] }) {
  const goals = usePlannerGoals();
  const weights = useMemo(() => new Map(days.flatMap(({ date, morningWeight }) =>
    morningWeight != null && Number.isFinite(morningWeight) ? [[date, morningWeight] as const] : [])), [days]);
  const [date, setDate] = useState(initialDate ?? today);
  const [view, setView] = useState<View>("month");
  const [draft, setDraft] = useState<PlannerGoal | null>(null);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [confirm, setConfirm] = useState(false);
  const drag = useRef<Gesture | null>(null);
  const [preview, setPreview] = useState<[string, string] | null>(null);
  const ignoreClick = useRef(false);
  const grid = useRef<HTMLDivElement>(null);
  const from = view === "week" ? weekStart(date) : view === "timeline" ? monthStart(date) : weekStart(monthStart(date));
  const to = view === "week" ? addDays(from, 6) : view === "timeline" ? monthEnd(date) : addDays(weekStart(monthEnd(date)), 6);
  const dates = daysBetween(from, to);
  const rows = view === "timeline" ? [dates] : dates.filter((_, index) => index % 7 === 0).map((_, index) => dates.slice(index * 7, index * 7 + 7));

  function open(goal: PlannerGoal) {
    setError("");
    setConfirm(false);
    setDraft(goal);
  }

  function shift(offset: number) {
    if (view === "week") setDate(addDays(date, 7 * offset));
    else {
      const next = new Date(monthStart(date) + "T00:00:00Z");
      next.setUTCMonth(next.getUTCMonth() + offset);
      setDate(next.toISOString().slice(0, 10));
    }
  }

  function begin(event: PointerEvent, anchor: string, mode: Gesture["mode"], goal?: PlannerGoal) {
    if (event.button !== 0 || event.pointerType !== "mouse" || busy) return;
    event.stopPropagation();
    drag.current = { anchor, date: anchor, goal, mode };
    event.currentTarget.setPointerCapture(event.pointerId);
  }

  function dateAt(event: PointerEvent) {
    const cell = document.elementsFromPoint(event.clientX, event.clientY)
      .map(element => element.closest<HTMLElement>("[data-planner-date]"))
      .find(element => element && grid.current?.contains(element));
    return cell?.dataset.plannerDate;
  }

  function move(event: PointerEvent) {
    const gesture = drag.current;
    const target = gesture && dateAt(event);
    if (!gesture || !target || target === gesture.date) return;
    gesture.date = target;
    setPreview(gestureDates(gesture));
  }

  function finish(event: PointerEvent) {
    const gesture = drag.current;
    drag.current = null;
    setPreview(null);
    if (!gesture || event.type === "pointercancel") return;
    gesture.date = dateAt(event) ?? gesture.date;
    const [startDate, endDate] = gestureDates(gesture);
    // A click stays on the focusable control. Only a range gesture overrides it.
    if (gesture.date === gesture.anchor) return;
    ignoreClick.current = true;
    setTimeout(() => { ignoreClick.current = false; }, 0);
    open(gesture.goal ? { ...gesture.goal, startDate, endDate } : newGoal(startDate, endDate));
  }

  async function persist(goal: PlannerGoal, archive = false) {
    setBusy(true);
    setError("");
    try {
      if (archive) {
        await plannerApi.archive(goal);
        goals.setGoals(items => items.filter(item => item.id !== goal.id));
      } else {
        const saved = await plannerApi.save(goal);
        goals.setGoals(items => [...items.filter(item => item.id !== saved.id), saved]);
      }
      setDraft(null);
      publishEntityChange({ entityType: "diet", entityId: "planner", revision: Date.now() });
      goals.reload();
    } catch (error) {
      setError(error instanceof Error ? error.message : "목표를 저장하지 못했습니다.");
    } finally {
      setBusy(false);
    }
  }

  return <div className="diet-goal-planner">
    <header className="diet-heading"><h1>플래너</h1><button onClick={() => open(newGoal(date))}>+ 목표 추가</button></header>
    <div className="diet-toolbar">
      <div className="diet-tabs" role="group" aria-label="플래너 보기">
        {views.map(([key, label]) => <button key={key} onClick={() => setView(key)} aria-pressed={key === view}>{label}</button>)}
      </div>
      <button aria-label="이전 기간" onClick={() => shift(-1)}>‹</button>
      <strong>{view === "week" ? from + " – " + to : date.slice(0, 7)}</strong>
      <button aria-label="다음 기간" onClick={() => shift(1)}>›</button>
      <button onClick={() => setDate(today())}>오늘</button>
      <input type="date" aria-label="플래너 날짜" value={date} onChange={event => event.target.value && setDate(event.target.value)}/>
    </div>
    {goals.error && <p role="alert">{goals.error} <button onClick={goals.reload}>다시 불러오기</button></p>}
    {goals.loading && <p role="status">목표 불러오는 중…</p>}
    <div className="diet-planner-scroll">
      <div ref={grid} className={view === "timeline" ? "diet-planner-grid timeline" : "diet-planner-grid"}
        style={{ gridTemplateColumns: "repeat(" + rows[0]?.length + ", minmax(0, 1fr))" }}
        onPointerMove={move} onPointerUp={finish} onPointerCancel={finish}>
        {view !== "timeline" && weekdays.map(day => <b key={day} className="diet-planner-weekday">{day}</b>)}
        {rows.map(row => {
          const first = row[0], last = row[row.length - 1];
          const lanes: string[] = [];
          const visible = goals.goals.filter(goal => goal.startDate <= last && goal.endDate >= first)
            .sort((a, b) => a.startDate.localeCompare(b.startDate) || b.endDate.localeCompare(a.endDate) || a.id.localeCompare(b.id));
          const bars = visible.map(goal => {
              const start = goal.startDate < first ? first : goal.startDate;
              const end = goal.endDate > last ? last : goal.endDate;
              let lane = lanes.findIndex(usedThrough => usedThrough < start);
              if (lane < 0) lane = lanes.length;
              lanes[lane] = end;
            return { goal, start, end, lane };
          });
          return <div key={first} className="diet-planner-row" style={{ gridTemplateColumns: "subgrid", gridTemplateRows: `${view === "timeline" ? 29 : 37}px repeat(${Math.max(2, lanes.length)}, 26px)` }}>
            {row.map((day, index) => {
              const weight = view === "timeline" ? undefined : weights.get(day);
              const measurement = weight == null ? "" : `${weight} kg`;
              return <button type="button" key={day} className="diet-planner-date"
              data-planner-date={day} data-today={day === today() || undefined}
              data-neighbor={view === "month" && day.slice(0, 7) !== date.slice(0, 7) || undefined}
              data-preview={preview && day >= preview[0] && day <= preview[1] || undefined}
              style={{ gridColumn: index + 1, gridRow: "1 / -1" }}
              aria-label={day + (measurement ? ` 아침 체중 ${measurement}` : "") + " 목표 추가"} onPointerDown={event => begin(event, day, "range")}
              onClick={() => { if (!ignoreClick.current) open(newGoal(day)); }}>
                <span>{Number(day.slice(8))}</span>
                {measurement && <span className="diet-planner-weight">{measurement}</span>}
              </button>;
            })}
            {bars.map(({ goal, start, end, lane }) => {
              return <div className="diet-planner-bar" key={goal.id} style={{
                gridColumn: (row.indexOf(start) + 1) + " / " + (row.indexOf(end) + 2), gridRow: lane + 2,
                borderInlineStartColor: goal.color,
              }}>
                {start === goal.startDate && <span className="diet-planner-resize" data-edge="start" aria-hidden="true"
                  onPointerDown={event => begin(event, start, "start", goal)}/>}
                <button type="button" title={goal.title} onPointerDown={event => {
                  const anchor = dateAt(event) ?? start;
                  begin(event, anchor, "move", goal);
                }} onClick={() => { if (!ignoreClick.current) open(goal); }}>{goal.title}</button>
                {end === goal.endDate && <span className="diet-planner-resize" data-edge="end" aria-hidden="true"
                  onPointerDown={event => begin(event, end, "end", goal)}/>}
              </div>;
            })}
          </div>;
        })}
      </div>
    </div>
    {draft && <WorkLogModal titleId="diet-goal-editor" title={draft.title ? "목표 편집" : "목표 추가"} onClose={() => { if (!busy) setDraft(null); }}>
      <form className="diet-form" onSubmit={event => { event.preventDefault(); void persist(draft, confirm); }}>
        {draft.source !== "GOAL" && <p>{sourceLabel[draft.source]}</p>}
        {confirm ? <p role="alert">달력에서 이 목표를 숨길까요?</p> : <>
          <label>목표 이름<input required autoFocus maxLength={200} value={draft.title} onChange={event => setDraft({ ...draft, title: event.target.value })}/></label>
          <div className="diet-columns">
            <label>시작일<input required type="date" value={draft.startDate} max={draft.endDate}
              onChange={event => setDraft({ ...draft, startDate: event.target.value })}/></label>
            <label>종료일<input required type="date" value={draft.endDate} min={draft.startDate}
              onChange={event => setDraft({ ...draft, endDate: event.target.value })}/></label>
          </div>
          <label>목표 체중 (kg)<input type="number" min="0.01" max="1000000" step="any" value={draft.targetWeight ?? ""}
            onChange={event => setDraft({ ...draft, targetWeight: event.target.value === "" ? null : Number(event.target.value) })}/></label>
          <label>전략 메모<textarea rows={4} maxLength={6000} value={draft.strategy}
            onChange={event => setDraft({ ...draft, strategy: event.target.value })}/></label>
          <label>색상<input type="color" value={draft.color} onChange={event => setDraft({ ...draft, color: event.target.value })}/></label>
        </>}
        {error && <p role="alert">{error}</p>}
        <div className="diet-inline">
          <button className="primary" disabled={busy}>{confirm ? "목표 숨기기" : "저장"}</button>
          <button type="button" disabled={busy} onClick={() => confirm ? setConfirm(false) : setDraft(null)}>취소</button>
          {!confirm && (draft.revision > 0 || draft.source !== "GOAL") &&
            <button type="button" disabled={busy} onClick={() => setConfirm(true)}>삭제</button>}
        </div>
      </form>
    </WorkLogModal>}
  </div>;
}
