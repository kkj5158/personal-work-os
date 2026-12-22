import { Suspense } from "react";
import type { Metadata } from "next";
import { WorkJournal } from "./WorkJournal";

export const metadata: Metadata = { title: "근무 LOG | Personal OS" };

export default function WorkJournalPage() {
  return <Suspense fallback={<p role="status">근무 LOG를 불러오는 중…</p>}><WorkJournal /></Suspense>;
}
