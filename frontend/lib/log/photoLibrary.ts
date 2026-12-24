import { apiClient } from "@/lib/api/client";
import { fileError } from "./attachments";

export type Source = "daily" | "diet";
export type LibraryItem = {
  source: Source;
  id: string;
  date: string;
  time: string;
};
export type LocalItem = { source: "pc"; file: File };
export type Pick = LibraryItem | LocalItem;
export type LibraryPage = { items: LibraryItem[]; older: string | null };
export const pickKey = (p: Pick) =>
  p.source === "pc"
    ? JSON.stringify([
        p.file.name,
        p.file.size,
        p.file.lastModified,
        p.file.type,
      ])
    : p.source + ":" + p.id;

export function toggleGroup(current: Pick[], group: Pick[], available: number) {
  const unique = new Map(group.map((item) => [pickKey(item), item]));
  const existing = new Set(current.map(pickKey));
  const add = [...unique].flatMap(([key, item]) => existing.has(key) ? [] : [item]);
  if (!add.length) return current.filter((p) => !unique.has(pickKey(p)));
  if (current.length + add.length > available)
    throw Error("추가 가능한 사진은 " + available + "장입니다.");
  return [...current, ...add];
}

export function addLocal(
  current: Pick[],
  files: File[],
  available: number,
  maxBytes: number,
) {
  const next = [...current],
    seen = new Set(next.map(pickKey));
  for (const file of files) {
    const problem = fileError(file, maxBytes);
    if (problem) throw Error(problem);
    const item: LocalItem = { source: "pc", file };
    if (!seen.has(pickKey(item))) next.push(item);
    seen.add(pickKey(item));
  }
  if (next.length > available)
    throw Error("추가 가능한 사진은 " + available + "장입니다.");
  return next;
}

type DietRow = {
  clientMediaId: string;
  capturedAt: string;
  offsetMinutes: number;
  capturedDate: string;
  imageRef: string | null;
  deletedAt: string | null;
  purgeRequested: boolean;
  purgedAt: string | null;
};
export function dietItems(rows: DietRow[]): LibraryItem[] {
  return rows
    .filter(
      (x) => x.imageRef && !x.deletedAt && !x.purgedAt && !x.purgeRequested &&
        Number.isFinite(Date.parse(x.capturedAt) + x.offsetMinutes * 60000),
    )
    .map((x) => ({
      source: "diet",
      id: x.clientMediaId,
      date: x.capturedDate,
      time: new Date(Date.parse(x.capturedAt) + x.offsetMinutes * 60000)
        .toISOString()
        .slice(11, 19),
    }));
}
export function groupPhotos(items: LibraryItem[], through: string) {
  const unique = new Map(items.map((x) => [pickKey(x), x]));
  const sorted = [...unique.values()]
    .filter((p) => !through || p.date <= through)
    .sort(
      (a, b) =>
        (b.date + b.time).localeCompare(a.date + a.time) ||
        pickKey(a).localeCompare(pickKey(b)),
    );
  const groups = new Map<string, LibraryItem[]>();
  for (const p of sorted) {
    if (!groups.has(p.date)) groups.set(p.date, []);
    groups.get(p.date)!.push(p);
  }
  return [...groups.entries()];
}
async function daily(
  owner: string,
  signal: AbortSignal,
  params?: URLSearchParams,
) {
  const response = await fetch(
    "/api/log-camera/daily" + (params ? "?" + params : ""),
    {
      signal,
      cache: "no-store",
      redirect: "error",
      headers: { "X-Log-Owner": owner },
    },
  );
  if (!response.ok)
    throw Error(
      response.status === 503
        ? "일상 카메라 연결 설정이 필요합니다."
        : "일상 갤러리에 연결할 수 없습니다.",
    );
  return response;
}
export async function loadLibrary(
  owner: string,
  source: Source,
  signal: AbortSignal,
  through: string,
  older: string,
): Promise<LibraryPage> {
  if (source === "daily") {
    return (await daily(owner, signal, new URLSearchParams({ through, older }))).json();
  }
  const params = new URLSearchParams();
  if (through) params.set("through", through);
  if (older) params.set("older", older);
  const page = await apiClient.scopedRead<{ items: DietRow[]; older: string | null }>(
    owner, "/api/diet/camera-media/picker?" + params, signal,
  );
  return { items: dietItems(page.items), older: page.older };
}
export async function photoBlob(
  owner: string,
  p: LibraryItem,
  small: boolean,
  signal: AbortSignal,
) {
  const data =
    p.source === "daily"
      ? await (
          await daily(
            owner,
            signal,
            new URLSearchParams({ id: p.id, view: small ? "thumb" : "image" }),
          )
        ).blob()
      : await apiClient.scopedBlob(
          "/api/diet/camera-media/" +
            encodeURIComponent(p.id) +
            (small ? "/thumbnail?edge=400" : "/image"),
          owner,
          signal,
        );
  if (
    !data.size ||
    !["image/jpeg", "image/png", "image/webp"].includes(data.type)
  )
    throw Error("사진을 읽지 못했습니다.");
  return data;
}
export async function resolvePicks(
  owner: string,
  items: Pick[],
  signal: AbortSignal,
  maxBytes: number,
) {
  const files: File[] = [];
  for (const item of items) {
    signal.throwIfAborted();
    if (item.source === "pc") {
      files.push(item.file);
      continue;
    }
    const blob = await photoBlob(owner, item, false, signal);
    const file = new File([blob], item.source + "-" + item.id + ".jpg", {
      type: blob.type,
      lastModified: 0,
    });
    const problem = fileError(file, maxBytes);
    if (problem) throw Error(problem);
    files.push(file);
  }
  signal.throwIfAborted();
  return files;
}
