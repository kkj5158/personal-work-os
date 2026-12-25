import { Suspense } from "react";
import type { Metadata } from "next";
import StudyMap from "./StudyMap";

export const metadata: Metadata = { title: "스터디맵" };

export default function Page() {
  return <Suspense fallback={<p role="status">스터디맵을 불러오는 중…</p>}><StudyMap /></Suspense>;
}
