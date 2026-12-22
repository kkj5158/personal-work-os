"use client";

import LogApp from "../blog/LogApp";
import { MoneyLogSpending } from "./MoneyLogSpending";
import "./money-log.css";

const preserveInlineEditOn = (target: EventTarget | null) =>
  target instanceof Element && !!target.closest(".money-log-spending");

export function MoneyLog() {
  return <section className="money-log" aria-label="가계부 LOG">
    <div className="money-log-layout">
      <div className="money-log-feed"><LogApp embedded requireSharedJournal preserveInlineEditOn={preserveInlineEditOn} /></div>
      <MoneyLogSpending />
    </div>
  </section>;
}
