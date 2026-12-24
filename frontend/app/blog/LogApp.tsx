"use client";
import { ApiError } from "@/lib/api/client";
import { MAX_LOG_TEXT, nextPartDisabled, submittedParts } from "@/lib/log/threadParts";
import { LogPhotoPicker, useWarmPhotoPicker } from "./LogPhotoPicker";
import "./log-photo-picker.css";
import { useLogScope, LogScopeContext } from "@/lib/log/scope";
import { usePathname, useSearchParams } from "next/navigation";
import { createPortal } from "react-dom";
import { logEntryForRoute, logLink, type EntryProfiles, type LogEntryKey } from "@/lib/log/entryProfiles";
import { DietThreadsProvider, useDietThreads } from "../diet/DietThreads";
import {
  Suspense,
  useCallback,
  useContext,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
} from "react";
import { createSupabaseBrowserClient } from "@/lib/supabase/client";
import { isAuthRequired } from "@/lib/supabase/env";
import { LogTabVisit, useShellNavigationGuard } from "@/components/GlobalTabs";
import {
  activateWebLogProfile,
  errorText,
  loadState,
  loadGroup,
  logRequest,
  notifyLogFeed,
  notifyProfileChange,
  profilePath,
  rememberWebLogSelection,
  selectedProfile,
  subscribeLogFeed,
  subscribeProfiles,
  type LogScope,
  webLogSelection,
  publishDraft,
  type Draft,
  type DraftPublish,
  type PostGroup,
  type Feed,
  type Post,
  type Profile,
  type State,
} from "@/lib/log/api";
import {
  exportBackup,
  importBackup,
  parseBackup,
  type Backup,
} from "@/lib/log/backup";
import {
  AutoTextarea,
  Avatar,
  Carousel,
  Icon,
  ImageViewer,
  Modal,
} from "./LogMedia";
import {
  AttachmentEditor,
  useAttachments,
  useFileDrop,
  usePreventFileNavigation,
} from "./LogAttachments";
import { LogSymbols } from "./LogSymbols";
import { LogPost, ReplyCard, age } from "./LogPost";
import { ProfileManager } from "./LogProfiles";
import { LogProfileShortcuts } from "./LogProfileShortcuts";
import { LogThreadComposer } from "./LogThreadComposer";
import { EntryProfileDialog, EntrySettingsButton, entryControl } from "./LogEntryProfiles";
import "./log.css";

type Guard = (() => Promise<boolean>) | null;
const emptyParts: string[] = [];
const draftHasContent = (draft: Draft) => !!(draft.text || draft.images.length || draft.parts?.length);
const emptyFeed: Feed = {
  posts: [],
  nextOffset: null,
  total: 0,
  stats: { posts: 0, media: 0, replies: 0, liked: 0, days: [] },
};
function Empty({
  title = "아직 기록이 없습니다.",
  description = "새로운 글을 작성하거나 다른 탭을 확인해 보세요.",
}: {
  title?: string;
  description?: string;
}) {
  return (
    <div className="empty">
      <Icon name="comment" />
      <b>{title}</b>
      <p>{description}</p>
    </div>
  );
}

function Timeline({
  state,
  profile,
  embedded,
  preserveInlineEditOn,
  register,
  manage,
  activate,
  switching,
  settings,
  entrySettings,
  entryTarget,
  titleEntrySettings,
  linkedPost,
  notify,
}: {
  state: State;
  profile: Profile;
  embedded?: boolean;
  preserveInlineEditOn?: (target: EventTarget | null) => boolean;
  register: (fn: Guard) => void;
  manage: (edit?: boolean) => Promise<void>;
  activate: (id: string) => void;
  switching: boolean;
  settings: () => Promise<void>;
  entrySettings?: () => void;
  entryTarget?: string | null;
  titleEntrySettings?: boolean;
  linkedPost?: string | null;
  notify: (message: string) => void;
}) {
  const scope = useLogScope();
  const Content = embedded ? "div" : "main";
  const privateJournal = scope === "blog" || state.sharedJournal;
  const threads = useDietThreads();
  const [crossPost, setCrossPost] = useState(false);
  const owner = state.ownerId,
    pid = profile.id,
    base = profilePath(pid, scope);
  const [view, setView] = useState("profile"),
    [tab, setTab] = useState("threads"),
    [query, setQuery] = useState(""),
    [feed, setFeed] = useState<Feed>(emptyFeed),
    [loading, setLoading] = useState(true),
    [error, setError] = useState(""),
    [composer, setComposer] = useState(false),
    [draft, setDraft] = useState<Draft>({ text: "", images: [], revision: 0 }),
    [saving, setSaving] = useState(false),
    [publishing, setPublishing] = useState(false),
    [viewer, setViewer] = useState<{ images: string[]; index: number } | null>(
      null,
    );
  const [pendingPublish, setPendingPublish] = useState(false);
  const [threadPost, setThreadPost] = useState<Post | null>(null);
  const threadTrigger = useRef<HTMLElement | null>(null);
  const focusAfterRefresh = useRef<{ id: string; trigger: HTMLElement | null } | null>(null);
  const tabs = [
    ["threads", "스레드"],
    ["replies", "답글"],
    ["media", "미디어"],
    ...(privateJournal ? [] : [["reposts", "리포스트"]]),
  ];
  const profileTab = tabs.some(([id]) => id === tab) ? tab : "threads";
  const draftRef = useRef(draft),
    dirty = useRef(false),
    sequence = useRef(0),
    saveChain = useRef<Promise<boolean>>(Promise.resolve(true)),
    editorGuards = useRef(new Map<string, () => Promise<boolean>>()),
    alive = useRef(true),
    requestSequence = useRef(0),
    [pickerOpen, setPickerOpen] = useState(false),
    publishAttempt = useRef<DraftPublish | null>(null),
    groupLoad = useRef(new Set<string>()),
    draftConflict = useRef(false),
    draftError = useRef(false),
    publishingRef = useRef(false),
    pendingJump = useRef(linkedPost ?? null);
  const setEditorGuard = useCallback((id: string, fn: Guard) => {
    if (fn) editorGuards.current.set(id, fn);
    else editorGuards.current.delete(id);
  }, []);
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
    };
  }, []);
  const filter =
    view === "profile"
      ? profileTab
      : ["saved", "liked", "archive"].includes(view)
        ? view
        : "threads";
  const grouped = privateJournal && view === "profile" && filter === "threads";
  const parts = draft.parts ?? emptyParts;
  const validParts = submittedParts(parts);
  const oversizedPart = parts.some(part => part.length > MAX_LOG_TEXT);
  const addReason = nextPartDisabled(parts, !!(draft.text.trim() || draft.images.length));
  const lockedComposer = publishing || pendingPublish;
  const refresh = useCallback(
    async (append = false) => {
      const cursor = append ? feed.nextOffset : 0;
      if (cursor === null) return;
      const seq = ++requestSequence.current;
      try {
        const result = await logRequest<Feed>(
          owner,
          filter === "replies"
            ? `${base}/reply-feed?offset=${cursor}`
            : `${base}/posts?filter=${filter}&q=${encodeURIComponent(view === "search" ? query : "")}&offset=${cursor}${grouped ? "&grouped=true" : ""}`,
        );
        const jump = view === "profile" && filter === "threads" ? pendingJump.current : null;
        if (jump && !result.posts.some((p) => p.id === jump) &&
          !result.groups?.some(group => group.parts.some(p => p.id === jump))) {
          try {
            const target = await logRequest<Post>(owner, `${base}/posts/${jump}`);
            if (grouped && !target.archived) {
              const context = await loadGroup(owner, pid, jump, 0, scope, true);
              result.groups = [context, ...(result.groups ?? []).filter(group => group.rootId !== context.rootId)];
            } else {
              result.posts.unshift(target);
            }
          } catch (failure) {
            if (alive.current && seq === requestSequence.current) setError(errorText(failure));
          }
        }
        if (alive.current && seq === requestSequence.current) {
          setFeed((old) => ({
            ...result,
            groups: append && result.groups
              ? [...(old.groups ?? []), ...result.groups.filter(g => !old.groups?.some(x => x.rootId === g.rootId))]
              : result.groups,
            posts: append
              ? [
                  ...old.posts,
                  ...result.posts.filter(
                    (p) => !old.posts.some((x) => x.id === p.id),
                  ),
                ]
              : result.posts,
            replyEntries: append
              ? [...(old.replyEntries ?? []), ...(result.replyEntries ?? [])]
              : result.replyEntries,
          }));
          setLoading(false);
          const restore = focusAfterRefresh.current;
          focusAfterRefresh.current = null;
          if (restore) requestAnimationFrame(() => {
            if (document.activeElement === document.body || document.activeElement === restore.trigger) {
              const entry = document.querySelector<HTMLElement>(`[data-post="${restore.id}"] .thread-continue`);
              (entry ?? document.querySelector<HTMLElement>(".compose-trigger"))?.focus({ preventScroll: true });
            }
          });
          if (jump) {
            pendingJump.current = null;
            setTimeout(
              () =>
                document
                  .querySelector(`[data-post="${jump}"]`)
                  ?.scrollIntoView({ block: "center", behavior: "smooth" }),
              0,
            );
          }
        }
      } catch (e) {
        if (alive.current && seq === requestSequence.current) {
          setError(errorText(e));
          setLoading(false);
        }
      }
    },
    [owner, base, pid, scope, filter, view, query, grouped, feed.nextOffset],
  );
  const refreshRef = useRef(refresh);
  useLayoutEffect(() => {
    refreshRef.current = refresh;
  }, [refresh]);
  useEffect(() => {
    if (!state.sharedJournal) return;
    return subscribeLogFeed(owner, pid, () => void refreshRef.current());
  }, [owner, pid, state.sharedJournal]);
  const refreshAfterMutation = () => {
    if (state.sharedJournal) notifyLogFeed(owner, pid);
    else void refreshRef.current();
  };
  useEffect(() => {
    const timer = setTimeout(
      () => {
        setLoading(true);
        setFeed(emptyFeed);
        void refreshRef.current();
      },
      view === "search" ? 180 : 0,
    );
    return () => clearTimeout(timer);
  }, [view, filter, query, state.sharedJournal]);
  useEffect(() => {
    let live = true;
    logRequest<Draft>(owner, `${base}/draft`)
      .then((result) => {
        if (
          live &&
          !dirty.current &&
          result.revision >= draftRef.current.revision
        ) {
          draftRef.current = result;
          setDraft(result);
          setComposer((open) => open || draftHasContent(result));
        }
      })
      .catch((e) => {
        if (live) setError(errorText(e));
      });
    return () => {
      live = false;
    };
  }, [owner, base]);
  const saveDraft = useCallback(async (resolveConflict = false): Promise<boolean> => {
    saveChain.current = saveChain.current
      .catch(() => false)
      .then(async () => {
        if (!dirty.current) return true;
        if (!draftRef.current.revision || publishAttempt.current ||
          draftRef.current.parts?.some(part => part.length > MAX_LOG_TEXT)) return false;
        const seq = sequence.current,
          copy = { ...draftRef.current };
        if (alive.current) setSaving(true);
        try {
          if (draftConflict.current && resolveConflict) {
            const remote = await logRequest<Draft>(owner, `${base}/draft`);
            if (!window.confirm("다른 기기의 임시저장을 현재 입력으로 바꿀까요?")) return false;
            copy.revision = remote.revision;
          }
          let result: Draft;
          try {
            result = await logRequest<Draft>(owner, `${base}/draft`, "PUT", copy);
          } catch (failure) {
            // A dropped response can leave the exact draft already persisted.
            const remote = await logRequest<Draft>(owner, `${base}/draft`).catch(() => null);
            if (!remote || remote.text !== copy.text ||
              JSON.stringify(remote.images) !== JSON.stringify(copy.images) ||
              JSON.stringify(remote.parts ?? []) !== JSON.stringify(copy.parts ?? [])) throw failure;
            result = remote;
          }
          draftRef.current = { ...draftRef.current, revision: result.revision };
          if (sequence.current === seq) {
            dirty.current = false;
            draftRef.current = result;
          }
          draftError.current = false;
          draftConflict.current = false;
          if (alive.current) setDraft({ ...draftRef.current });
          return true;
        } catch (e) {
          draftError.current = true;
          draftConflict.current = e instanceof ApiError && e.status === 409;
          if (alive.current)
            setError(
              `임시저장 실패: ${errorText(e)}\n입력은 유지됩니다. 복사하거나 다시 저장해주세요.`,
            );
          return false;
        } finally {
          if (alive.current) setSaving(false);
        }
      });
    return saveChain.current;
  }, [owner, base]);
  function changeDraft(next: Partial<Draft>) {
    if (publishAttempt.current) return;
    if (
      (next.parts === undefined ||
        JSON.stringify(next.parts) === JSON.stringify(draftRef.current.parts ?? [])) &&
      (next.text === undefined || next.text === draftRef.current.text) &&
      (next.images === undefined ||
        JSON.stringify(next.images) === JSON.stringify(draftRef.current.images))
    )
      return;
    draftRef.current = { ...draftRef.current, ...next };
    dirty.current = true;
    sequence.current++;
    setDraft({ ...draftRef.current });
  }
  const attachments = useAttachments(
    owner,
    pid,
    draft.images,
    (images) => changeDraft({ images }),
    state.maxImagesPerPost,
    state.maxImageBytes,
  );
  useWarmPhotoPicker(owner, attachments, composer && state.storageEnabled && !!draft.revision);
  const uploading = attachments.blocked;
  const dropping = useFileDrop(
    (files) => {
      setComposer(true);
      attachments.add(files);
    },
    lockedComposer || !draft.revision || !state.storageEnabled,
  );
  usePreventFileNavigation();
  useEffect(() => {
    if (!dirty.current) return;
    const timer = setTimeout(() => void saveDraft(), 700);
    return () => clearTimeout(timer);
  }, [draft.text, draft.images, draft.parts, saveDraft]);
  const guard = useCallback(async () => {
    if (uploading || publishingRef.current || publishAttempt.current || threadPost || pickerOpen) return false;
    for (const save of editorGuards.current.values())
      if (!(await save())) return false;
    const ok = await saveDraft();
    return ok && !dirty.current;
  }, [saveDraft, uploading, threadPost, pickerOpen]);
  useEffect(() => {
    register(guard);
    return () => register(null);
  }, [register, guard]);
  useEffect(() => {
    const warn = (event: BeforeUnloadEvent) => {
      if (dirty.current || editorGuards.current.size || uploading || threadPost || publishAttempt.current) {
        event.preventDefault();
        event.returnValue = "";
      }
    };
    const hide = () => {
      if (document.visibilityState === "hidden" && dirty.current)
        void saveDraft();
    };
    window.addEventListener("beforeunload", warn);
    document.addEventListener("visibilitychange", hide);
    return () => {
      window.removeEventListener("beforeunload", warn);
      document.removeEventListener("visibilitychange", hide);
      if (dirty.current) void saveDraft();
    };
  }, [saveDraft, uploading, threadPost]);
  useEffect(() => {
    const sync = async () => {
      if (
        document.hidden ||
        dirty.current ||
        editorGuards.current.size ||
        publishingRef.current ||
        publishAttempt.current ||
        uploading ||
        draftError.current
      )
        return;
      void refreshRef.current();
      try {
        const d = await logRequest<Draft>(owner, `${base}/draft`);
        if (
          alive.current &&
          !dirty.current &&
          !editorGuards.current.size &&
          !publishingRef.current &&
          !publishAttempt.current &&
          d.revision >= draftRef.current.revision
        ) {
          draftRef.current = d;
          setDraft(d);
          if (draftHasContent(d)) setComposer(true);
        }
      } catch {
        /* next foreground refresh retries */
      }
    };
    const timer = setInterval(() => void sync(), 15000);
    window.addEventListener("focus", sync);
    return () => {
      clearInterval(timer);
      window.removeEventListener("focus", sync);
    };
  }, [owner, base, publishing, uploading]);
  async function navigate(next: string, nextTab?: string) {
    if (!(await guard())) {
      notify("저장이 끝나거나 오류를 해결한 뒤 이동해주세요.");
      return;
    }
    const validTab = nextTab && tabs.some(([id]) => id === nextTab) ? nextTab : "threads";
    if (next === view && (!nextTab || validTab === profileTab)) return;
    setError("");
    requestSequence.current++;
    setFeed(emptyFeed);
    setLoading(true);
    if (next === "compose") {
      setView("profile");
      setTab("threads");
      setComposer(true);
    } else {
      setView(next);
      if (nextTab) setTab(validTab);
    }
  }
  async function jumpToPost(id: string) {
    if (!(await guard())) return;
    pendingJump.current = id;
    setView("profile");
    setTab("threads");
    setTimeout(() => void refreshRef.current(), 0);
  }
  function publish() {
    if (publishingRef.current || attachments.blocked) return;
    if (crossPost && threads?.connected && !draftRef.current.parts?.length && !publishAttempt.current) {
      threads.open({ owner, profile: pid, text: draftRef.current.text, images: draftRef.current.images,
        privatePost: publishPrivate });
      return;
    }
    void publishPrivate();
  }

  async function publishPrivate(): Promise<Post | null> {
    if (publishingRef.current || attachments.blocked) return null;
    publishingRef.current = true;
    setPublishing(true);
    setError("");
    try {
      let payload = publishAttempt.current;
      if (!payload) {
        if (!(await saveDraft())) return null;
        const saved = draftRef.current;
        const continuations = submittedParts(saved.parts ?? []);
        if (!continuations) return null;
        payload = {
          id: crypto.randomUUID(),
          text: saved.text,
          images: saved.images,
          draftRevision: saved.revision,
          ...(privateJournal ? { parts: continuations } : {}),
        };
        publishAttempt.current = payload;
      }
      const { post, draft: d } = await publishDraft(owner, pid, payload, scope);
      if (!alive.current) return null;
      setCrossPost(false);
      publishAttempt.current = null;
      setPendingPublish(false);
      dirty.current = false;
      draftRef.current = d;
      setDraft(d);
      attachments.reset(d.images);
      setComposer(draftHasContent(d));
      refreshAfterMutation();
      notify("내 기록에 게시했습니다.");
      return post;
    } catch (e) {
      if (alive.current) {
        const definitive = e instanceof ApiError && [400, 404, 409, 413, 422].includes(e.status);
        if (definitive) {
          publishAttempt.current = null;
          setPendingPublish(false);
        } else {
          setPendingPublish(!!publishAttempt.current);
        }
        setError(definitive ? errorText(e) : `${errorText(e)} 게시 결과를 확인하려면 다시 시도해주세요.`);
      }
      return null;
    } finally {
      publishingRef.current = false;
      if (alive.current) setPublishing(false);
    }
  }
  const nav = (name: string, label: string, icon: string) => (
    <button
      key={name}
      className={`nav-link ${view === name ? "active" : ""}`}
      onClick={() => void navigate(name)}
    >
      <Icon name={icon} />
      <span>{label}</span>
    </button>
  );
  const openImage = (images: string[], index: number) =>
    setViewer({ images, index });
  function update(post: Post) {
    setFeed((old) => ({
      ...old,
      posts: old.posts.map(x => x.id === post.id ? post : x),
      groups: old.groups?.map(group => ({
        ...group,
        parts: group.parts.flatMap(x => x.id !== post.id ? [x] : post.archived ? [] : [post]),
      })),
    }));
  }
  const remove = (id: string) => {
    setFeed((old) => ({
      ...old,
      posts: old.posts.filter(x => x.id !== id),
      groups: old.groups?.map(group => ({ ...group, parts: group.parts.filter(x => x.id !== id) })),
    }));
    refreshAfterMutation();
  };
  async function expandGroup(group: PostGroup, earlier = false) {
    const offset = earlier ? Math.max(0, group.startOffset - 30) : group.nextOffset;
    if (offset === null || groupLoad.current.has(group.rootId) || !group.parts[0]) return;
    groupLoad.current.add(group.rootId);
    const sequence = requestSequence.current;
    try {
      const page = await loadGroup(owner, pid, group.parts[0].id, offset, scope);
      if (!alive.current || requestSequence.current !== sequence) return;
      setFeed(old => ({
        ...old,
        groups: old.groups?.map(x => x.rootId !== group.rootId ? x : {
          ...x,
          total: page.total,
          startOffset: earlier ? page.startOffset : x.startOffset,
          nextOffset: earlier ? x.nextOffset : page.nextOffset,
          parts: earlier ? [...page.parts.filter(p => !x.parts.some(y => y.id === p.id)), ...x.parts]
            : [...x.parts, ...page.parts.filter(p => !x.parts.some(y => y.id === p.id))],
        }),
      }));
    } catch (failure) {
      if (alive.current && requestSequence.current === sequence) setError(errorText(failure));
    } finally {
      groupLoad.current.delete(group.rootId);
    }
  }
  const openingThread = useRef(false);
  async function openThread(post: Post, trigger: HTMLElement) {
    if (openingThread.current || threadPost) return;
    openingThread.current = true;
    try {
      if (switching || !(await guard()) || !alive.current) {
        if (alive.current) notify("사진 전송이나 입력 저장을 마친 뒤 이어 써주세요.");
        return;
      }
      threadTrigger.current = trigger;
      setThreadPost(post);
    } finally {
      openingThread.current = false;
    }
  }
  function addPart() {
    const position = parts.length;
    setCrossPost(false);
    changeDraft({ parts: [...parts, ""] });
    requestAnimationFrame(() => {
      const field = document.getElementById(`new-log-part-${position}`);
      field?.focus({ preventScroll: true });
      field?.scrollIntoView({ block: "nearest" });
    });
  }
  function removePart(index: number) {
    if (parts[index].trim() && !window.confirm("작성한 이어 쓰기 글을 지울까요?")) return;
    changeDraft({ parts: parts.filter((_, i) => i !== index) });
  }
  function publishWithKeyboard(event: React.KeyboardEvent<HTMLTextAreaElement>) {
    if (!event.nativeEvent.isComposing && event.key === "Enter" && (event.ctrlKey || event.metaKey)) {
      event.preventDefault();
      if (validParts && !oversizedPart && (draft.text.trim() || draft.images.length) && draft.revision) publish();
    }
  }
  /* Focus the originating control when the continuation dialog closes. */
  function closeThread() {
    setThreadPost(null);
    const trigger = threadTrigger.current;
    requestAnimationFrame(() => {
      if (trigger?.isConnected) trigger.focus();
    });
  }
  const libraryLinks = (
    <div className="edit-photo-actions">
      <button onClick={() => void navigate("saved")}>저장된 글</button>
      <button onClick={() => void navigate("liked")}>좋아요한 글</button>
      <button onClick={() => void navigate("archive")}>보관함</button>
    </div>
  );
  const postCard = (p: Post) => (
    <LogPost
      key={p.id}
      preserveInlineEditOn={preserveInlineEditOn}
      owner={owner}
      profile={profile}
      post={p}
      update={update}
      remove={remove}
      refresh={refreshAfterMutation}
      notify={notify}
      openImage={openImage}
      setGuard={setEditorGuard}
      beforeChange={guard}
      continueThread={privateJournal ? (post, trigger) => void openThread(post, trigger) : undefined}
      maxImages={state.maxImagesPerPost}
      maxImageBytes={state.maxImageBytes}
      repliesOnly={view === "profile" && profileTab === "replies"}
    />
  );
  return (
    <>
      <aside className="side" aria-label="LOG 탐색">
        <div className="side-brand">
          <div className="brandmark">
            <div className="log-glyph">L</div>
            <span>LOG</span>
          </div>
          <button
            data-log-entry-control
            title="메뉴"
            aria-label="메뉴"
            onClick={() => void settings()}
          >
            <Icon name="bars" />
          </button>
        </div>
        <nav className="side-nav">
          {nav("profile", "내 피드", "home")}
          {nav("search", "검색", "search")}
        </nav>
        <div className="side-bottom">
          <button
            className="profile-side-trigger"
            aria-label="프로필 전환 및 관리"
            onClick={() => void manage()}
          >
            <Avatar owner={owner} profile={profile} size="avatar-sm" />
            <span className="profile-side-title">
              <b>{profile.name}</b>
              <small>@{profile.handle}</small>
            </span>
            <Icon name="chevron" />
          </button>
        </div>
      </aside>
      <header className="mobile-header">
        {!privateJournal && (
          <button className="icon-btn mobile-profile-trigger" aria-label="프로필 전환"
            onClick={() => void manage()}>
            <Avatar owner={owner} profile={profile} size="avatar-sm" />
          </button>
        )}
        <button
          className="icon-btn"
          aria-label="검색"
          onClick={() => void navigate("search")}
        >
          <Icon name="search" />
        </button>
        <button
          data-log-entry-control
          className="mobile-logo"
          title="LOG 설정"
          onClick={() => void settings()}
        >
          LOG
        </button>
        <button
          className="icon-btn"
          aria-label="기록 쓰기"
          onClick={() => void navigate("compose")}
        >
          <Icon name="plus" />
        </button>
      </header>
      <Content className="center-shell">
        <div className={privateJournal ? "page-header blog-header" : "page-header"}>
          <h1 title={profile.handle}>
            {view === "profile"
              ? profile.handle
              : view === "search"
                ? "검색"
                : !privateJournal && view === "insights"
                  ? "인사이트"
                  : "내 기록"}
          </h1>
          <div className="header-actions">
            {entrySettings && titleEntrySettings &&
              <EntrySettingsButton open={entrySettings} disabled={switching} />}
            {privateJournal ? (
              <LogProfileShortcuts
                owner={owner}
                profiles={state.profiles}
                active={profile}
                activate={activate}
                manage={() => void manage()}
              />
            ) : (
              <button className="profile-switch-small" aria-label="프로필 전환 및 관리"
                onClick={() => void manage()}>
                <Avatar owner={owner} profile={profile} size="avatar-sm" />
                <span>{profile.handle}</span>
                <Icon name="chevron" />
              </button>
            )}
            <button
              className="icon-btn"
              title="내 기록 검색"
              onClick={() => void navigate("search")}
            >
              <Icon name="search" />
            </button>
            <button
              className="icon-btn"
              data-log-entry-control
              title="LOG 설정"
              onClick={() => void settings()}
            >
              <Icon name="more" />
            </button>
          </div>
        </div>
        <div className="profile-frame" inert={privateJournal && switching} aria-busy={switching}>
          {error && (
            <div className="error-banner" role="alert">
              {error}
              <button
                className="btn-quiet"
                onClick={() => {
                  setError("");
                  void refreshRef.current();
                }}
              >
                다시 불러오기
              </button>
              {
                <button className="btn-quiet" onClick={() => void saveDraft(true)}>
                  임시저장 다시 시도
                </button>
              }
            </div>
          )}
          {view === "profile" && (
            <>
              <section className="profile-cover">
                {entrySettings && <EntrySettingsButton open={entrySettings} disabled={switching}
                  badge={entryTarget ? (entryTarget === pid ? "진입 프로필" : "임시 전환") : "미설정"} />}
                <div className="profile-main">
                  <div>
                    <h2 className="profile-title">{profile.name}</h2>
                    <div className="handle">@{profile.handle}</div>
                  </div>
                  <Avatar owner={owner} profile={profile} size="avatar-large" />
                </div>
                <p className="profile-bio">
                  {profile.bio || "나의 일상을 기록합니다."}
                </p>
                <div className="profile-stats">
                  <span className="mini-stack">◉◉</span>
                  <span>게시글 {feed.stats.posts}개</span>
                  <span>·</span>
                  <span>미디어 {feed.stats.media}개</span>
                  <span>·</span>
                  <span>답글 {feed.stats.replies}개</span>
                  <button
                    className="profile-switch-subtle"
                    onClick={() => void manage()}
                  >
                    프로필 전환 <Icon name="chevron" />
                  </button>
                </div>
                <div className={privateJournal ? "profile-cta profile-cta-single" : "profile-cta"}>
                  <button
                    className="btn-outline"
                    onClick={() => void manage(true)}
                  >
                    프로필 편집
                  </button>
                  {!privateJournal && (
                    <button className="btn-outline" onClick={() => void navigate("insights")}>
                      인사이트 보기
                    </button>
                  )}
                </div>
              </section>
              <div
                className={privateJournal ? "profile-tabs profile-tabs-three" : "profile-tabs"}
                role="tablist"
                aria-label="내 기록 보기"
              >
                {tabs.map(([id, label]) => (
                  <button
                    key={id}
                    role="tab"
                    aria-selected={profileTab === id}
                    className={`profile-tab ${profileTab === id ? "selected" : ""}`}
                    onClick={() => void navigate("profile", id)}
                  >
                    {label}
                  </button>
                ))}
              </div>
              {profileTab === "threads" && (
                <section
                  className={`compose-area ${composer ? "expanded" : ""} ${dropping.active ? "file-drop-active" : ""}`}
                  {...dropping.handlers}
                >
                  {dropping.active && (
                    <div className="file-drop-cue" role="status">
                      사진을 여기에 놓으세요
                    </div>
                  )}
                  <div className="compose-compact">
                    <Avatar owner={owner} profile={profile} />
                    <button
                      className="compose-trigger"
                      onClick={() => setComposer(true)}
                    >
                      새로운 소식을 공유해보세요.
                    </button>
                    <button
                      className="btn-outline"
                      onClick={() => setComposer(true)}
                    >
                      게시
                    </button>
                  </div>
                  <div className="compose-expanded">
                    <div className={parts.length ? "compose-thread-root" : undefined}>
                    <div className="compose-head">
                      <Avatar owner={owner} profile={profile} />
                      <div className="compose-field">
                        <div className="composer-name">{profile.name} {parts.length > 0 && <small>1/{parts.length + 1}</small>}</div>
                        <AutoTextarea
                          className="compose-textarea"
                          aria-label="새로운 글 작성"
                          placeholder="지금 떠오르는 생각을 기록하세요…"
                          maxLength={MAX_LOG_TEXT}
                          disabled={lockedComposer || !draft.revision}
                          value={draft.text}
                          onChange={(e) =>
                            changeDraft({ text: e.target.value })
                          }
                          onBlur={() => {
                            if (dirty.current) void saveDraft();
                          }}
                          onKeyDown={publishWithKeyboard}
                        />
                      </div>
                    </div>
                    <div className="photo-preview">
                      <AttachmentEditor
                        queue={attachments}
                        owner={owner}
                        profile={pid}
                        disabled={lockedComposer}
                      />
                    </div>
                    </div>
                    {parts.map((part, index) => (
                      <div className="compose-thread-part" key={index}>
                        <div className="thread-part-meta">
                          <label htmlFor={`new-log-part-${index}`}>이어 쓸 글 {index + 2}/{parts.length + 1}</label>
                          <button className="btn-quiet" disabled={lockedComposer} onClick={() => removePart(index)}
                            aria-label={`${index + 2}번째 글 삭제`}>삭제</button>
                        </div>
                        <AutoTextarea id={`new-log-part-${index}`} aria-invalid={part.length > MAX_LOG_TEXT}
                          placeholder="이어서 기록하기…" disabled={lockedComposer} value={part}
                          onKeyDown={publishWithKeyboard}
                          onChange={event => changeDraft({ parts: parts.map((value, i) => i === index ? event.target.value : value) })} />
                      </div>
                    ))}
                    {privateJournal && <div className="compose-add-part">
                      <button className="btn-quiet"
                        disabled={lockedComposer || uploading || !draft.revision || !!addReason || oversizedPart}
                        aria-describedby="log-compose-add-hint" onClick={addPart}>+ 스레드에 추가</button>
                      <small id="log-compose-add-hint">
                        {pendingPublish ? "게시 결과를 먼저 확인해주세요." : uploading ? "사진 전송 중…" :
                          !draft.revision ? "임시저장을 불러오는 중…" : addReason}
                      </small>
                    </div>}
                    {oversizedPart && <p className="error-banner" role="alert">이어 쓸 글은 각 50,000자까지 입력할 수 있습니다.</p>}
                    {validParts === null && <p className="error-banner" role="alert">빈 글을 채우거나 삭제해주세요.</p>}
                    {threads?.connected && <label className="diet-inline">
                      <input type="checkbox" checked={crossPost && !parts.length}
                        disabled={lockedComposer || !!parts.length}
                        onChange={event => setCrossPost(event.target.checked)}/> Threads에도 발행
                      {!!parts.length && <small>스레드 게시에는 외부 발행을 사용할 수 없습니다.</small>}
                    </label>}
                    <div className="compose-tools">
                      <div className="compose-icons">
                        <button
                          title="사진 추가"
                          aria-label="사진 추가"
                          disabled={
                            lockedComposer ||
                            !state.storageEnabled ||
                            attachments.items.length >= attachments.limit ||
                            !draft.revision
                          }
                          onClick={() => setPickerOpen(true)}
                        >
                          <Icon name="image" />
                        </button>
                        <button
                          title="임시저장"
                          aria-label="임시저장"
                          disabled={lockedComposer || uploading || !draft.revision}
                          onClick={() =>
                            void saveDraft().then((ok) => {
                              if (ok) notify("임시저장했습니다.");
                            })
                          }
                        >
                          <Icon name="bookmark" />
                        </button>
                      </div>
                      <div className="composer-actions">
                        <span className="count-info" role="status">
                          {uploading
                            ? "사진 전송 중…"
                            : saving
                              ? "저장 중…"
                              : `${draft.text.length.toLocaleString("ko-KR")}자`}
                        </span>
                        <button
                          className="btn-quiet"
                          disabled={lockedComposer || uploading}
                          onClick={() =>
                            void saveDraft().then((ok) => {
                              if (ok) setComposer(false);
                            })
                          }
                        >
                          닫기
                        </button>
                        <button
                          className="btn-dark"
                          disabled={
                            publishing ||
                            uploading ||
                            !draft.revision ||
                            (!draft.text.trim() && !draft.images.length) || validParts === null || oversizedPart
                          }
                          onClick={() => void publish()}
                        >
                          {publishing ? "게시 중…" : pendingPublish ? "게시 다시 시도" : "게시"}
                        </button>
                      </div>
                    </div>
                  </div>
                  {pickerOpen && (
                    <LogPhotoPicker
                      owner={owner}
                      queue={attachments}
                      onClose={() => setPickerOpen(false)}
                    />
                  )}
                </section>
              )}
            </>
          )}
          {view === "search" && (
            <section className="search-page">
              <h2 className="page-intro">내 기록 검색</h2>
              <label className="search-wide">
                <Icon name="search" />
                <input
                  placeholder="글과 답글에서 검색…"
                  aria-label="내 기록 검색"
                  value={query}
                  onChange={(e) => {
                    const value = e.target.value;
                    void guard().then((ok) => {
                      if (ok) {
                        requestSequence.current++;
                        setFeed(emptyFeed);
                        setLoading(true);
                        setQuery(value);
                      }
                    });
                  }}
                  maxLength={200}
                />
              </label>
              <div className="search-result-meta">
                {query
                  ? `검색 결과 ${feed.total}개`
                  : "전체 기록을 검색할 수 있습니다."}
              </div>
              {privateJournal && libraryLinks}
            </section>
          )}
          {["saved", "liked", "archive"].includes(view) && (
            <section className="search-page">
              <h2 className="page-intro">
                {
                  {
                    saved: "저장된 글",
                    liked: "좋아요한 글",
                    archive: "보관함",
                  }[view]
                }
              </h2>
              <button
                className="btn-quiet"
                onClick={() => void navigate("profile")}
              >
                내 피드로 돌아가기
              </button>
            </section>
          )}
          {!privateJournal && view === "insights" ? (
            <section className="stat-sheet">
              <h2>내 기록 인사이트</h2>
              <p>소셜 인사이트 대신 오직 내가 쌓은 기록만 집계합니다.</p>
              <div className="stat-grid">
                {[
                  [feed.stats.posts, "전체 게시글"],
                  [feed.stats.replies, "내 답글"],
                  [feed.stats.media, "첨부한 사진"],
                  [feed.stats.liked, "좋아요 표시"],
                ].map(([n, label]) => (
                  <div className="stat-item" key={label}>
                    <b>{n}</b>
                    <span>{label}</span>
                  </div>
                ))}
              </div>
              <h2 style={{ fontSize: 15, marginTop: 35 }}>최근 7일 기록</h2>
              <div className="days-bars">
                {Array.from({ length: 7 }, (_, i) => {
                  const d = new Date();
                  d.setDate(d.getDate() - 6 + i);
                  const date = `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`,
                    n = feed.stats.days.find((x) => x.day === date)?.count ?? 0;
                  return (
                    <div className="bar-col" key={date}>
                      <span>{n || ""}</span>
                      <div
                        className="bar"
                        style={{
                          height: Math.max(
                            5,
                            (n /
                              Math.max(
                                1,
                                ...feed.stats.days.map((x) => x.count),
                              )) *
                              105,
                          ),
                        }}
                      />
                      <span className="bar-label">
                        {d.toLocaleDateString("ko-KR", { weekday: "short" })}
                      </span>
                    </div>
                  );
                })}
              </div>
              <button
                className="btn-quiet"
                onClick={() => void navigate("profile")}
              >
                내 피드로 돌아가기
              </button>
              {libraryLinks}
            </section>
          ) : (
            <section className="feed" aria-label="LOG 기록">
              {loading && (
                <p className="busy-banner" role="status">
                  기록 불러오는 중…
                </p>
              )}
              {!loading && !feed.posts.length && !feed.groups?.length && !feed.replyEntries?.length && (
                <Empty />
              )}
              {view === "profile" && profileTab === "media"
                ? feed.posts.map((p) => (
                    <article key={p.id} className="media-album">
                      <div className="media-album-header">
                        <Avatar
                          owner={owner}
                          profile={profile}
                          size="avatar-sm"
                        />
                        <b>{profile.name}</b>
                        <time>{age(p.createdAt)}</time>
                        <button className="btn-quiet" onClick={() => void jumpToPost(p.id)}>글 보기</button>
                      </div>
                      {p.text && (
                        <p className="media-album-summary">{p.text}</p>
                      )}
                      <Carousel
                        owner={owner}
                        profile={pid}
                        images={p.images}
                        open={(index) => openImage(p.images, index)}
                      />
                    </article>
                  ))
                : view === "profile" && profileTab === "replies"
                  ? (feed.replyEntries ?? []).map((entry) => (
                      <ReplyCard
                        key={`${entry.reply.id}:${entry.reply.revision}`}
                        owner={owner}
                        profile={profile}
                        {...entry}
                        refresh={refreshAfterMutation}
                        setGuard={setEditorGuard}
                        jump={() => void jumpToPost(entry.post.id)}
                      />
                    ))
                  : <>
                      {feed.posts.map(postCard)}
                      {feed.groups?.filter(group => group.parts.length).map(group => group.total === 1
                        ? postCard(group.parts[0])
                        : <div className="feed-thread" key={group.rootId} aria-label={`스레드 ${group.total}개 글`}>
                            {group.startOffset > 0 && <button className="btn-quiet thread-more"
                              onClick={() => void expandGroup(group, true)}>스레드 앞 글 보기</button>}
                            {group.parts.map((part, index) => (
                              <div className="feed-thread-part" key={part.id}>
                                <span className="thread-position">{group.startOffset + index + 1}/{group.total}</span>
                                {postCard(part)}
                              </div>
                            ))}
                            {group.nextOffset !== null && <button className="btn-quiet thread-more"
                              onClick={() => void expandGroup(group)}>스레드 글 더 보기</button>}
                          </div>)}
                    </>}
              {feed.nextOffset !== null && (
                <button
                  className="btn-outline load-more"
                  disabled={loading}
                  onClick={() => void refresh(true)}
                >
                  더 보기
                </button>
              )}
            </section>
          )}
        </div>
      </Content>
      <nav className="mobile-nav" aria-label="모바일 탐색">
        <button
          aria-label="내 피드"
          className={view === "profile" ? "active" : ""}
          onClick={() => void navigate("profile")}
        >
          <Icon name="home" />
        </button>
        <button
          aria-label="검색"
          className={view === "search" ? "active" : ""}
          onClick={() => void navigate("search")}
        >
          <Icon name="search" />
        </button>
      </nav>
      {threadPost && (
        <LogThreadComposer
          key={threadPost.id}
          owner={owner}
          profile={profile}
          postId={threadPost.id}
          close={closeThread}
          saved={() => {
            focusAfterRefresh.current = { id: threadPost.id, trigger: threadTrigger.current };
            closeThread();
            notify("스레드에 글을 추가했습니다.");
            refreshAfterMutation();
          }}
        />
      )}
      {viewer && (
        <ImageViewer
          owner={owner}
          profile={pid}
          {...viewer}
          close={() => setViewer(null)}
        />
      )}
    </>
  );
}

function Settings({
  state,
  close,
  changed,
  notify,
  entrySettings,
  suspended,
  prepareMutation,
}: {
  state: State;
  close: () => void;
  changed: () => Promise<void>;
  notify: (message: string) => void;
  entrySettings?: React.ReactNode;
  suspended?: boolean;
  prepareMutation: () => Promise<boolean>;
}) {
  const file = useRef<HTMLInputElement>(null);
  const [backup, setBackup] = useState<Backup | null>(null),
    [error, setError] = useState(""),
    [progress, setProgress] = useState(""),
    [busy, setBusy] = useState(false),
    [done, setDone] = useState(false);
  async function prepare(text: string) {
    setError("");
    setDone(false);
    try {
      setBackup(parseBackup(JSON.parse(text)));
    } catch (e) {
      setError(errorText(e));
    }
  }
  async function legacy() {
    try {
      const raw =
        localStorage.getItem("pos.log.threads-clone.v3") ||
        localStorage.getItem("pos.log.threads-clone.v2") ||
        localStorage.getItem("pos.log.mock.v1");
      if (!raw)
        throw new Error(
          "이 브라우저에 이전 LOG 기록이 없습니다. 다른 브라우저의 JSON 백업을 선택해주세요.",
        );
      await prepare(raw);
    } catch (e) {
      setError(errorText(e));
    }
  }
  async function runImport() {
    if (!backup || !(await prepareMutation())) return;
    setBusy(true);
    setError("");
    try {
      const result = await importBackup(state, backup, setProgress);
      setDone(true);
      notify(`${result.imported}개 가져옴 · ${result.skipped}개 중복 건너뜀`);
      await changed();
    } catch (e) {
      setError(
        `${errorText(e)}\n완료된 항목은 유지됩니다. 같은 백업을 다시 실행하면 기존 기록을 덮어쓰지 않습니다.`,
      );
    } finally {
      setBusy(false);
      setProgress("");
    }
  }
  async function runExport() {
    setBusy(true);
    setError("");
    try {
      await exportBackup(state, setProgress);
      notify("모든 프로필의 JSON 백업을 생성했습니다.");
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(false);
      setProgress("");
    }
  }
  return (
    <Modal
      title="LOG 설정"
      suspended={suspended}
      close={() => {
        if (!busy) close();
      }}
    >
      <div className="dialog-inside">
        <h2 className="dialog-title">LOG 설정</h2>
        <p className="dialog-sub">
          개인 전용 LOG · 모든 기록은 내 POS 계정에 저장됩니다.
        </p>
        <div style={{ display: "grid", gap: 9 }}>
          {entrySettings && <fieldset disabled={busy} className="log-entry-manager-control">{entrySettings}</fieldset>}
          <button
            className="btn-outline"
            disabled={busy}
            onClick={() => void runExport()}
          >
            JSON으로 백업하기
          </button>
          <button
            className="btn-outline"
            disabled={busy}
            onClick={() => file.current?.click()}
          >
            JSON 백업 가져오기
          </button>
          <button
            className="btn-outline"
            disabled={busy}
            onClick={() => void legacy()}
          >
            이 브라우저의 이전 LOG 기록 가져오기
          </button>
        </div>
        <input
          type="file"
          ref={file}
          hidden
          accept="application/json,.json"
          onChange={(e) => {
            const f = e.target.files?.[0];
            if (f) {
              if (f.size > 140 * 1024 * 1024)
                setError("백업은 140MB까지 가져올 수 있습니다.");
              else void f.text().then(prepare);
            }
            e.target.value = "";
          }}
        />
        {backup && (
          <div className="import-preview">
            <h3 style={{ marginTop: 20, fontWeight: 700 }}>
              가져오기 미리보기
            </h3>
            <p>
              프로필 {backup.profiles.length}개 · 게시글{" "}
              {backup.profiles.reduce((n, p) => n + p.posts.length, 0)}개 · 답글{" "}
              {backup.profiles.reduce(
                (n, p) => n + p.posts.reduce((m, x) => m + x.replies.length, 0),
                0,
              )}
              개
            </p>
            <p>
              기존 서버 기록은 덮어쓰지 않습니다. 같은 항목은 중복으로
              건너뜁니다. 이름 충돌 시 가져온 프로필 이름에 번호를 붙입니다.
              목업 샘플이 포함되었는지 확인하고, 먼저 현재 기록을 백업해주세요.
              이전 브라우저 저장 내용은 삭제하지 않습니다.
            </p>
            {backup.profiles.map((p, i) => (
              <p key={i}>
                • {p.name} (@{p.handle}) · {p.posts.length}개
              </p>
            ))}
            {backup.warnings.map((w, i) => (
              <p key={i}>{w}</p>
            ))}
            <div className="dialog-buttons">
              <button
                className="btn-outline"
                disabled={busy}
                onClick={() => setBackup(null)}
              >
                취소
              </button>
              <button
                className="btn-dark"
                disabled={busy || done}
                onClick={() => void runImport()}
              >
                {done ? "가져오기 완료" : "확인하고 가져오기"}
              </button>
            </div>
          </div>
        )}
        {progress && (
          <p className="busy-banner" role="status">
            {progress}
          </p>
        )}
        {error && (
          <p className="error-banner" role="alert">
            {error}
          </p>
        )}
        <div className="dialog-buttons">
          <button className="btn-dark" disabled={busy} onClick={close}>
            닫기
          </button>
        </div>
      </div>
    </Modal>
  );
}

type LogPresentation = {
  embedded?: boolean;
  requireSharedJournal?: boolean;
  preserveInlineEditOn?: (target: EventTarget | null) => boolean;
};

export default function LogApp({ scope = "blog", embedded = scope === "diet", requireSharedJournal = false, preserveInlineEditOn }:
  LogPresentation & { scope?: LogScope }) {
  const surface = <Suspense fallback={<div className="pos-log" role="status">LOG 불러오는 중…</div>}>
    <LogRoute scope={scope} embedded={embedded} requireSharedJournal={requireSharedJournal}
      preserveInlineEditOn={preserveInlineEditOn} />
  </Suspense>;
  return <LogScopeContext.Provider value={scope}>
    {scope === "diet" ? <DietThreadsProvider>{surface}</DietThreadsProvider> : surface}
  </LogScopeContext.Provider>;
}

function LogRoute({ scope, ...presentation }: LogPresentation & { scope: LogScope }) {
  const path = usePathname();
  const params = useSearchParams();
  const entry = path ? logEntryForRoute(`${path}?${params ?? ""}`) : undefined;
  const visits = useContext(LogTabVisit);
  const [historyRestore, setHistoryRestore] = useState(0);
  useEffect(() => {
    const restore = (event: PageTransitionEvent) => {
      if (event.persisted) setHistoryRestore(revision => revision + 1);
    };
    window.addEventListener("pageshow", restore);
    return () => window.removeEventListener("pageshow", restore);
  }, []);
  const link = params ? logLink(params) : { profileId: null, postId: null };
  return <LogSurface key={`${scope}:${entry}:${entry ? visits[entry] ?? 0 : 0}:${historyRestore}:${link.profileId ?? ""}:${link.postId ?? ""}`}
    {...presentation} entry={entry} linkedProfile={link.profileId} linkedPost={link.postId} />;
}

function LogSurface({ embedded, requireSharedJournal, preserveInlineEditOn, entry, linkedProfile, linkedPost }:
  LogPresentation & { entry?: LogEntryKey; linkedProfile: string | null; linkedPost: string | null }) {
  const scope = useLogScope();
  const [state, setState] = useState<State | null>(null),
    [error, setError] = useState(""),
    [manager, setManager] = useState<{ edit?: string } | null>(null),
    [settings, setSettings] = useState(false),
    [entryOpen, setEntryOpen] = useState(false),
    [applyTarget, setApplyTarget] = useState<string | null>(null),
    [initialPost, setInitialPost] = useState<string | null>(null),
    [toast, setToast] = useState(""),
    [epoch, setEpoch] = useState(0),
    [switching, setSwitching] = useState(false);
  const guard = useRef<Guard>(null),
    owner = useRef<string | null>(null),
    generation = useRef(0);
  const visibleProfile = useRef<string | undefined>(undefined);
  const visibleSharedJournal = useRef(false);
  const visibleOrderRevision = useRef(0);
  const authIdentity = useRef<string | null | undefined>(undefined);
  const entered = useRef(false);
  const entryOrigin = useRef<HTMLElement | null>(null);
  const preferences = useRef<EntryProfiles | undefined>(undefined);
  const switchQueue = useRef<Promise<void> | null>(null);
  const switchGroup = useRef<symbol | null>(null);
  const confirmed = useRef<State | null>(null);
  const switchIntent = useRef(0);
  const register = useCallback((fn: Guard) => {
    guard.current = fn;
  }, []);
  const notify = useCallback((message: string) => setToast(message), []);
  const invalidate = useCallback(() => { generation.current++; }, []);
  const preserveInline = useCallback((target: EventTarget | null) =>
    entryControl(target) || !!preserveInlineEditOn?.(target), [preserveInlineEditOn]);
  const readPreferences = useCallback((next: State): State => {
    const known = preferences.current;
    if (known?.ownerId === next.ownerId && known.revision > (next.entryProfiles?.revision ?? -1)) {
      return { ...next, entryProfiles: known };
    }
    preferences.current = next.entryProfiles;
    return next;
  }, []);
  useEffect(() => {
    if (!toast) return;
    const timer = setTimeout(() => setToast(""), 4000);
    return () => clearTimeout(timer);
  }, [toast]);
  const refresh = useCallback(async () => {
    if (switchQueue.current) return;
    const seq = ++generation.current;
    try {
      const raw = await loadState(scope, AbortSignal.timeout(12000));
      if (seq !== generation.current ||
        (isAuthRequired() && authIdentity.current !== undefined && authIdentity.current !== raw.ownerId) ||
        (owner.current === raw.ownerId &&
        (raw.profileOrderRevision ?? 0) < visibleOrderRevision.current)) return;
      if (requireSharedJournal && raw.sharedJournal !== true) {
        setState(null);
        setSettings(false);
        setManager(null);
        setEntryOpen(false);
        setApplyTarget(null);
        guard.current = null;
        visibleProfile.current = undefined;
        visibleSharedJournal.current = false;
        setError("공용 LOG가 활성화되지 않아 이 화면에서 기록을 열 수 없습니다.");
        return;
      }
      if (entry && raw.entryProfiles?.ownerId !== raw.ownerId)
        throw new Error("진입 프로필 설정을 불러오지 못했습니다.");
      const sameOwner = owner.current === raw.ownerId;
      const entering = !sameOwner || !entered.current;
      const current = readPreferences(raw);
      const result = webLogSelection(current, entering ? linkedProfile : visibleProfile.current,
        entering && entry ? current.entryProfiles?.selections[entry] : undefined);
      const nextProfile = selectedProfile(result)?.id;
      const changing = visibleProfile.current !== nextProfile || visibleSharedJournal.current !== !!result.sharedJournal;
      if (owner.current === result.ownerId && changing && guard.current && !(await guard.current())) {
        notify("입력을 저장한 뒤 다시 시도해주세요.");
        return;
      }
      if (seq !== generation.current) return;
      if (owner.current && owner.current !== result.ownerId) {
        setEpoch((x) => x + 1);
        setManager(null);
        setSettings(false);
        setEntryOpen(false);
        setApplyTarget(null);
        guard.current = null;
      }
      if (entering) setInitialPost(linkedProfile === nextProfile ? linkedPost : null);
      else if (changing) setInitialPost(null);
      entered.current = true;
      rememberWebLogSelection(result);
      owner.current = result.ownerId;
      visibleOrderRevision.current = result.profileOrderRevision ?? 0;
      visibleProfile.current = nextProfile;
      visibleSharedJournal.current = !!result.sharedJournal;
      setState(result);
      setError("");
    } catch (e) {
      if (seq === generation.current) setError(errorText(e));
    }
  }, [entry, linkedPost, linkedProfile, notify, readPreferences, scope, requireSharedJournal]);
  useEffect(() => {
    const timer = setTimeout(() => void refresh(), 0);
    const sync = () => void refresh();
    const unsubscribe = subscribeProfiles(scope, sync);
    window.addEventListener("focus", sync);
    const supabase = createSupabaseBrowserClient();
    const { data } = supabase?.auth.onAuthStateChange((_event, session) => {
      const previous = authIdentity.current;
      authIdentity.current = session?.user.id ?? null;
      if (isAuthRequired() && authIdentity.current !== (owner.current ?? previous) && (owner.current || previous !== undefined)) {
        invalidate();
        owner.current = null;
        entered.current = false;
        preferences.current = undefined;
        switchQueue.current = null;
        switchGroup.current = null;
        setSwitching(false);
        setState(null);
        setManager(null);
        setSettings(false);
        setEntryOpen(false);
        setApplyTarget(null);
        setInitialPost(null);
        setToast("");
        setEpoch((x) => x + 1);
        guard.current = null;
        setTimeout(() => void refresh(), 0);
      }
    }) ?? { data: null };
    return () => {
      invalidate();
      switchGroup.current = null;
      clearTimeout(timer);
      window.removeEventListener("focus", sync);
      unsubscribe();
      data?.subscription.unsubscribe();
    };
  }, [invalidate, refresh, scope]);
  async function ready() {
    if (guard.current && !(await guard.current())) {
      notify("입력을 저장한 뒤 다시 시도해주세요.");
      return false;
    }
    return true;
  }
  useShellNavigationGuard(async (proceed) => {
    if (switchQueue.current) return;
    if (manager || settings || entryOpen) {
      notify("대화상자를 닫은 뒤 이동해주세요.");
      return;
    }
    if (await ready()) proceed();
  });
  async function activate(id: string) {
    if (!state || (!switchQueue.current && visibleProfile.current === id)) return;
    const ownerId = state.ownerId;
    const group = switchGroup.current ?? Symbol();
    if (!switchQueue.current) confirmed.current = state;
    switchGroup.current = group;
    const intent = ++switchIntent.current;
    generation.current++;
    setSwitching(true);
    const current = () => switchGroup.current === group && owner.current === ownerId;
    const latest = () => current() && intent === switchIntent.current;
    const show = (next: State) => {
      const nextProfile = selectedProfile(next)?.id;
      if (visibleProfile.current !== nextProfile) {
        setEpoch((x) => x + 1);
        setInitialPost(null);
        setApplyTarget(null);
      }
      visibleProfile.current = nextProfile;
      rememberWebLogSelection(next);
      setState(readPreferences(next));
      setError("");
    };
    // The active selection is a server preference. Serialize writes and only show
    // the latest intent so an older request cannot win in the UI or on reload.
    const job = (switchQueue.current ?? Promise.resolve()).then(async () => {
      if (!latest()) return;
      if (!(await ready())) throw new Error("입력을 저장한 뒤 다시 시도해주세요.");
      if (!latest()) return;
      try {
        const next = await activateWebLogProfile(state, id, scope);
        if (!current()) return;
        confirmed.current = next;
        if (latest()) show(next);
        notifyProfileChange(next.sharedJournal ? undefined : scope);
      } catch (failure) {
        if (!latest()) return;
        // A failed response might follow a successful write. Read back the
        // server preference, or retain the last acknowledged state offline.
        try {
          const next = await loadState(scope);
          if (current() && next.ownerId === ownerId && (!requireSharedJournal || next.sharedJournal))
            confirmed.current = webLogSelection(next, visibleProfile.current);
        } catch {
          // The next foreground refresh reconciles with the server.
        }
        if (!latest()) return;
        if (confirmed.current) show(confirmed.current);
        throw failure;
      }
    });
    switchQueue.current = job.catch(() => {});
    try {
      await job;
    } finally {
      if (latest()) {
        switchQueue.current = null;
        switchGroup.current = null;
        setSwitching(false);
      }
    }
  }
  async function manage(edit = false) {
    if (switchQueue.current || !(await ready())) return;
    setManager({
      edit: edit ? (state?.activeProfileId ?? undefined) : undefined,
    });
  }
  async function openSettings() {
    if (switchQueue.current) return;
    if (scope === "diet") { setManager({ edit: state?.activeProfileId ?? undefined }); return; }
    setSettings(true);
  }
  function openEntrySettings() {
    if (!entry || !state?.entryProfiles || switchQueue.current) return;
    entryOrigin.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    setEntryOpen(true);
  }
  function closeEntrySettings() {
    setEntryOpen(false);
    requestAnimationFrame(() => entryOrigin.current?.focus({ preventScroll: true }));
  }
  function entrySaved(next: EntryProfiles, previous: EntryProfiles) {
    if (next.ownerId !== owner.current || !entry) return;
    generation.current++;
    const current = preferences.current;
    const saved = current?.ownerId === next.ownerId && current.revision > next.revision ? current : next;
    preferences.current = saved;
    setState(old => old?.ownerId === next.ownerId ? { ...old, entryProfiles: saved } : old);
    const target = next.selections[entry];
    if (target === saved.selections[entry] && target !== previous.selections[entry]) {
      setApplyTarget(target && target !== visibleProfile.current ? target : null);
    }
    if (target && target !== previous.selections[entry] && target !== visibleProfile.current) setToast("");
    else notify("진입 프로필 설정을 저장했습니다.");
    notifyProfileChange();
    closeEntrySettings();
  }
  const profile = selectedProfile(state);
  const entryPrefs = state?.entryProfiles;
  const entryTarget = entry && entryPrefs ? entryPrefs.selections[entry] : null;
  const canConfigure = !!entry && !!entryPrefs;
  const entryMenu = canConfigure && <EntrySettingsButton menu open={openEntrySettings} disabled={switching} />;
  const titleSlot = canConfigure && typeof document !== "undefined" ? document.getElementById("log-entry-header-slot") : null;
  const liveApplyTarget = applyTarget && applyTarget === entryTarget && state?.profiles.some(p => p.id === applyTarget)
    ? applyTarget : null;
  const Content = embedded ? "div" : "main";
  return (
    <div className={embedded ? "pos-log page pos-log-embedded" : "pos-log page"}>
      <LogSymbols />
      {titleSlot && createPortal(<EntrySettingsButton open={openEntrySettings} disabled={switching} />, titleSlot)}
      {error && (
        <div className="error-banner" role="alert">
          {error}
          <button className="btn-quiet" onClick={() => void refresh()}>
            다시 시도
          </button>
        </div>
      )}
      {!state && !error && (
        <p className="busy-banner" role="status">
          LOG 불러오는 중…
        </p>
      )}
      {state && profile ? (
        <Timeline
          key={`${state.ownerId}:${profile.id}:${epoch}:${Boolean(state.sharedJournal)}`}
          state={state}
          profile={profile}
          embedded={embedded}
          preserveInlineEditOn={preserveInline}
          register={register}
          manage={manage}
          activate={(id) => void activate(id).catch((failure) => notify(errorText(failure)))}
          switching={switching}
          settings={openSettings}
          notify={notify}
          entrySettings={canConfigure ? openEntrySettings : undefined}
          entryTarget={entryTarget}
          titleEntrySettings={!titleSlot}
          linkedPost={initialPost}
        />
      ) : (
        state && (
          <>
            <header className="mobile-header">
              <button
                className="icon-btn"
                aria-label="LOG 설정"
                onClick={() => void openSettings()}
              >
                <Icon name="bars" />
              </button>
              <button
                className="mobile-logo"
                title="LOG 설정"
                onClick={() => void openSettings()}
              >
                LOG
              </button>
              <button
                className="icon-btn"
                aria-label="새 프로필 추가"
                onClick={() => setManager({})}
              >
                <Icon name="plus" />
              </button>
            </header>
            <Content className="center-shell">
              <div className="page-header">
                <h1>LOG</h1>
                {!titleSlot && canConfigure && <EntrySettingsButton open={openEntrySettings} />}
                <button
                  className="icon-btn"
                  title="LOG 설정"
                  onClick={() => void openSettings()}
                >
                  <Icon name="more" />
                </button>
              </div>
              <div className="profile-frame">
                <Empty
                  title="나의 첫 번째 LOG 프로필"
                  description="프로필을 만들고 나만의 기록을 시작하세요. 이전 브라우저 기록은 설정에서 직접 가져올 수 있습니다."
                />
                <button
                  className="btn-dark load-more"
                  onClick={() => setManager({})}
                >
                  ＋ 새 프로필 추가
                </button>
              </div>
            </Content>
          </>
        )
      )}
      {state && manager && (
        <ProfileManager
          state={state}
          entryProfile={entryTarget}
          entrySettings={entryMenu}
          suspended={entryOpen}
          prepare={ready}
          initialEdit={manager.edit}
          close={() => setManager(null)}
          change={(result) => {
            if (result.ownerId !== owner.current ||
              (result.profileOrderRevision ?? 0) < visibleOrderRevision.current) return;
            visibleOrderRevision.current = result.profileOrderRevision ?? 0;
            const next = webLogSelection(readPreferences(result), visibleProfile.current);
            rememberWebLogSelection(next);
            const changed = selectedProfile(next)?.id !== visibleProfile.current;
            visibleProfile.current = selectedProfile(next)?.id;
            generation.current++;
            setState(next);
            if (changed) {
              setEpoch((n) => n + 1);
              setInitialPost(null);
            }
          }}
          activate={activate}
        />
      )}{" "}
      {state && settings && scope === "blog" && (
        <Settings
          state={state}
          entrySettings={entryMenu}
          suspended={entryOpen}
          prepareMutation={ready}
          close={() => setSettings(false)}
          changed={refresh}
          notify={notify}
        />
      )}
      {entryOpen && state && entry && entryPrefs && (
        <EntryProfileDialog entry={entry} state={{ ...state, entryProfiles: entryPrefs }} scope={scope}
          close={closeEntrySettings} saved={entrySaved} reload={async () => {
            const next = await loadState(scope, AbortSignal.timeout(8000));
            void refresh();
            return next;
          }} />
      )}
      <div className="toast-host" aria-live="polite">
        {toast && <div className="toast">{toast}</div>}
        {liveApplyTarget && <div className="toast log-entry-apply">
          <span>다음 진입부터 설정한 프로필이 열립니다.</span>
          <button type="button" data-log-entry-control disabled={switching} onClick={() =>
            void activate(liveApplyTarget).then(() => setApplyTarget(null)).catch(failure => notify(errorText(failure)))
          }>지금 적용</button>
          <button type="button" aria-label="안내 닫기" data-log-entry-control onClick={() => setApplyTarget(null)}>×</button>
        </div>}
      </div>
    </div>
  );
}
