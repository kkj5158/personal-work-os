"use client";

import React, { useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import Link from "next/link";
import { useSearchParams } from "next/navigation";
import { ChevronLeft, ChevronRight } from "lucide-react";
import { getWorkRecord, listWorkRecords, subscribeWorkRecords } from "@/lib/api/workRecords";
import { listCategories } from "@/lib/api/categories";
import { listStartTimeCriteria } from "@/lib/api/startTimeCriteria";
import { UnsavedRouteGuard } from "@/components/UnsavedRouteGuard";
import { ApiError } from "@/lib/api/client";
import { addDays, parseLocalDateTime, toDateKey } from "@/lib/date";
import { msUntilNextSeoulMidnight, seoulToday } from "@/lib/seoulDate";
import { buildDraftRecord, mapCriterionFromDto, mapWorkRecordFromDto, isDraftRecord } from "../mapping";
import { isWorkdayStatus } from "../attendance";
import { describeApiError } from "../errorMessages";
import { formatAppliedStartTime, formatHoursMinutes, formatKoreanDateWithWeekday, parseTimeOfDayMinutes } from "../format";
import { computeStayMinutes } from "../selectors";
import type { WorkLogRecord } from "../mockData";
import type { StartTimeCriterion } from "../startTimeCriterion";
import { WorkLogConflictDialog } from "../WorkLogConflictDialog";
import { WorkLogModal } from "../WorkLogModal";
import { WorkLogRecordDetailModal, type RecordSavePatch } from "../WorkLogRecordDetailModal";
import { canChangeTodayClock, isStillToday, saveClockAction, saveWorkRecord, type ClockAction } from "../workRecordActions";
import { normalizeWorkJournalDate, workJournalWeek } from "./workJournalDates";
import { useWorkJournalQuery, type WorkQuery } from "./useWorkJournalQuery";
import { WorkJournalSummary } from "./WorkJournalSummary";

const loadRecord = async (date: string) => {
  const dto = await getWorkRecord(date, true);
  return dto ? mapWorkRecordFromDto(dto, parseLocalDateTime(date)) : null;
};
const loadWeek = async (monday: string) => {
  const days = await listWorkRecords(monday, toDateKey(addDays(parseLocalDateTime(monday), 6)), true);
  return new Map(days.map(dto => [dto.workDate, mapWorkRecordFromDto(dto, parseLocalDateTime(dto.workDate))]));
};
const loadCriteria = async () => (await listStartTimeCriteria()).map(mapCriterionFromDto);
const loadCategories = () => listCategories();
const noCriteria: StartTimeCriterion[] = [];

function shift(date: string, count: number) {
  return toDateKey(addDays(parseLocalDateTime(date), count));
}

type Editor = { record: WorkLogRecord; todayOnly: boolean; focus: "clock" | "work" };

export function WorkStatusPanel() {
  const params = useSearchParams();
  const inputDate = params.get("date");
  const [today, setToday] = useState(() => toDateKey(seoulToday()));
  const selected = normalizeWorkJournalDate(inputDate, today);
  const { current, previous } = workJournalWeek(selected);
  const [revision, setRevision] = useState(0);
  const refresh = () => setRevision(value => value + 1);
  const todayRecord = useWorkJournalQuery(today, revision, loadRecord);
  const week = useWorkJournalQuery(current[0], revision, loadWeek);
  const prior = useWorkJournalQuery(previous[0], revision, loadWeek);
  const criteria = useWorkJournalQuery("criteria", revision, loadCriteria);
  const categories = useWorkJournalQuery("categories", revision, loadCategories);
  const [pending, setPending] = useState(false);
  const locked = useRef(false);
  const [editor, setEditor] = useState<Editor | null>(null);
  const [detailDirty, setDetailDirty] = useState(false);
  const [confirm, setConfirm] = useState<WorkLogRecord | null>(null);
  const [error, setError] = useState("");
  const [conflict, setConflict] = useState<string>();
  const [conflictLoading, setConflictLoading] = useState(false);
  const [conflictError, setConflictError] = useState("");
  const [expanded, setExpanded] = useState(false);

  useEffect(() => {
    try { if (sessionStorage.getItem("workJournal.details") === "open") setExpanded(true); } catch {}
  }, []);

  useEffect(() => {
    function resume() {
      setToday(toDateKey(seoulToday()));
      refresh();
    }
    let midnight: ReturnType<typeof setTimeout>;
    function scheduleMidnight() {
      midnight = setTimeout(() => {
        resume();
        scheduleMidnight();
      }, msUntilNextSeoulMidnight());
    }
    scheduleMidnight();
    const visible = () => { if (document.visibilityState === "visible") resume(); };
    document.addEventListener("visibilitychange", visible);
    window.addEventListener("focus", resume);
    const unsubscribe = subscribeWorkRecords(refresh);
    return () => {
      clearTimeout(midnight);
      unsubscribe();
      window.removeEventListener("focus", resume);
      document.removeEventListener("visibilitychange", visible);
    };
  }, []);

  // Timed WORK Actuals can finish while the page remains open.
  useEffect(() => {
    if (current[0] > today || current[6] < today) return;
    const timer = setInterval(() => {
      if (document.visibilityState === "visible") refresh();
    }, 30_000);
    return () => clearInterval(timer);
  }, [current[0], current[6], today]);

  useEffect(() => {
    if (inputDate === null || inputDate === selected) return;
    const url = new URL(window.location.href);
    if (url.searchParams.get("date") !== inputDate) return;
    url.searchParams.set("date", selected);
    window.history.replaceState(null, "", url);
  }, [inputDate, selected]);

  function selectDate(next: string) {
    const date = normalizeWorkJournalDate(next, toDateKey(seoulToday()));
    if (date === selected && (date !== today || inputDate === null)) return;
    const url = new URL(window.location.href);
    if (date === today) url.searchParams.delete("date");
    else url.searchParams.set("date", date);
    window.history.pushState(null, "", url);
  }

  async function mutate(record: WorkLogRecord, todayOnly: boolean, save: () => Promise<WorkLogRecord>) {
    if (locked.current) return false;
    if (todayOnly && !isStillToday(record)) {
      setToday(toDateKey(seoulToday()));
      refresh();
      setEditor(null);
      setError("서울 날짜가 바뀌었습니다. 오늘 근무 기록을 확인해 주세요.");
      return false;
    }
    const date = toDateKey(record.date);
    locked.current = true;
    setPending(true);
    setError("");
    try {
      await save();
      refresh();
      return true;
    } catch (failure) {
      setError(describeApiError(failure, "저장을 확인하지 못했습니다. 최신 기록을 확인해 주세요."));
      if (!(failure instanceof ApiError) || failure.status === 409 || failure.status >= 500) {
        try {
          const latest = await loadRecord(date);
          if ((latest?.version ?? null) !== record.version || (failure instanceof ApiError && failure.status === 409)) {
            setConflictError("");
            setConflict(date);
          }
        } catch {
          // Never replay a write after an ambiguous response.
          setConflictError("");
          setConflict(date);
        }
        refresh();
      }
      return false;
    } finally {
      locked.current = false;
      setPending(false);
    }
  }

  async function reloadConflict() {
    if (!conflict || locked.current) return;
    locked.current = true;
    setConflictLoading(true);
    setConflictError("");
    try {
      await loadRecord(conflict);
      refresh();
      setConflict(undefined);
      setEditor(null);
      setError("");
    } catch {
      setConflictError("최신 근무 기록을 불러오지 못했습니다. 다시 시도해 주세요.");
    } finally {
      locked.current = false;
      setConflictLoading(false);
    }
  }

  const criterionList = criteria.query.state === "ready" ? criteria.query.value : noCriteria;
  const record = todayRecord.query.state === "ready" ? todayRecord.query.value : null;
  const catalogReady = categories.query.state === "ready" && criteria.query.state === "ready";

  function handleClock(record: WorkLogRecord, action: ClockAction) {
    if (!canChangeTodayClock(record, action, criterionList)) return;
    void mutate(record, true, () => saveClockAction(record, action));
  }

  function openEditor(date: string, row: WorkLogRecord | null, focus: Editor["focus"], todayOnly = false) {
    if (locked.current || !catalogReady) return;
    setError("");
    setEditor({ record: row ?? buildDraftRecord(parseLocalDateTime(date)), todayOnly, focus });
  }

  async function saveEditor(patch: RecordSavePatch) {
    if (!editor) return;
    if (await mutate(editor.record, editor.todayOnly, () => saveWorkRecord(editor.record, patch))) setEditor(null);
  }

  return <aside className="work-journal-status" aria-label="근무 현황" data-work-journal-controls>
    <header className="work-journal-row">
      <h1>근무 현황</h1>
      <div className="work-journal-date">
        <button aria-label="전날" type="button" onClick={() => selectDate(shift(selected, -1))}><ChevronLeft size={16} /></button>
        <input aria-label="근무 조회일" type="date" value={selected} max={today} onChange={event => selectDate(event.target.value)} />
        <button aria-label="다음 날" type="button" disabled={selected === today} onClick={() => selectDate(shift(selected, 1))}><ChevronRight size={16} /></button>
        <button type="button" onClick={() => selectDate(today)}>오늘</button>
      </div>
    </header>
    <TodayCard
      today={today}
      query={todayRecord.query}
      retry={todayRecord.retry}
      criteria={criterionList}
      criteriaFailed={criteria.query.state === "error"}
      busy={pending}
      allowEdit={catalogReady}
      onClock={handleClock}
      onCancel={setConfirm}
      onEdit={row => openEditor(today, row, "clock", true)}
    />
    {(criteria.query.state === "error" || categories.query.state === "error") && <p className="work-journal-feedback">
      편집에 필요한 카테고리 또는 출근 기준을 불러오지 못했습니다.
      <button type="button" onClick={refresh}>다시 시도</button>
    </p>}
    {error && !editor && <p className="work-journal-feedback" role="alert">{error}</p>}
    <WorkJournalSummary {...{ today, selected, current, previous, week, prior, expanded }}
      selectDate={selectDate}
      toggleExpanded={() => {
        try { sessionStorage.setItem("workJournal.details", expanded ? "closed" : "open"); } catch {}
        setExpanded(!expanded);
      }}
      editDisabled={!catalogReady || pending}
      onEdit={row => openEditor(selected, row, "work")}
    />
    {(detailDirty || pending && !!editor) && <UnsavedRouteGuard dirty />}
    {(editor || confirm || conflict) && createPortal(<div data-work-journal-controls>
      {editor && <WorkLogRecordDetailModal record={editor.record} onSave={saveEditor} saveError={error} onDirtyChange={setDetailDirty}
        onClose={() => { if (!locked.current && !conflict) { setEditor(null); setError(""); } }}
        initialFocus={editor.focus} criteria={criterionList}
        categories={categories.query.state === "ready" ? categories.query.value : []}
      />}
      {confirm && <WorkLogModal titleId="work-journal-cancel-title" title="오늘 출근 기록을 취소할까요?" size="compact"
        onClose={() => setConfirm(null)} footer={<>
          <button type="button" data-autofocus onClick={() => setConfirm(null)}>돌아가기</button>
          <button type="button" onClick={() => { setConfirm(null); handleClock(confirm, "cancel"); }}>출근 취소</button>
        </>}
      />}
      {conflict && <WorkLogConflictDialog preserveInlineEdit onClose={() => setConflict(undefined)}
        loading={conflictLoading} error={conflictError} reload={() => { void reloadConflict(); }} />}
    </div>, document.body)}
  </aside>;
}

function TodayCard({ today, query, retry, criteria, criteriaFailed, allowEdit, busy, onClock, onEdit, onCancel }: {
  today: string;
  query: WorkQuery<WorkLogRecord | null>;
  retry: () => void;
  criteria: StartTimeCriterion[];
  criteriaFailed: boolean;
  allowEdit: boolean;
  busy: boolean;
  onClock: (record: WorkLogRecord, action: ClockAction) => void;
  onEdit: (record: WorkLogRecord) => void;
  onCancel: (record: WorkLogRecord) => void;
}) {
  const record = query.state === "ready" && query.value && !isDraftRecord(query.value) ? query.value : null;
  const workingDay = record && isWorkdayStatus(record.status);
  const action = record?.clockIn ? "out" : "in";
  const canClock = canChangeTodayClock(record, action, criteria);
  const stay = record && computeStayMinutes(record.clockIn, record.clockOut);
  const overnight = record?.clockIn && record.clockOut
    && (parseTimeOfDayMinutes(record.clockOut) ?? 0) < (parseTimeOfDayMinutes(record.clockIn) ?? 0);
  const state = !record ? "미기록" : !workingDay ? record.status : record.clockOut ? "퇴근 완료" : record.clockIn ? "근무 중" : "출근 전";

  return <section className="work-journal-card">
    <div className="work-journal-row">
      <h2>오늘 출퇴근 <small>{formatKoreanDateWithWeekday(parseLocalDateTime(today))}</small></h2>
      {query.state === "ready" && <span className="work-journal-state" data-working={!!workingDay && !!record.clockIn && !record.clockOut}>{state}</span>}
    </div>
    {query.state === "loading" && <p role="status">오늘 기록을 불러오는 중…</p>}
    {query.state === "error" && <p className="work-journal-feedback" role="alert">
      오늘 출퇴근 조회에 실패했습니다. <button type="button" onClick={retry}>다시 시도</button>
    </p>}
    {query.state === "ready" && <>
      <div className="work-journal-clock">
        <div><small>출근</small><strong>{record?.clockIn ?? "–"}</strong></div>
        <div><small>퇴근 {overnight && "· 익일"}</small><strong>{record?.clockOut ?? "–"}</strong></div>
        {!record ? <Link href={`/worklog?date=${today}`}>근무 기록 설정</Link>
          : !workingDay ? <Link href="/worklog/attendance">출결 관리</Link>
          : record.clockOut ? <button type="button" disabled={busy || !allowEdit} onClick={() => onEdit(record)}>시간 확인·수정</button>
          : action === "in" && !canClock && !criteriaFailed ? <Link href={`/worklog?date=${today}`}>출근 기준 설정</Link>
          : <button className="work-journal-primary" type="button" disabled={busy || !canClock} onClick={() => onClock(record, action)}>
            {busy ? "처리 중…" : action === "in" ? "출근하기" : "퇴근하기"}
          </button>}
      </div>
      <div className="work-journal-row work-journal-clock-meta">
        <span>출근 기준 <b>{formatAppliedStartTime(record?.appliedStartTime ?? null)}</b></span>
        <span>체류 시간 <b>{stay != null ? formatHoursMinutes(stay) : "퇴근 후 계산"}</b></span>
        {workingDay && record.clockIn && !record.clockOut && <button type="button" disabled={busy || !allowEdit} onClick={() => onEdit(record)}>시간 수정</button>}
      </div>
      {workingDay && record.clockIn && !record.clockOut && <div className="work-journal-clock-cancel">
        <button type="button" disabled={busy || record.workTimeEntries.length > 0} onClick={() => onCancel(record)}>출근 취소</button>
        {record.workTimeEntries.length > 0 && <small>정규 업무 기록을 삭제한 후 취소할 수 있습니다.</small>}
      </div>}
    </>}
  </section>;
}
