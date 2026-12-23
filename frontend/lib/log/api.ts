import { apiClient, ApiError } from "@/lib/api/client";
import { createSupabaseBrowserClient } from "@/lib/supabase/client";
import { isAuthRequired } from "@/lib/supabase/env";
import { validateImage, type UploadPhase } from "./attachments";
import { publishEntityChange, subscribeEntityChanges } from "@/lib/windowSync";
import { selectLogProfile, type EntryProfiles, type EntrySelections } from "./entryProfiles";

export type Profile = {
  id: string;
  name: string;
  handle: string;
  bio: string;
  avatar: string | null;
  revision: number;
};
export type Reply = {
  id: string;
  text: string;
  createdAt: number;
  updatedAt: number | null;
  revision: number;
};
export type Post = {
  id: string;
  text: string;
  images: string[];
  createdAt: number;
  updatedAt: number | null;
  revision: number;
  liked: boolean;
  saved: boolean;
  pinned: boolean;
  archived: boolean;
  repostedAt: number | null;
  dietOrigin?: boolean;
  replies: Reply[];
  replyCount: number;
};
export type Draft = { text: string; images: string[]; revision: number; parts?: string[] };
export type DraftPublish = {
  id: string;
  text: string;
  images: string[];
  draftRevision: number;
  parts?: string[];
};
export type PostGroup = { rootId: string; parts: Post[]; total: number; startOffset: number; nextOffset: number | null };
export type LogThread = {
  rootId: string;
  total?: number;
  nextOffset?: number | null;
  parts: Pick<Post, "id" | "text" | "createdAt" | "images">[];
};
export type ThreadAppend = { requestId: string; parts: string[] };
export type State = {
  ownerId: string;
  profiles: Profile[];
  activeProfileId: string | null;
  storageEnabled: boolean;
  maxImagesPerPost?: number;
  maxImageBytes?: number;
  sharedJournal?: boolean;
  profileOrderRevision?: number;
  entryProfiles?: EntryProfiles;
};
export type Stats = {
  posts: number;
  media: number;
  replies: number;
  liked: number;
  days: { day: string; count: number }[];
};
export type Feed = {
  posts: Post[];
  groups?: PostGroup[];
  replyEntries?: { reply: Reply; post: Post }[];
  nextOffset: number | null;
  total: number;
  stats: Stats;
};
export type LogScope = "blog" | "diet";
export const logBase = (scope: LogScope) => scope === "diet" ? "/api/diet/log" : "/api/log";
export const profilePath = (id: string, scope: LogScope = "blog") =>
  `${logBase(scope)}/profiles/${encodeURIComponent(id)}`;
export const logRequest = <T>(
  owner: string,
  path: string,
  method = "GET",
  body?: unknown,
  signal?: AbortSignal,
) => apiClient.scoped<T>(owner, path, method, body, signal);
export const loadState = (scope: LogScope = "blog", signal?: AbortSignal) => apiClient.get<State>(logBase(scope) + "/state", signal);
export const saveEntryProfiles = (preferences: EntryProfiles, changes: EntrySelections, scope: LogScope) =>
  logRequest<EntryProfiles>(preferences.ownerId, logBase(scope) + "/entry-profiles", "PATCH",
    { revision: preferences.revision, changes }, AbortSignal.timeout(12000));
const threadPath = (profile: string, post: string, scope: LogScope) =>
  `${profilePath(profile, scope)}/posts/${encodeURIComponent(post)}/thread`;
export const loadThread = (owner: string, profile: string, post: string, scope: LogScope, offset = 0) =>
  logRequest<LogThread>(owner, threadPath(profile, post, scope) + `?offset=${offset}`);
export const loadGroup = (owner: string, profile: string, post: string, offset: number, scope: LogScope, around = false) =>
  logRequest<PostGroup>(owner, `${profilePath(profile, scope)}/posts/${post}/group?offset=${offset}&around=${around}`);
export const saveProfileOrder = (state: State, orderedProfileIds: string[], scope: LogScope) =>
  logRequest<State>(state.ownerId, logBase(scope) + "/profiles/order", "PUT",
    { orderedProfileIds, revision: state.profileOrderRevision }, AbortSignal.timeout(12000));
export const appendThread = (owner: string, profile: string, root: string, body: ThreadAppend, scope: LogScope) =>
  logRequest<void>(owner, threadPath(profile, root, scope), "POST", body);
export const selectedProfile = (state: State | null) =>
  state?.profiles.find(profile => profile.id === state.activeProfileId) ?? state?.profiles[0];
const webProfileKey = (owner: string) => `pos.log.profile.${owner}`;
export function webLogSelection(state: State, requested?: string | null, entryProfile?: string | null): State {
  let previous: string | null = null;
  if (state.sharedJournal) {
    try { previous = window.sessionStorage.getItem(webProfileKey(state.ownerId)); } catch { /* browser storage unavailable */ }
  }
  const activeProfileId = selectLogProfile(state.profiles, [requested, entryProfile, previous, state.activeProfileId]);
  return { ...state, activeProfileId };
}
export function rememberWebLogSelection(state: State) {
  if (!state.sharedJournal) return;
  try {
    const key = webProfileKey(state.ownerId);
    if (state.activeProfileId) window.sessionStorage.setItem(key, state.activeProfileId);
    else window.sessionStorage.removeItem(key);
  } catch { /* the current view still has an in-memory selection */ }
}
export async function activateWebLogProfile(state: State, id: string, scope: LogScope) {
  if (!state.sharedJournal) return logRequest<State>(state.ownerId, `${profilePath(id, scope)}/active`, "PUT");
  if (!state.profiles.some(profile => profile.id === id)) throw new Error("프로필을 다시 불러와주세요.");
  return { ...state, activeProfileId: id };
}
const feedKey = (owner: string, profile: string) => `${owner}:${profile}`;
export const notifyLogFeed = (owner: string, profile: string) =>
  publishEntityChange({ entityType: "pos-log-feed", entityId: feedKey(owner, profile), revision: Date.now() });
export const subscribeLogFeed = (owner: string, profile: string, refresh: () => void) =>
  subscribeEntityChanges(event => {
    if (event.entityType === "pos-log-feed" && event.entityId === feedKey(owner, profile)) refresh();
  });
export const notifyProfileChange = (scope?: LogScope) =>
  publishEntityChange({ entityType: "pos-profile", entityId: scope ?? "shared", revision: Date.now() });
export const subscribeProfiles = (scope: LogScope, refresh: () => void) =>
  subscribeEntityChanges(event => {
    if (event.entityType === "pos-profile" && (event.entityId === "shared" || event.entityId === scope)) refresh();
  });

/** Callers retain the same create ID until BOTH acknowledgements arrive. A draft read failure is safely replayable. */
export async function publishDraft(
  owner: string,
  profile: string,
  payload: DraftPublish,
  scope: LogScope = "blog",
) {
  const base = profilePath(profile, scope);
  const post = await logRequest<Post>(owner, `${base}/posts`, "POST", payload);
  const draft = await logRequest<Draft>(owner, `${base}/draft`);
  return { post, draft };
}

export async function imageBlob(
  owner: string,
  profile: string,
  id: string,
  scope: LogScope = "blog",
): Promise<Blob> {
  const supabase = createSupabaseBrowserClient();
  const session = supabase
    ? (await supabase.auth.getSession()).data.session
    : null;
  if (isAuthRequired() && session?.user.id !== owner)
    throw new ApiError(401, "로그인 사용자가 바뀌었습니다.");
  const response = await fetch(
    `${process.env.NEXT_PUBLIC_API_BASE_URL ?? "http://localhost:8080"}${profilePath(profile, scope)}/images/${encodeURIComponent(id)}`,
    {
      headers: session
        ? { Authorization: `Bearer ${session.access_token}` }
        : {},
      cache: "no-store",
    },
  );
  if (!response.ok)
    throw new ApiError(response.status, "사진을 불러오지 못했습니다.");
  return response.blob();
}

export async function uploadImage(
  owner: string,
  profile: string,
  file: File,
  options: {
    id?: string;
    phase?: (phase: UploadPhase) => void;
    signal?: AbortSignal;
    maxBytes?: number;
    scope?: LogScope;
  } = {},
): Promise<string> {
  options.phase?.("validating");
  await validateImage(file, options.maxBytes);
  options.signal?.throwIfAborted();
  const sha256 = Array.from(
    new Uint8Array(
      await crypto.subtle.digest("SHA-256", await file.arrayBuffer()),
    ),
  )
    .map((x) => x.toString(16).padStart(2, "0"))
    .join("");
  const extension = {
    "image/png": "png",
    "image/jpeg": "jpg",
    "image/webp": "webp",
  }[file.type];
  const ticket = await logRequest<{
    id: string;
    url: string;
    headers: Record<string, string>;
    ready?: boolean;
  }>(owner, `${profilePath(profile, options.scope)}/images`, "POST", {
    id: options.id ?? crypto.randomUUID(),
    name: `photo.${extension}`,
    sizeBytes: file.size,
    mime: file.type,
    sha256,
  });
  options.signal?.throwIfAborted();
  if (ticket.ready) return ticket.id;
  const supabase = createSupabaseBrowserClient();
  const session = supabase
    ? (await supabase.auth.getSession()).data.session
    : null;
  if (isAuthRequired() && session?.user.id !== owner)
    throw new ApiError(401, "로그인 사용자가 바뀌었습니다.");
  options.phase?.("uploading");
  const put = await fetch(
    `${process.env.NEXT_PUBLIC_API_BASE_URL ?? "http://localhost:8080"}${profilePath(profile, options.scope)}/images/${ticket.id}/bytes`,
    {
      method: "PUT",
      headers: {
        "Content-Type": "application/octet-stream",
        ...(session ? { Authorization: `Bearer ${session.access_token}` } : {}),
      },
      body: file,
      cache: "no-store",
      signal: options.signal,
    },
  );
  if (!put.ok)
    throw new Error("사진 전송에 실패했습니다. 사진의 다시 시도를 눌러주세요.");
  options.signal?.throwIfAborted();
  options.phase?.("finalizing");
  await logRequest(
    owner,
    `${profilePath(profile, options.scope)}/images/${ticket.id}/complete`,
    "POST",
    {},
  );
  return ticket.id;
}

export const errorText = (error: unknown) =>
  error instanceof Error
    ? error.message
    : "저장하지 못했습니다. 다시 시도해주세요.";
