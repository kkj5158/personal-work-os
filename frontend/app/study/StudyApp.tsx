"use client";

import "./study.css";
import { useEffect, useState } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import { ArrowUpRight, CalendarDays, Map, NotebookPen } from "lucide-react";
import { SharedSidebar } from "@/components/Sidebar";
import { useGlobalTabs } from "@/components/GlobalTabs";
import { useRouteState } from "@/components/RouteState";
import { apiClient } from "@/lib/api/client";
import { addDays, kstDate } from "@/lib/study/model";
import { duration } from "@/lib/study/learning";
import { validHistoryDate } from "@/lib/study/studyLog";
import { LearningChart, LearningDay, useLearningHistory } from "./LearningHistory";
import { StudyLog } from "./StudyLog";

const tabs = [
  { id: "map", label: "스터디맵", Icon: Map },
  { id: "history", label: "학습 기록", Icon: CalendarDays },
  { id: "log", label: "스터디 LOG", Icon: NotebookPen },
] as const;

function History({ owner, initialDate }: { owner: string; initialDate?: string }) {
  const savedMonth = useRouteState("study-history-month", kstDate().slice(0, 7));
  const savedDate = useRouteState("study-history-date", kstDate());
  const linkedMonth = useState(initialDate?.slice(0, 7) ?? "");
  const linkedDate = useState(initialDate ?? "");
  const [month, setMonth] = initialDate ? linkedMonth : savedMonth;
  const [selected, setSelected] = initialDate ? linkedDate : savedDate;
  const history = useLearningHistory(owner, month);
  const first = month + "-01";
  const days = new Date(first + "T00:00:00Z");
  days.setUTCMonth(days.getUTCMonth() + 1, 0);
  const offset = (new Date(first + "T00:00:00Z").getUTCDay() + 6) % 7;
  return <>
    <LearningChart history={history} selected={selected} select={setSelected} />
    <div className="study-history-layout">
      <section className="study-panel">
        <div className="study-toolbar"><h2>학습 달력</h2>
          <label>월<input type="month" aria-label="기록 월" value={month} onChange={event => {
            const next = event.target.value;
            if (!next) return;
            setMonth(next);
            if (!selected.startsWith(next + "-")) setSelected(kstDate().startsWith(next + "-") ? kstDate() : next + "-01");
          }} /></label>
        </div>
        <div className="study-calendar">
          {["월", "화", "수", "목", "금", "토", "일"].map(day => <span className="study-calendar-day" key={day}>{day}</span>)}
          {Array.from({ length: offset }, (_, index) => <span key={index} />)}
          {Array.from({ length: days.getUTCDate() }, (_, index) => {
            const date = addDays(first, index), row = history.data?.stats.daily.find(day => day.date === date);
            return <button key={date} aria-label={date} aria-pressed={selected === date} onClick={() => setSelected(date)}>
              <b>{index + 1}</b>{!!row?.sessionCount && <span>{duration(row.effectiveSeconds)}</span>}
            </button>;
          })}
        </div>
      </section>
      <section className="study-panel"><h2>{selected}</h2><LearningDay key={selected} history={history} date={selected} /></section>
    </div>
  </>;
}

export default function StudyApp() {
  const params = useSearchParams(), router = useRouter(), shell = useGlobalTabs();
  const tab = tabs.find(item => item.id === params.get("tab")) ?? tabs[0];
  const [identity, setIdentity] = useState<{ ownerId?: string; error?: string }>({});
  const [retry, setRetry] = useState(0);
  const linkedDate = params.get("historyDate");
  const initialDate = tab.id === "history" && validHistoryDate(linkedDate) && linkedDate <= kstDate() ? linkedDate : undefined;
  const oldMode = params.has("mode");
  const oldTab = params.has("tab") && !tabs.some(item => item.id === params.get("tab"));
  useEffect(() => { if (oldMode || oldTab) router.replace("/study"); }, [oldMode, oldTab, router]);
  useEffect(() => {
    if (tab.id === "map") return;
    const controller = new AbortController();
    apiClient.get<{ ownerId: string }>("/api/study/identity", controller.signal).then(setIdentity).catch(error => {
      if (!controller.signal.aborted) setIdentity({ error: error.message });
    });
    return () => controller.abort();
  }, [tab.id, retry]);

  const returnTo = tab.id === "map" ? "/study" : "/study?" + new URLSearchParams(params.toString());
  const mapHref = "/study/map?" + new URLSearchParams({ from: returnTo });
  const items = tabs.map(({ id, label, Icon }) => {
    const destination = id === "map" ? mapHref : "/study?tab=" + id;
    return { label, icon: Icon, active: id === tab.id, destination, action: () => {
      if (id === "map") router.push(destination);
      else if (shell) shell.navigate(destination);
      else router.push(destination);
    } };
  });

  return <div className="study-shell">
    <SharedSidebar system="STUDY" groups={[{ section: "LEARN", items }]} />
    <div className="study-main">
      {tab.id === "log"
        ? <header className="study-header study-log-header log-entry-domain-header"><h1>{tab.label}</h1><span id="log-entry-header-slot" /></header>
        : <header className="study-header"><div><h1>{tab.label}</h1></div></header>}
      <section className="study-content">
        {tab.id === "map" && <div className="study-panel">
          <h2>주제와 학습 질문</h2>
          <p>지도에서 문서와 자료를 이어서 정리하고, 오르빗이 제안한 초안을 검토하세요.</p>
          <button className="study-primary" onClick={() => router.push(mapHref)}>스터디맵 열기 <ArrowUpRight size={16} /></button>
        </div>}
        {tab.id === "log" && <StudyLog owner={identity.ownerId} demo={false} />}
        {tab.id === "history" && identity.ownerId && <History key={identity.ownerId + (initialDate ?? "")} owner={identity.ownerId} initialDate={initialDate} />}
        {tab.id !== "map" && !identity.ownerId && <p role="status">{identity.error ? <>{identity.error} <button onClick={() => setRetry(value => value + 1)}>다시 연결</button></> : "학습 저장소를 연결하는 중…"}</p>}
      </section>
    </div>
  </div>;
}
