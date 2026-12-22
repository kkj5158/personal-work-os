"use client";

import { ChevronLeft, ChevronRight, X } from "lucide-react";
import Link from "next/link";
import { useEffect, useId, useMemo, useRef, useState } from "react";
import { useGlobalTabs } from "@/components/GlobalTabs";
import { useRouteState } from "@/components/RouteState";
import { duration, learningPort, type RecordHeader } from "@/lib/study/learning";
import { addDays, kstDate } from "@/lib/study/model";
import {
  FIRST_LOG_DATE, moveStudyDate, studyDuration, studyRanges, studyRecords, topicRanking,
  validHistoryDate, weeklyProgress, type StudyRange,
} from "@/lib/study/studyLog";
import { useStudyLogRead } from "./useStudyLogRead";

const shortDate = (date: string) => date.slice(5).replace("-", ".");
const period = ({ from, to }: StudyRange) => from === addDays(to, -1) ? from : `${from} ~ ${addDays(to, -1)}`;
const dayLabels = {
  done: ["✓", "학습 완료"],
  missed: ["×", "미학습"],
  open: ["·", "아직 기록 없음"],
  future: ["–", "미래"],
};
type Drilldown = { title: string; range: StudyRange; records?: RecordHeader[]; item?: RecordHeader };
const rangeKey = (from: string, to: string) => from + "/" + to;

function ReadStatus({ failed, retry, label }: { failed?: boolean; retry: () => void; label: string }) {
  return failed ? <div className="study-log-status" role="alert">
    {label}을 불러오지 못했습니다. <button type="button" onClick={retry}>다시 시도</button>
  </div> : <p className="study-log-status" role="status">{label}을 불러오는 중…</p>;
}

function Records({ rows, open }: { rows: RecordHeader[]; open: (item: RecordHeader) => void }) {
  if (!rows.length) return <p className="study-log-status">이 기간의 완료 기록이 없습니다.</p>;
  return <ul className="study-log-records">
    {rows.map(row => <li key={row.sessionId}>
      <button type="button" onClick={() => open(row)} title={duration(row.sliceSeconds)}>
        <span>{row.title}</span><b>{studyDuration(row.sliceSeconds)}</b><ChevronRight size={15} aria-hidden="true" />
      </button>
    </li>)}
  </ul>;
}

function StudyDialog({ value, port, generation, change, close }: {
  value: Drilldown; port: ReturnType<typeof learningPort>; generation: number;
  change: (next: Drilldown) => void; close: () => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const heading = useId();
  useEffect(() => {
    const element = dialog.current;
    element?.showModal();
    return () => element?.close();
  }, []);

  const { title, range: { from, to }, item, records } = value;
  const id = item?.sessionId ?? "";
  const list = useStudyLogRead(item || records ? "" : rangeKey(from, to), generation,
    active => studyRecords(port, { from, to }, false, active));
  const detail = useStudyLogRead(id, generation, () => port.detail(id));
  const rows = records ?? list.data;
  return <dialog ref={dialog} className="study-log-dialog" aria-labelledby={heading} onCancel={event => {
    event.preventDefault(); close();
  }}>
    <header className="study-log-heading">
      <h2 id={heading}>{item?.title ?? title}</h2>
      <button autoFocus type="button" aria-label="닫기" onClick={close}><X size={17} /></button>
    </header>
    <p className="study-log-status">{period({ from, to })}</p>
    {item ? (detail.data ? <>
      <p>선택 기간 {duration(item.sliceSeconds)} · 세션 전체 {duration(detail.data.effectiveSeconds)}</p>
      {detail.data.summary.summary && <p className="study-log-summary">{detail.data.summary.summary}</p>}
      {!!detail.data.summary.topics.length && <p>주제 · {detail.data.summary.topics.join(", ")}</p>}
      {detail.data.summary.nextStudyPoint && <p>다음 학습 · {detail.data.summary.nextStudyPoint}</p>}
      {title !== "학습 내역" && <button type="button" onClick={() => change({ ...value, item: undefined })}>목록으로</button>}
    </> : <ReadStatus label="학습 상세" {...detail} />) : rows ? <>
      {!records && <p>합계 {duration(rows.reduce((total, row) => total + row.sliceSeconds, 0))}</p>}
      <Records rows={rows} open={row => change({ ...value, item: row })} />
    </> : <ReadStatus label="학습 기록" {...list} />}
  </dialog>;
}

export function StudyFlow({ owner }: { owner: string }) {
  const port = useMemo(() => learningPort(owner), [owner]);
  const shell = useGlobalTabs();
  const [today, setToday] = useState(kstDate);
  const [choice, setChoice] = useRouteState<string | null>("study-log-date:" + owner, null);
  const [expanded, setExpanded] = useState(false);
  const [dialog, setDialog] = useState<Drilldown | null>(null);
  const [generation, setGeneration] = useState(0);
  const detailsId = useId();
  useEffect(() => {
    const refresh = () => {
      if (document.visibilityState === "hidden") return;
      setToday(kstDate());
      setGeneration(current => current + 1);
    };
    const timer = window.setInterval(refresh, 30000);
    window.addEventListener("focus", refresh);
    document.addEventListener("visibilitychange", refresh);
    return () => {
      window.clearInterval(timer);
      window.removeEventListener("focus", refresh);
      document.removeEventListener("visibilitychange", refresh);
    };
  }, []);

  const selected = choice && choice < today ? choice : today;
  const select = (date: string) => {
    if (validHistoryDate(date) && date <= today) setChoice(date === today ? null : date);
  };
  const ranges = studyRanges(selected, today);
  const { stats: { from: statsFrom, to: statsTo }, week: { from: weekFrom, to }, day } = ranges;
  const stats = useStudyLogRead(rangeKey(statsFrom, statsTo), generation, () => port.rangeStats(statsFrom, statsTo));
  const dayRows = useStudyLogRead(rangeKey(selected, to), generation,
    active => studyRecords(port, { from: selected, to }, false, active));
  const topics = useStudyLogRead(rangeKey(weekFrom, to), generation,
    active => studyRecords(port, { from: weekFrom, to }, true, active));
  const progress = stats.data && weeklyProgress(stats.data.daily, selected, today);
  const ranked = topics.data && topicRanking(topics.data);
  const cards = [
    { id: "day", title: selected === today ? "오늘 공부" : "선택일 공부", range: day },
    { id: "week", title: weekFrom === studyRanges(today, today).week.from ? "이번 주 누적" : "선택 주 누적", range: ranges.week },
    { id: "previous", title: "직전 주 전체", range: ranges.previous },
  ] as const;
  const historyHref = "/study?" + new URLSearchParams({ tab: "history", historyDate: selected });
  const weekNext = moveStudyDate(selected, 7, today);

  return <aside className="study-log-flow" aria-label="공부 흐름">
    <header className="study-log-heading">
      <h2>공부 흐름</h2>
      <div className="study-log-tools">
        <button type="button" aria-label="하루 전" disabled={selected === FIRST_LOG_DATE}
          onClick={() => select(moveStudyDate(selected, -1, today))}><ChevronLeft size={16} /></button>
        <input type="date" aria-label="공부 기준일" value={selected} max={today} min={FIRST_LOG_DATE}
          onChange={event => select(event.target.value)} />
        <button type="button" aria-label="하루 뒤" disabled={selected === today}
          onClick={() => select(moveStudyDate(selected, 1, today))}><ChevronRight size={16} /></button>
        <button type="button" onClick={() => select(today)}>오늘</button>
      </div>
    </header>
    <div className="study-log-totals">
      {cards.map(({ id, title, range }) => <button key={id} type="button"
        onClick={() => setDialog({ title, range })} disabled={!progress}
        title={progress ? duration(progress[id]) : undefined}>
        <span>{title}</span><strong>{progress ? studyDuration(progress[id]) : "—"}</strong>
        <small>{shortDate(range.from)}{id !== "day" && " ~ " + shortDate(addDays(range.to, -1))}</small>
      </button>)}
    </div>
    {progress ? <div className="study-log-comparison">
      <span>직전 주 같은 기간 대비</span>
      <strong title={duration(Math.abs(progress.difference))}>
        {progress.difference === 0 ? "차이 없음" :
          (progress.difference > 0 ? "+" : "−") + studyDuration(Math.abs(progress.difference))}
      </strong>
    </div> : <ReadStatus label="공부 시간" {...stats} />}

    <button type="button" className="study-log-expand" aria-expanded={expanded} aria-controls={detailsId}
      onClick={() => setExpanded(!expanded)}>{expanded ? "공부 흐름 접기" : "주간 체크 · 주제 · 내역 보기"}</button>
    <div id={detailsId} className="study-log-extra" data-expanded={expanded}>
      <section className="study-log-box" aria-label="주간 공부 체크">
        <div className="study-log-heading">
          <h3>주간 공부 체크</h3>
          <div className="study-log-tools">
            <button type="button" aria-label="직전 주" disabled={selected === FIRST_LOG_DATE}
              onClick={() => select(moveStudyDate(selected, -7, today))}><ChevronLeft size={15} /></button>
            <span>{shortDate(weekFrom)} ~ {shortDate(addDays(weekFrom, 6))}</span>
            <button type="button" aria-label="다음 주" disabled={weekNext === selected}
              onClick={() => select(weekNext)}><ChevronRight size={15} /></button>
          </div>
        </div>
        {progress && <>
          <div className="study-log-legend"><span>선택 주</span><span>직전 주</span></div>
          <div className="study-log-week">
            {progress.days.map(({ date, weekday, state, seconds, previousSeconds }) => <button key={date} type="button"
              data-state={state} disabled={state === "future"} aria-pressed={selected === date}
              aria-label={`${date} ${weekday}요일 · ${dayLabels[state][1]} · 선택 주 ${duration(seconds)} · 직전 주 ${duration(previousSeconds)}`}
              onClick={() => select(date)}>
              <span>{weekday}<small>{shortDate(date)}</small></span>
              <span className="study-log-mark" aria-hidden="true">{dayLabels[state][0]}</span>
              <span className="study-log-bars" aria-hidden="true">
                <i style={{ height: `${seconds / progress.max * 100}%` }} />
                <i style={{ height: `${previousSeconds / progress.max * 100}%` }} />
              </span>
              <small>{state === "future" ? "—" : studyDuration(seconds)}</small>
            </button>)}
          </div>
        </>}
      </section>
      <section className="study-log-box">
        <h3>주간 핵심 주제</h3>
        {ranked ? (ranked.length ? <ul className="study-log-records">
          {ranked.map(topic => <li key={topic.name}><button type="button"
            onClick={() => setDialog({ title: topic.name, range: ranges.week, records: topic.records })}>
            <span>{topic.name}</span><b>{topic.records.length}회</b><ChevronRight size={15} aria-hidden="true" />
          </button></li>)}
        </ul> : <p className="study-log-status">기록된 주제가 없습니다.</p>) : <ReadStatus label="주간 주제" {...topics} />}
      </section>
      <section className="study-log-box">
        <div className="study-log-heading">
          <h3>{shortDate(selected)} 학습 내역</h3>
          <Link href={historyHref} onClick={event => {
            if (!shell || event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
            event.preventDefault();
            shell.navigate(historyHref);
          }}>학습 기록 보기 <ChevronRight size={14} aria-hidden="true" /></Link>
        </div>
        {dayRows.data ? <Records rows={dayRows.data} open={item => setDialog({ title: "학습 내역", range: day, item })} /> :
          <ReadStatus label="학습 내역" {...dayRows} />}
      </section>
    </div>
    {dialog && <StudyDialog value={dialog} port={port} generation={generation} change={setDialog} close={() => setDialog(null)} />}
  </aside>;
}
