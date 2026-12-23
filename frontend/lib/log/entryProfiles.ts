export const LOG_ENTRIES = [
  ["BLOG", "일상 LOG", "/blog"],
  ["DIET", "다이어트 LOG", "/diet/log"],
  ["MONEY", "가계부 LOG", "/money/log"],
  ["STUDY", "스터디 LOG", "/study?tab=log"],
  ["WORK", "근무 LOG", "/worklog/log"],
  ["TRAINING", "운동 LOG", "/training/log"],
] as const;

export type LogEntryKey = typeof LOG_ENTRIES[number][0];
export type EntrySelections = Partial<Record<LogEntryKey, string | null>>;
export type EntryProfiles = {
  ownerId: string;
  revision: number;
  selections: EntrySelections;
};

export function logEntryForRoute(href: string): LogEntryKey | undefined {
  const url = new URL(href, "https://orbit.local");
  const path = url.pathname.replace(/\/$/, "");
  if (path === "/training") return "TRAINING";
  if (path === "/study") return url.searchParams.get("tab") === "log" && url.searchParams.get("demo") !== "1"
    ? "STUDY" : undefined;
  return LOG_ENTRIES.find(([, , route]) => route === path)?.[0];
}

export function logEntryChanges(base: EntrySelections, draft: EntrySelections): EntrySelections {
  const changes: EntrySelections = {};
  for (const [key] of LOG_ENTRIES) {
    if ((draft[key] ?? null) !== (base[key] ?? null)) changes[key] = draft[key] ?? null;
  }
  return changes;
}

export function logLink(params: Pick<URLSearchParams, "get">) {
  const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
  const profileId = params.get("profileId");
  const postId = params.get("postId");
  return {
    profileId: profileId && uuid.test(profileId) ? profileId.toLowerCase() : null,
    postId: postId && uuid.test(postId) ? postId.toLowerCase() : null,
  };
}

export function selectLogProfile(
  profiles: readonly {id: string}[],
  candidates: readonly (string | null | undefined)[],
) {
  return candidates.find(id => profiles.some(profile => profile.id === id)) ?? profiles[0]?.id ?? null;
}
