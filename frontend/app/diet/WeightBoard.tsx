"use client";

import { useEffect, useState } from "react";
import { apiClient } from "@/lib/api/client";
import { addDays, display, today } from "@/lib/diet/model";
import type { DietData } from "@/lib/diet/types";
import { weightAnalytics, goalTrajectory } from "@/lib/diet/weightAnalytics";
import { publishEntityChange, subscribeEntityChanges } from "@/lib/windowSync";
import { SeriesChart } from "./Charts";
import { WorkLogModal } from "../worklog/WorkLogModal";

type Range = [string, string];
type StrategyLine = {
  id: string; name: string; color: string; visible: boolean; startWeight: number;
  endWeight: number | null; startDate: string | null; endDate: string | null; revision: number;
};
const endpoint = "/api/diet/strategy/lines";
const periods = [["7일", 7], ["30일", 30], ["90일", 90], ["1년", 365], ["전체", null]] as const;
const daySpan = (from: string, to: string) => Math.round((Date.parse(to) - Date.parse(from)) / 86_400_000);

export default function WeightBoard({ data, initialRange, onRangeChange }: {
  data: DietData; initialRange?: Range; onRangeChange?: (range: Range) => void;
}) {
  const now = today();
  const [local, setLocal] = useState<Range>([addDays(now, -29), now]);
  const range = initialRange ?? local;
  const setRange = onRangeChange ?? setLocal;
  const [zoomBase, setZoomBase] = useState<Range | null>(null);
  const [lines, setLines] = useState<StrategyLine[]>([]);
  const [draft, setDraft] = useState<StrategyLine | null>(null);
  const [rangeOpen, setRangeOpen] = useState(false);
  const [rangeError, setRangeError] = useState("");
  const [lineOpen, setLineOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [generation, setGeneration] = useState(0);
  const [from, to] = range;
  const actual = data.days.filter(day => day.morningWeight != null && day.date <= now).sort((a, b) => a.date.localeCompare(b.date));
  const chart = weightAnalytics(data, from, to);
  for (const line of lines.filter(line => line.visible)) {
    if (line.startDate && line.endDate && line.endWeight != null) {
      const values = goalTrajectory({ id: line.id, kind: "FINAL", baselineDate: line.startDate,
        baselineWeight: line.startWeight, targetDate: line.endDate, targetWeight: line.endWeight, core: "", memoItems: [] }, chart.dates);
      if (values) chart.series.push({ id: line.id, name: line.name, color: line.color, values, dashed: true, targetTrend: true });
    } else {
      chart.lines.push({ id: line.id, name: line.name, color: line.color, value: line.startWeight, visible: true });
    }
  }

  const values = actual.filter(day => day.date >= from && day.date <= to).map(day => day.morningWeight!);
  const delta = values.length >= 2 ? values[values.length - 1] - values[0] : null;
  const average = values.length ? values.reduce((sum, weight) => sum + weight, 0) / values.length : null;
  const low = values.length ? Math.min(...values) : null;
  const high = values.length ? Math.max(...values) : null;

  useEffect(() => {
    const controller = new AbortController();
    apiClient.get<StrategyLine[]>(endpoint, controller.signal).then(result => {
      if (!controller.signal.aborted) { setLines(result); setError(""); }
    }).catch(error => { if (!controller.signal.aborted) setError(error.message); });
    return () => controller.abort();
  }, [generation]);
  useEffect(() => {
    const refresh = () => setGeneration(value => value + 1);
    const unsubscribe = subscribeEntityChanges(event => { if (event.entityType === "diet" && event.entityId === "strategy") refresh(); });
    window.addEventListener("focus", refresh);
    return () => { unsubscribe(); window.removeEventListener("focus", refresh); };
  }, []);

  function select(next: Range) {
    setRange(next);
    setZoomBase(null);
  }

  function zoom(next: Range) {
    setZoomBase(zoomBase ?? range);
    setRange(next);
  }

  async function save(line: StrategyLine, remove = false) {
    setBusy(true);
    setError("");
    try {
      if (remove) {
        await apiClient.post(endpoint + "/" + line.id + "/delete", { revision: line.revision });
        setLines(current => current.filter(item => item.id !== line.id));
      } else {
        const saved = await apiClient.put<StrategyLine>(endpoint + "/" + line.id, line);
        setLines(current => [...current.filter(item => item.id !== saved.id), saved]);
      }
      setDraft(null);
      publishEntityChange({ entityType: "diet", entityId: "strategy", revision: line.revision + 1 });
      setGeneration(value => value + 1);
    } catch (error) {
      setError(error instanceof Error ? error.message : "전략선을 저장하지 못했습니다.");
    } finally {
      setBusy(false);
    }
  }

  function addLine(trend: boolean) {
    setError("");
    setDraft({ id: crypto.randomUUID(), name: "", color: "#3676c5", visible: true,
      startWeight: actual.at(-1)?.morningWeight ?? 0, endWeight: trend ? actual.at(-1)?.morningWeight ?? 0 : null,
      startDate: trend ? from : null, endDate: trend ? (from === to ? addDays(to, 1) : to) : null, revision: 0 });
  }

  return <section className="diet-vision-panel" aria-label="체중 분석 보드">
    <header><h2>체중 분석 보드</h2><button onClick={() => setLineOpen(true)}>전략선 관리</button></header>
    <div className="diet-toolbar">
      <div className="diet-tabs" role="group" aria-label="체중 기간">
        {periods.map(([label, days]) => <button key={label} onClick={() => select([days ? addDays(now, 1 - days) : actual[0]?.date ?? now, now])}>{label}</button>)}
      </div>
      <button onClick={() => { setRangeError(""); setRangeOpen(true); }}>기간 선택</button><small>{from} – {to}</small>
      <button disabled={daySpan(from, to) < 3} onClick={() => {
        const margin = Math.floor(daySpan(from, to) / 4);
        zoom([addDays(from, margin), addDays(to, -margin)]);
      }}>확대</button>
      <button disabled={daySpan(from, to) > 5000} onClick={() => {
        const margin = Math.max(3, Math.floor(daySpan(from, to) / 2));
        zoom([addDays(from, -margin), addDays(to, margin)]);
      }}>축소</button>
      {zoomBase && <button onClick={() => select(zoomBase)}>확대/축소 복귀</button>}
    </div>
    <div className="diet-metrics">{[["기간 변화", delta], ["평균", average], ["최저", low], ["최고", high]].map(([label, value]) =>
      <div key={label}><small>{label}</small><strong>{display(value as number | null)} <small>kg</small></strong></div>)}</div>
    <SeriesChart {...chart} unit="kg" onZoom={(start, end) => zoom([start, end])}/>
    {error && !lineOpen && <p role="alert">{error} <button onClick={() => setGeneration(value => value + 1)}>다시 불러오기</button></p>}
    {rangeOpen && <WorkLogModal titleId="diet-weight-range" title="체중 기간 선택" onClose={() => setRangeOpen(false)}>
      <form className="diet-form" onSubmit={event => {
        event.preventDefault();
        const form = new FormData(event.currentTarget);
        const next: Range = [String(form.get("start")), String(form.get("end"))];
        if (next[0] <= next[1] && daySpan(...next) <= 7000) { select(next); setRangeOpen(false); }
        else setRangeError("시작일과 종료일을 확인하세요. 한 번에 최대 7,001일까지 조회할 수 있습니다.");
      }}>
        <label>시작일<input name="start" type="date" required defaultValue={from}/></label>
        <label>종료일<input name="end" type="date" required defaultValue={to}/></label>
        {rangeError && <p role="alert">{rangeError}</p>}
        <button className="primary">적용</button>
      </form>
    </WorkLogModal>}
    {lineOpen && <WorkLogModal titleId="diet-strategy-lines" title="전략선 관리" onClose={() => { if (!busy) { setLineOpen(false); setDraft(null); } }}>
      <div className="diet diet-form">
        {!draft ? <>
          {lines.map(line => <div className="diet-inline" key={line.id}>
            <label className="diet-inline"><input type="checkbox" checked={line.visible} disabled={busy}
              onChange={event => void save({ ...line, visible: event.target.checked })}/>{line.name}</label>
            <button disabled={busy} onClick={() => { setError(""); setDraft(line); }}>편집</button>
          </div>)}
          <div className="diet-inline"><button disabled={busy} onClick={() => addLine(false)}>+ 가로 기준선</button>
            <button disabled={busy} onClick={() => addLine(true)}>+ 목표 추세선</button></div>
        </> : <form className="diet-form" onSubmit={event => { event.preventDefault(); void save(draft); }}>
          <label>이름<input required maxLength={200} value={draft.name} onChange={event => setDraft({ ...draft, name: event.target.value })}/></label>
          <label>{draft.startDate === null ? "기준 체중 (kg)" : "시작 체중 (kg)"}
            <input type="number" min="0.01" max="1000000" step="any" required value={draft.startWeight || ""}
              onChange={event => setDraft({ ...draft, startWeight: Number(event.target.value) })}/></label>
          {draft.startDate !== null && <>
            <label>시작일<input type="date" required value={draft.startDate} onChange={event => setDraft({ ...draft, startDate: event.target.value })}/></label>
            <label>종료일<input type="date" required value={draft.endDate ?? ""} onChange={event => setDraft({ ...draft, endDate: event.target.value })}/></label>
            <label>종료 체중 (kg)<input type="number" min="0.01" max="1000000" step="any" required value={draft.endWeight || ""}
              onChange={event => setDraft({ ...draft, endWeight: Number(event.target.value) })}/></label>
          </>}
          <label>색상<input type="color" value={draft.color} onChange={event => setDraft({ ...draft, color: event.target.value })}/></label>
          <div className="diet-inline">
            <button className="primary" disabled={busy}>저장</button>
            <button type="button" disabled={busy} onClick={() => setDraft(null)}>취소</button>
            {draft.revision > 0 && <button type="button" disabled={busy} onClick={() => void save(draft, true)}>삭제</button>}
          </div>
        </form>}
        {error && <p role="alert">{error}</p>}
      </div>
    </WorkLogModal>}
  </section>;
}
