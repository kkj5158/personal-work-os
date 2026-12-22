"use client";

import React from "react";
import LogApp from "../../blog/LogApp";
import { WorkStatusPanel } from "./WorkStatusPanel";
import "./work-journal.css";

const preserveInlineEditOn = (target: EventTarget | null) =>
  target instanceof Element && !!target.closest("[data-work-journal-controls]");

export function WorkJournal() {
  return <section className="work-journal" aria-label="근무 LOG">
    <div className="work-journal-layout">
      <div className="work-journal-feed">
        <LogApp embedded requireSharedJournal preserveInlineEditOn={preserveInlineEditOn} />
      </div>
      <WorkStatusPanel />
    </div>
  </section>;
}
