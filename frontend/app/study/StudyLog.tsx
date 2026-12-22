"use client";

import LogApp from "../blog/LogApp";
import { StudyFlow } from "./StudyFlow";
import "./study-log.css";

const preserveInlineEditOn = (target: EventTarget | null) =>
  target instanceof Element && !!target.closest(".study-log-flow");

export function StudyLog({ owner, demo }: { owner?: string; demo: boolean }) {
  if (demo) return <p className="study-notice">공개 샘플에서는 개인 LOG와 공부 기록을 볼 수 없습니다.</p>;
  return <section className="study-log" aria-label="스터디 LOG">
    <div className="study-log-layout">
      <div className="study-log-feed">
        <LogApp embedded requireSharedJournal preserveInlineEditOn={preserveInlineEditOn} />
      </div>
      {owner ? <StudyFlow key={owner} owner={owner} /> :
        <aside className="study-notice" aria-label="공부 흐름">학습 저장소에 연결되면 공부 기록을 볼 수 있습니다.</aside>}
    </div>
  </section>;
}
