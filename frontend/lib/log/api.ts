import { apiClient, ApiError } from "@/lib/api/client";
import { createSupabaseBrowserClient } from "@/lib/supabase/client";
import { isAuthRequired } from "@/lib/supabase/env";
import { validateImage, type UploadPhase } from "./attachments";
import { publishEntityChange, subscribeEntityChanges } from "@/lib/windowSync";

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
  replies: Reply[];
  replyCount: number;
};
export type Draft = { text: string; images: string[]; revision: number };
export type LogThread = {
  rootId: string;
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
) => apiClient.scoped<T>(owner, path, method, body);
export const loadState = (scope: LogScope = "blog") => apiClient.get<State>(logBase(scope) + "/state");
const threadPath = (profile: string, post: string) =>
  `${profilePath(profile)}/posts/${encodeURIComponent(post)}/thread`;
export const loadThread = (owner: string, profile: string, post: string) =>
  logRequest<LogThread>(owner, threadPath(profile, post));
export const appendThread = (owner: string, profile: string, root: string, body: ThreadAppend) =>
  logRequest<void>(owner, threadPath(profile, root), "POST", body);
export const selectedProfile = (state: State | null) =>
  state?.profiles.find(profile => profile.id === state.activeProfileId) ?? state?.profiles[0];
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
  payload: {
    id: string;
    text: string;
    images: string[];
    draftRevision: number;
  },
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
