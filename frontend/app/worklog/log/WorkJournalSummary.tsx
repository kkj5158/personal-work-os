"use client";

import React from "react";
import { ChevronDown, ChevronLeft, ChevronRight, Plus } from "lucide-react";
import { addDays, parseLocalDateTime, toDateKey } from "@/lib/date";
import { isWorkdayStatus } from "../attendance";
import { formatCompactDateRange, formatHoursMinutes, formatKoreanDateWithWeekday } from "../format";
import type { WorkLogRecord } from "../mockData";
import { getActualWorkMinutes, getNetWorkMinutes, getSupplementalWorkMinutes } from "../selectors";
import { workJournalTotals } from "./workJournalDates";
import type { WorkQuery } from "./useWorkJournalQuery";
import Link from "next/link";

type RecordQuery = {
  query: WorkQuery<Map<string, WorkLogRecord>>;
  retry: () => void;
};

function period(start: string, end = start) {
  return formatCompactDateRange(parseLocalDateTime(start), parseLocalDateTime(end));
}

const weekDays = ["월", "화", "수", "목", "금", "토", "일"];

function minuteText(value: number | null) {
  return value === null ? "미기록" : formatHoursMinutes(value);
}

function renderValue(query: RecordQuery["query"], minutes: number | null) {
  if (query.state === "loading") return "조회 중";
  if (query.state === "error") return "조회 실패";
  return minuteText(minutes);
}

export function WorkJournalSummary({
  today, selected, current, previous, week, prior, expanded, toggleExpanded, selectDate, editDisabled, onEdit,
}: {
  today: string;
  selected: string;
  current: string[];
  previous: string[];
  week: RecordQuery;
  prior: RecordQuery;
  expanded: boolean;
  toggleExpanded: () => void;
  selectDate: (date: string) => void;
  editDisabled: boolean;
  onEdit: (record: WorkLogRecord | null) => void;
}) {
  const records = week.query.state === "ready" ? week.query.value : undefined;
  const preceding = prior.query.state === "ready" ? prior.query.value : undefined;
  const totals = workJournalTotals(selected, current, previous, records, preceding);
  const row = records?.get(selected) ?? null;
  const isToday = selected === today;
  const nextWeek = toDateKey(addDays(parseLocalDateTime(current[0]), 7));
  const selectedIndex = current.indexOf(selected);
  const chartMax = Math.max(1, ...[...(records?.values() ?? []), ...(preceding?.values() ?? [])]
    .filter(record => toDateKey(record.date) <= today).map(getActualWorkMinutes));
  const metrics = [
    [isToday ? "오늘 실근무" : "선택일 실근무", period(selected), renderValue(week.query, totals.day)],
    [isToday ? "이번 주 누적" : "선택 주 누적", period(current[0], selected), renderValue(week.query, totals.cumulative)],
    [isToday ? "지난주 전체" : "직전 주 전체", period(previous[0], previous[6]), renderValue(prior.query, totals.previous)],
  ];

  function chartDay(date: string, source: RecordQuery["query"]) {
    if (date > today) return { minutes: null, label: "예정" };
    const record = source.state === "ready" ? source.value.get(date) : undefined;
    const minutes = record ? getActualWorkMinutes(record) : null;
    return { minutes, label: renderValue(source, minutes) };
  }

  return <>
    <div className="work-journal-metrics" aria-label="실근무 요약">
      {metrics.map(([name, range, value]) => <div key={name} className="work-journal-card">
        <span>{name}</span>
        <strong>{value}</strong>
        <small>{range}</small>
      </div>)}
    </div>
    {(week.query.state === "error" || prior.query.state === "error") && <div className="work-journal-feedback" role="alert">
      {week.query.state === "error" && <button type="button" onClick={week.retry}>선택 주 다시 조회</button>}
      {prior.query.state === "error" && <button type="button" onClick={prior.retry}>직전 주 다시 조회</button>}
    </div>}
    <button className="work-journal-expand" type="button" onClick={toggleExpanded}
      aria-expanded={expanded} aria-controls="work-journal-details">
      주간 비교 및 업무 내역 <ChevronDown size={16} />
    </button>
    <div id="work-journal-details" className="work-journal-details" data-expanded={expanded}>
      <section className="work-journal-card" aria-label="주간 비교">
        <div className="work-journal-row">
          <h2>주간 비교</h2>
          <div className="work-journal-date">
            <button type="button" aria-label="이전 주" onClick={() => selectDate(toDateKey(addDays(parseLocalDateTime(selected), -7)))}><ChevronLeft size={16} /></button>
            <span>{period(current[0], current[6])}</span>
            <button type="button" aria-label="다음 주" disabled={nextWeek > today}
              onClick={() => selectDate([toDateKey(addDays(parseLocalDateTime(selected), 7)), today].sort()[0])}><ChevronRight size={16} /></button>
          </div>
        </div>
        <p className="work-journal-legend"><span>선택 주</span><span>직전 주</span></p>
        <div className="work-journal-chart">
          {current.map((date, index) => {
            const chosen = chartDay(date, week.query);
            const before = chartDay(previous[index], prior.query);
            const label = `${weekDays[index]}요일 ${period(date)}, 선택 주 ${chosen.label}, 직전 주 ${before.label}`;
            return <button key={date} type="button" disabled={date > today} onClick={() => selectDate(date)}
              aria-pressed={date === selected} aria-label={label} title={label}>
              <span className="work-journal-chart-value" aria-hidden="true">{chosen.label}</span>
              <span className="work-journal-bars" aria-hidden="true">
                {[chosen, before].map(({ minutes }, kind) => <i key={kind}
                  style={{ height: minutes === null ? 0 : `max(2px, ${100 * minutes / chartMax}%)` }} />)}
              </span>
              <small>{weekDays[index]}</small>
              <span className="work-journal-chart-prior" aria-hidden="true">{before.label}</span>
            </button>;
          })}
        </div>
        {totals.delta !== null && <p className="work-journal-comparison">
          직전 {period(previous[0], previous[selectedIndex])} {minuteText(totals.comparable)} 대비{" "}
          <b>{totals.delta >= 0 ? "+" : "−"}{formatHoursMinutes(Math.abs(totals.delta))}</b>
        </p>}
      </section>
      <section className="work-journal-card" aria-label="업무시간 내역">
        <div className="work-journal-row">
          <h2>업무시간 내역 <small>{formatKoreanDateWithWeekday(parseLocalDateTime(selected))}</small></h2>
          <button type="button" className="work-journal-text-button" disabled={editDisabled || !records}
            onClick={() => onEdit(row)}><Plus size={15} /> 업무 기록</button>
        </div>
        {week.query.state === "error" && <p role="status">업무 내역 조회 실패</p>}
        {week.query.state === "loading" && <p role="status">업무 내역을 불러오는 중…</p>}
        {records && !row && <p>선택일에 저장된 근무 기록이 없습니다.</p>}
        {row && <>
          <div className="work-journal-row work-journal-subtotals">
            <span>정규 <b>{formatHoursMinutes(getNetWorkMinutes(row))}</b></span>
            <span>보강 <b>{formatHoursMinutes(getSupplementalWorkMinutes(row))}</b></span>
            <span>합계 <b>{formatHoursMinutes(getActualWorkMinutes(row))}</b></span>
          </div>
          <ul className="work-journal-entries">
            {isWorkdayStatus(row.status) && row.workTimeEntries.filter(entry => !entry.actualPending).map(entry => <li key={entry.id}>
              <button type="button" disabled={editDisabled} onClick={() => onEdit(row)}>
                <span>{entry.item}</span><small>정규</small><b>{formatHoursMinutes(entry.minutes)}</b>
              </button>
            </li>)}
            {row.supplementalWorkEntries.filter(entry => !entry.actualPending).map(entry => <li key={entry.id}>
              <button type="button" disabled={editDisabled} onClick={() => onEdit(row)}>
                <span>{entry.item}</span><small>보강</small><b>{formatHoursMinutes(entry.totalMinutes)}</b>
              </button>
            </li>)}
            {row.calendarActuals?.map(entry => <li key={`${entry.sourceType}:${entry.id}`}>
              <Link href={`/calendar?date=${selected}&view=day`}>
                <span>{entry.item}</span><small>{entry.sourceType === "WORK_TIME_ENTRY" ? "정규" : "보강"}</small><b>{formatHoursMinutes(entry.minutes)}</b>
              </Link>
            </li>)}
          </ul>
        </>}
      </section>
    </div>
  </>;
}
