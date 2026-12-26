import { apiClient } from "@/lib/api/client";

export type Node = {
  id: string; title: string; body: string; summary: string; version: number;
  parentId: string | null; archived: boolean; referenceIds: string[]; sessionIds?: string[];
};
export type Position = { id: string; x: number; y: number; version: number; collapsed: boolean };
export type Relation = { id: string; sourceId: string; targetId: string; label: string; version: number; removed: boolean };
export type RelationEdit = { id: string; expectedVersion: number } & (
  { operation: "create"; sourceId: string; targetId: string; label: string } |
  { operation: "rename"; label: string } | { operation: "remove" | "restore" }
);
export type Reference = { id: string; title: string; memo: string; url?: string; assetId?: string; materialId?: string };
export type CoachVersion = { version: number; prompt: string; createdAt: string };
export type Change = Partial<Pick<Node, "title" | "body" | "summary" | "parentId">> & {
  id: string; kind: "ADD" | "UPDATE" | "MOVE" | "ARCHIVE" | "KEEP"; baseVersion: number; before?: Node;
};
export type DraftSummary = { id: string; revision: number; state: "OPEN" | "HELD" | "APPLIED"; updatedAt: string };
export type Draft = DraftSummary & {
  changes: Change[]; note: string; href: string;
  history: { revision: number; actor: string; createdAt: string }[];
};
export type MapData = {
  mapId: string; ownerId: string; revision: number; nodes: Record<string, Node>;
  positions: Record<string, Position>; references: Record<string, Reference>;
  coach: CoachVersion[]; drafts: DraftSummary[];
  relationsEnabled?: boolean; edges?: Record<string, Relation>;
};
export type LibraryData = {
  materials: { id: string; title: string; domain: string; scope: string }[];
  assets: { id: string; name?: string; displayName?: string; materialId?: string }[];
  coachPrompt: string;
};
export type Application = { id: string; draftId: string; revision: number; appliedAt: string; undone: boolean };
const root = "/api/study/map";
const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/;
export const realId = (value: string | null) => value && uuid.test(value) ? value : "";

export const fetchMap = (signal?: AbortSignal) => apiClient.get<MapData>(root, signal);
export function mapRequest<T>(owner: string, path: string, method = "GET", body?: unknown, signal?: AbortSignal) {
  return apiClient.scoped<T>(owner, root + path, method, body, signal, false);
}
export const readDraft = (owner: string, id: string, signal?: AbortSignal) => mapRequest<Draft>(owner, "/drafts/" + id, "GET", undefined, signal);
export const command = <T>(owner: string, action: string, data: unknown) => mapRequest<T>(owner, "/commands/" + action, "POST", data);
export function allowedUrl(value: string | undefined) {
  if (!value) return undefined;
  try {
    const url = new URL(value);
    return ["https:", "http:"].includes(url.protocol) && !url.username && !url.password ? url.href : undefined;
  } catch { return undefined; }
}
export function withProposal(nodes: Record<string, Node>, changes: Change[]) {
  const result = Object.fromEntries(Object.entries(nodes).filter(([, node]) => !node.archived));
  for (const { kind, id, title, body, summary, parentId } of changes) {
    if (kind === "KEEP") continue;
    const node = result[id];
    result[id] = {
      id, title: title ?? node?.title ?? "", body: body ?? node?.body ?? "", summary: summary ?? node?.summary ?? "",
      parentId: parentId === undefined ? node?.parentId ?? null : parentId,
      version: node?.version ?? 0, referenceIds: node?.referenceIds ?? [], archived: kind === "ARCHIVE",
    };
  }
  return result;
}
export const kindLabel: Record<Change["kind"], string> = { ADD: "추가", UPDATE: "수정", MOVE: "이동", ARCHIVE: "제외", KEEP: "원본 유지" };
export async function copyText(value: string) { await navigator.clipboard.writeText(value); }
