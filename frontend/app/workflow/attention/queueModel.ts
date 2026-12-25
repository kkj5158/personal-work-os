
export const queuePath = "/api/workflow/work-queue";
export const statuses = {
  ACTIVE: "진행 중", QUESTION: "응답 대기", APPROVAL: "승인 대기", ERROR: "오류",
  REVIEW: "확인 대기", WAITING: "대기", DONE: "완료", HOLD: "보류",
} as const;
export const stages = {
  PLAN: "기획", RESEARCH: "조사", DESIGN: "설계", IMPLEMENT: "구현", BUILD: "구축", VERIFY: "검증", DEPLOY: "배포",
} as const;
export const actors = { CHATGPT: "ChatGPT", CODEX: "Codex", HUMAN: "사용자" } as const;
export const reportFields = { request: "요청", work: "수행한 일", result: "결과", evidence: "검증 근거", remaining: "남은 일" };
export const actionNames: Record<string, string> = {
  START: "접수", LINK: "원본 연결", PROGRESS: "진행 보고", VERIFY: "검증", RESULT: "결과 보고",
  QUESTION: "질문", APPROVAL: "승인 요청", FAILED: "오류 보고", RESUMED: "재개", RECOVERING: "복구 중",
  EDIT: "업무 수정", CHECK: "체크리스트 수정", STATUS: "상태 변경", MERGE: "병합", SPLIT: "분리",
  MEMO: "메모 저장", LINKS: "자료 수정", PIN: "고정 변경", TRASH: "휴지통 이동", RESTORE: "복구", WAIT: "대기",
};
export type Status = keyof typeof statuses;
export type Stage = keyof typeof stages;
export type Actor = keyof typeof actors;
export type Item = { name: string; state: "OPEN" | "DONE" | "FAILED" | "EXCLUDED" | "CANCELLED"; proof?: string; checkedBy?: string };
export type Card = {
  goalId: string; displayId: string; title: string; description?: string; fact?: string; projectId?: string;
  stage: Stage; status: Status; actor: Actor; revision: number; availability: "ACTIVE" | "TRASH";
  pinned: boolean; pinOrder: number; progress: number | null; total: number; done: number; createdAt: string; updatedAt: string;
  intervention?: { kind: Status; fact: string; key?: string };
};
export type Detail = Card & {
  checklist: Record<string, Item>;
  interventions?: Record<string, { kind: Status; fact: string; key: string }>;
  report: Partial<Record<keyof typeof reportFields, string>>;
  sources: { actor: Actor; url?: string }[];
  links: { label: string; url: string }[];
  history: { id: string; actor: Actor; action: string; fact?: string; createdAt: string }[];
  memo?: string;
};
export type QueueStatus = {
  online: boolean;
  hosted?: boolean;
  receipts: { goalId: string; displayId: string; waiting: number; rejected: number; createdAt: string }[];
};
export type Write = { route: "relay" | "events"; body: Record<string, unknown> };
export type Project = { id: string; title: string };
export const ordered = Object.keys(statuses) as Status[];
export const needsAttention = new Set<Status>(["QUESTION", "APPROVAL", "ERROR", "REVIEW"]);
export const filtersInitial = { search: "", project: "", status: "", actor: "", stage: "", days: "", attention: false };
const dateFormatter = new Intl.DateTimeFormat("ko-KR", {
  dateStyle: "short", timeStyle: "short", timeZone: "Asia/Seoul",
});
export const dateLabel = (date: string) => dateFormatter.format(new Date(date));
export const progressLabel = (card: Card) => card.progress === null ? "산정 전" : `${card.progress}% · ${card.done}/${card.total}`;
export const projectLabel = (projects: Project[], id?: string) =>
  id ? projects.find(project => project.id === id)?.title ?? "프로젝트" : "프로젝트 없음";

export function sortCards(cards: Card[], sort: string) {
  return [...cards].sort((a, b) => {
    const pins = Number(b.pinned) - Number(a.pinned) || (a.pinned && b.pinned ? a.pinOrder - b.pinOrder : 0);
    if (pins) return pins;
    switch (sort) {
      case "created": return b.createdAt.localeCompare(a.createdAt);
      case "oldest": return a.createdAt.localeCompare(b.createdAt);
      case "low": return (a.progress ?? 101) - (b.progress ?? 101);
      case "high": return (b.progress ?? -1) - (a.progress ?? -1);
      case "attention": return Number(needsAttention.has(b.status)) - Number(needsAttention.has(a.status))
        || ordered.indexOf(a.status) - ordered.indexOf(b.status);
      default: return b.updatedAt.localeCompare(a.updatedAt);
    }
  });
}
