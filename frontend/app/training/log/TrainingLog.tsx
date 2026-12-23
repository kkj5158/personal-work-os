"use client";

import { NotebookPen } from "lucide-react";
import { useGlobalTabs } from "@/components/GlobalTabs";
import { SharedSidebar } from "@/components/Sidebar";
import LogApp from "../../blog/LogApp";

const destination = "/training/log";

function TrainingPlaceholder() {
  return <aside className="training-placeholder">업데이트 예정</aside>;
}

export function TrainingLog() {
  const shell = useGlobalTabs();
  return <div className="training-shell">
    <SharedSidebar system="TRAINING SYS" groups={[{ section: "", items: [{
      label: "운동 LOG", icon: NotebookPen, active: true, destination,
      action: () => shell?.navigate(destination),
    }] }]} />
    <section className="training-content" aria-labelledby="training-title">
      <header className="training-heading log-entry-domain-header">
        <h1 id="training-title">운동 LOG</h1>
        <span id="log-entry-header-slot" />
      </header>
      <div className="training-layout">
        <div className="training-feed"><LogApp embedded requireSharedJournal /></div>
        <TrainingPlaceholder />
      </div>
    </section>
  </div>;
}
