"use client";

import { useEffect, useState } from "react";
import Link from "next/link";
import { isDietDate, today } from "@/lib/diet/model";
import { dailyNotesApi, type DailyNote } from "@/lib/diet/dailyNote";
import type { DietStore } from "@/lib/diet/types";
import { LogPhotoSourceContext } from "@/lib/log/scope";
import LogApp from "../blog/LogApp";
import { ChecklistRecordSection } from "./ChecklistRecord";
import { RecordSection } from "./Record";
import "./diet-log.css";

export default function DietLog({ store, initialDate }: { store: DietStore; initialDate?: string }) {
  const [selection, setSelection] = useState(() => ({ initialDate, date: initialDate ?? today() }));
  const date = selection.initialDate === initialDate ? selection.date : initialDate ?? today();
  const setDate = (date: string) => setSelection({ initialDate, date });
  const [legacy, setLegacy] = useState<DailyNote | null>(null);
  const [error, setError] = useState("");
  useEffect(() => {
    let active = true;
    dailyNotesApi.get(date).then(note => {
      if (active) { setLegacy(note); setError(""); }
    }).catch(() => { if (active) setError("기존 노트의 본문을 불러오지 못했습니다."); });
    return () => { active = false; };
  }, [date]);

  return <section>
    <header className="diet-heading log-entry-domain-header"><h1>다이어트 LOG</h1><span id="log-entry-header-slot" /></header>
    <div className="diet-log-layout">
      <div className="diet-log-feed">
        <LogPhotoSourceContext.Provider value="diet">
          <LogApp scope="diet" />
        </LogPhotoSourceContext.Provider>
      </div>
      <aside className="diet-log-day" aria-label="선택한 날짜의 다이어트 기록">
        <div className="diet-toolbar">
          <input aria-label="LOG 기준 날짜" type="date" value={date} onChange={event => {
            if (isDietDate(event.target.value)) setDate(event.target.value);
          }}/>
          <button onClick={() => setDate(today())}>오늘</button>
        </div>
        <ChecklistRecordSection key={"check:" + date} store={store} initialDate={date} embedded/>
        <Link href={"/diet/checklist?date=" + date}>체크리스트 관리</Link>
        <RecordSection key={"measure:" + date} store={store} kind="records" initialDate={date} embedded/>
        <Link href={"/diet/record?date=" + date}>측정 기록 관리</Link>
        {legacy?.date === date && legacy.content && <details>
          <summary>기존 다이어트 노트</summary>
          <p className="diet-legacy-note">{legacy.content}</p>
        </details>}
        {error && <p role="alert">{error}</p>}
        <Link href={"/diet/note?date=" + date}>NOTE에서 기존 작성 내용과 첨부 보기</Link>
      </aside>
    </div>
  </section>;
}
