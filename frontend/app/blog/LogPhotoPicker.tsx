"use client";
import { useContext, useEffect, useRef, useState } from "react";
import {
  CalendarDays,
  Check,
  Clock3,
  FolderOpen,
  Grid2X2,
  Grid3X3,
  Maximize2,
  X,
} from "lucide-react";
import { createPortal } from "react-dom";
import { LogPhotoSourceContext } from "@/lib/log/scope";
import type { AttachmentQueue } from "@/lib/log/attachments";
import {
  addLocal,
  groupPhotos,
  loadLibrary,
  photoBlob,
  pickKey,
  resolvePicks,
  toggleGroup,
  type Pick,
  type Source,
  type LibraryItem,
  type LibraryPage,
} from "@/lib/log/photoLibrary";

const tabs = { daily: "일상", diet: "다이어트", all: "전체" };
type Tab = keyof typeof tabs;
const sources: Source[] = ["daily", "diet"];
function clock(time: string) {
  const hour = Number(time.slice(0, 2));
  return (hour < 12 ? "오전 " : "오후 ") + (hour % 12 || 12) + time.slice(2, 5);
}
function todayKst() {
  return new Intl.DateTimeFormat("sv-SE", { timeZone: "Asia/Seoul" }).format(
    new Date(),
  );
}
function dayLabel(date: string, today: string) {
  const day = new Date(date + "T00:00:00Z");
  const diff = (Date.parse(today) - +day) / 86400000;
  const prefix = diff === 0 ? "오늘 " : diff === 1 ? "어제 " : "";
  const year =
    today.slice(0, 4) === date.slice(0, 4) ? "" : date.slice(0, 4) + ".";
  return (
    prefix +
    year +
    (day.getUTCMonth() + 1) +
    "." +
    day.getUTCDate() +
    " (" +
    "일월화수목금토"[day.getUTCDay()] +
    ")"
  );
}
const describe = (p: Pick) =>
  p.source === "pc"
    ? p.file.name
    : tabs[p.source] + " " + p.date + " " + clock(p.time);

function createThumbnailLoader() {
  // Bound to the current composer queue. Never put media in persistent storage.
  const ready = new Map<string, Blob>();
  let bytes = 0;
  const waiting: (() => void)[] = [];
  let running = 0;
  const next = () => {
    if (running < 4) waiting.shift()?.();
  };
  return (owner: string, photo: LibraryItem, signal: AbortSignal) =>
    new Promise<Blob>((resolve, reject) => {
      const key = JSON.stringify([
        owner,
        pickKey(photo),
        photo.date,
        photo.time,
      ]);
      const hit = ready.get(key);
      if (hit) {
        ready.delete(key);
        ready.set(key, hit);
        resolve(hit);
        return;
      }
      waiting.push(() => {
        running++;
        void Promise.resolve()
          .then(() => {
            signal.throwIfAborted();
            return photoBlob(owner, photo, true, signal);
          })
          .then((blob) => {
            if (!signal.aborted && !ready.has(key)) {
              ready.set(key, blob);
              bytes += blob.size;
              while (ready.size > 80 || bytes > 12 * 1024 * 1024) {
                const oldest = ready.keys().next().value!;
                bytes -= ready.get(oldest)!.size;
                ready.delete(oldest);
              }
            }
            resolve(blob);
          }, reject)
          .finally(() => {
            running--;
            next();
          });
      });
      next();
    });
}

// The composer owns its queue. Never share blobs across accounts or profiles.
function createSession(owner: string) {
  return {
    owner,
    until: Date.now() + 30_000,
    thumbnail: createThumbnailLoader(),
    pages: new Map<Source, LibraryPage>(),
    pending: new Map<Source, Promise<LibraryPage>>(),
    dialogs: 0,
  };
}
type Session = ReturnType<typeof createSession>;
const sessions = new WeakMap<AttachmentQueue, Session>();
function sessionFor(queue: AttachmentQueue, owner: string) {
  const previous = sessions.get(queue);
  if (previous?.owner === owner && previous.until > Date.now()) return previous;
  const session = createSession(owner);
  sessions.set(queue, session);
  return session;
}

// Start only after the user enters the composer. Preload metadata, never originals.
export function useWarmPhotoPicker(owner: string, queue: AttachmentQueue, enabled: boolean) {
  const source = useContext(LogPhotoSourceContext);
  useEffect(() => {
    if (!enabled) return;
    const request = new AbortController();
    const timer = window.setTimeout(() => {
      const session = sessionFor(queue, owner);
      if (session.dialogs || session.pages.has(source) || session.pending.has(source)) return;
      const work = loadLibrary(owner, source, request.signal, "", "");
      session.pending.set(source, work);
      void work.then(page => {
        if (!request.signal.aborted) session.pages.set(source, page);
      }, () => {}).finally(() => {
        if (session.pending.get(source) === work) session.pending.delete(source);
      });
    }, 250);
    return () => {
      window.clearTimeout(timer);
      request.abort();
    };
  }, [owner, queue, source, enabled]);
}

function Photo({
  owner,
  item,
  loadThumbnail,
  large = false,
}: {
  owner: string;
  item: Pick;
  loadThumbnail: ReturnType<typeof createThumbnailLoader>;
  large?: boolean;
}) {
  const [src, setSrc] = useState<string>();
  const target = useRef<HTMLSpanElement>(null);
  useEffect(() => {
    let request: AbortController | undefined;
    let url: string | undefined;
    const release = () => {
      request?.abort();
      request = undefined;
      if (url) URL.revokeObjectURL(url);
      url = undefined;
    };
    const show = async () => {
      if (request) return;
      const controller = new AbortController();
      request = controller;
      try {
        const blob =
          item.source === "pc"
            ? item.file
            : await (large
                ? photoBlob(owner, item, false, controller.signal)
                : loadThumbnail(owner, item, controller.signal));
        if (controller.signal.aborted) return;
        url = URL.createObjectURL(blob);
        setSrc(url);
      } catch {
        if (!controller.signal.aborted) setSrc("");
      }
    };
    let observer: IntersectionObserver | undefined;
    if (large || !window.IntersectionObserver) void show();
    else {
      observer = new IntersectionObserver(
        ([entry]) => {
          if (entry.isIntersecting) void show();
          else if (request) {
            release();
            setSrc(undefined);
          }
        },
        { root: target.current?.closest(".lp-scroll"), rootMargin: "300px 0px" },
      );
      observer.observe(target.current!);
    }
    return () => {
      observer?.disconnect();
      release();
    };
  }, [owner, item, large, loadThumbnail]);
  return (
    <span className="lp-source" ref={target}>
      {src ? (
        // eslint-disable-next-line @next/next/no-img-element
        <img src={src} alt={describe(item)} onError={() => setSrc("")} />
      ) : src === "" ? (
        "불러오기 실패"
      ) : (
        <span className="lp-loading" aria-label="불러오는 중" />
      )}
    </span>
  );
}

function usePhotos(
  session: Session,
  source: Source,
  active: boolean,
  through = "",
  older = "",
) {
  const owner = session.owner;
  const [result, setResult] = useState<{
    through: string;
    cursor: string;
    page: LibraryPage;
  }>();
  const [failure, setFailure] = useState<{
    through: string;
    cursor: string;
    message: string;
  }>();
  const finished = result?.through === through && result.cursor === older;
  const error =
    failure?.through === through && failure.cursor === older
      ? failure.message
      : undefined;
  useEffect(() => {
    if (!active || finished || error) return;
    const request = new AbortController();
    const { signal } = request;
    const warmRequest = !through && !older ? session.pending.get(source) : undefined;
    const load = () => {
      signal.throwIfAborted();
      return loadLibrary(owner, source, signal, through, older);
    };
    (warmRequest ? warmRequest.catch(load) : load())
      .then((page) => {
        if (signal.aborted) return;
        if (!through && !older) session.pages.set(source, page);
        setResult((previous) => ({
          through,
          cursor: older,
          page: {
            ...page,
            items:
              older && previous?.through === through
                ? [...previous.page.items, ...page.items]
                : page.items,
          },
        }));
      })
      .catch((e) => {
        if (signal.aborted) return;
        session.pages.delete(source);
        setFailure({
          through,
          cursor: older,
          message:
            source === "daily" &&
            e instanceof Error &&
            e.message.includes("연결 설정")
              ? e.message
              : tabs[source] + " 갤러리에 연결할 수 없습니다.",
        });
      });
    return () => request.abort();
  }, [active, owner, source, through, older, finished, error, session]);
  // Always revalidate on reopen. Never keep stale rows after an error.
  const warm = !through && !older && !error ? session.pages.get(source) : undefined;
  const current = result?.through === through ? result.page : warm;
  return {
    items: current?.items,
    older: current?.older,
    waiting: !finished && !error,
    error,
    retry: () => setFailure(undefined),
  };
}

export function LogPhotoPicker(props: {
  owner: string;
  queue: AttachmentQueue;
  onClose: () => void;
}) {
  return <Picker key={props.owner} {...props} />;
}
function Picker({
  owner,
  queue,
  onClose,
}: {
  owner: string;
  queue: AttachmentQueue;
  onClose: () => void;
}) {
  const initialTab = useContext(LogPhotoSourceContext);
  const [tab, setTab] = useState<Tab>(initialTab);
  const [through, setThrough] = useState("");
  const [older, setOlder] = useState({ daily: "", diet: "" });
  const [session] = useState(() => sessionFor(queue, owner));
  useEffect(() => {
    session.dialogs++;
    return () => { session.dialogs--; };
  }, [session]);
  const loadThumbnail = session.thumbnail;
  // Fetch metadata for the other tab after the active request gets a head start.
  const [warmBoth, setWarmBoth] = useState(false);
  useEffect(() => {
    const timer = window.setTimeout(() => setWarmBoth(true), 300);
    return () => window.clearTimeout(timer);
  }, []);
  const library = {
    daily: usePhotos(session, "daily", tab !== "diet" || (warmBoth && !through && !older.daily), through, older.daily),
    diet: usePhotos(session, "diet", tab !== "daily" || (warmBoth && !through && !older.diet), through, older.diet),
  };
  const [largeGrid, setLargeGrid] = useState(false);
  const today = todayKst();
  const [count, setCount] = useState(6);
  const [picked, setPicked] = useState<Pick[]>([]);
  const [preview, setPreview] = useState<Pick | null>(null);
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const modal = useRef<HTMLDialogElement>(null);
  const input = useRef<HTMLInputElement>(null);
  const scroll = useRef<HTMLDivElement>(null);
  const earlier = useRef<HTMLButtonElement>(null);
  const more = useRef<HTMLButtonElement>(null);
  const previewTrigger = useRef<HTMLButtonElement>(null);
  const previewBack = useRef<HTMLButtonElement>(null);
  const transfer = useRef<AbortController | null>(null);
  const available = Math.max(0, queue.limit - queue.items.length);
  const visible = tab === "all" ? sources : [tab];
  const waiting = visible.some((source) => library[source].waiting);
  const groups = groupPhotos(
    visible.flatMap((source) => library[source].items ?? []),
    through,
  );
  const positions = new Map(picked.map((p, i) => [pickKey(p), i + 1]));
  useEffect(() => {
    const dialog = modal.current!;
    const trigger = document.activeElement;
    dialog.showModal();
    return () => {
      transfer.current?.abort();
      dialog.close();
      if (trigger instanceof HTMLElement && trigger.isConnected) {
        trigger.focus({ preventScroll: true });
      }
    };
  }, []);
  useEffect(() => {
    if (preview) previewBack.current?.focus();
    else previewTrigger.current?.focus();
  }, [preview]);
  useEffect(() => {
    if (!more.current || !window.IntersectionObserver) return;
    const observer = new IntersectionObserver(
      ([entry]) => {
        if (entry.isIntersecting) setCount((c) => c + 6);
      },
      { root: scroll.current },
    );
    observer.observe(more.current);
    return () => observer.disconnect();
  }, [count, groups.length]);
  const dailyNext = tab !== "diet" && !library.daily.error ? library.daily.older : null;
  const dietNext = tab !== "daily" && !library.diet.error ? library.diet.older : null;
  const hasNext = !!(dailyNext || dietNext);
  const canLoad = hasNext && !waiting && count >= groups.length && !preview;
  const loadEarlier = () => setOlder(previous => ({
    daily: dailyNext || previous.daily,
    diet: dietNext || previous.diet,
  }));
  useEffect(() => {
    if (!canLoad || !earlier.current || !window.IntersectionObserver) return;
    const observer = new IntersectionObserver(
      ([entry]) => {
        if (entry.isIntersecting) {
          observer.disconnect();
          setOlder(previous => ({
            daily: dailyNext || previous.daily,
            diet: dietNext || previous.diet,
          }));
        }
      },
      { root: scroll.current, rootMargin: "0px 0px 200px" },
    );
    observer.observe(earlier.current);
    return () => observer.disconnect();
  }, [canLoad, dailyNext, dietNext]);
  function reset() {
    setCount(6);
    setMessage("");
    if (scroll.current) scroll.current.scrollTop = 0;
  }
  function chooseDate(date: string) {
    setOlder({ daily: "", diet: "" });
    setThrough(date);
    reset();
  }
  function select(action: () => Pick[]) {
    if (transfer.current) return;
    try {
      setPicked(action());
      setMessage("");
    } catch (e) {
      setMessage((e as Error).message);
    }
  }
  function close() {
    transfer.current?.abort();
    onClose();
  }
  async function submit() {
    if (!picked.length || transfer.current) return;
    const controller = new AbortController();
    transfer.current = controller;
    setBusy(true);
    setMessage("");
    try {
      const files = await resolvePicks(
        owner,
        picked,
        controller.signal,
        queue.maxBytes,
      );
      if (controller.signal.aborted) return;
      if (queue.items.length + files.length > queue.limit)
        throw Error("첨부 가능한 사진 수를 확인해 주세요.");
      queue.add(files);
      onClose();
    } catch (e) {
      if (!controller.signal.aborted)
        setMessage(
          (e as Error).message.startsWith("첨부 가능한")
            ? (e as Error).message
            : "선택한 원본을 가져오지 못했습니다. 다시 시도하거나 해당 사진을 제외해 주세요.",
        );
    } finally {
      transfer.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }
  return createPortal(
    <dialog
      ref={modal}
      className="log-photo-picker"
      aria-label="사진 추가"
      onCancel={(e) => {
        e.preventDefault();
        if (preview) setPreview(null);
        else close();
      }}
      onKeyDown={(e) => e.stopPropagation()}
      onClick={(e) => e.stopPropagation()}
      onDragOver={(e) => {
        e.preventDefault();
        e.stopPropagation();
      }}
      onDrop={(e) => {
        e.preventDefault();
        e.stopPropagation();
      }}
    >
      <div className="lp-layout" hidden={!!preview}>
        <header>
          <strong>사진 추가</strong>
          <div className="lp-density">
            <button
              type="button"
              aria-pressed={!largeGrid}
              aria-label="모아 보기"
              title="모아 보기"
              onClick={() => setLargeGrid(false)}
            >
              <Grid3X3 size={18} />
            </button>
            <button
              type="button"
              aria-pressed={largeGrid}
              aria-label="크게 보기"
              title="크게 보기"
              onClick={() => setLargeGrid(true)}
            >
              <Grid2X2 size={18} />
            </button>
          </div>
          <button type="button" aria-label="닫기" onClick={close}>
            <X size={20} />
          </button>
        </header>
        <div className="lp-tools">
          <div className="lp-tabs">
            {(Object.keys(tabs) as Tab[]).map((t) => (
              <button
                type="button"
                key={t}
                aria-pressed={tab === t}
                onClick={() => {
                  setTab(t);
                  reset();
                }}
              >
                {tabs[t]}
              </button>
            ))}
            <button
              type="button"
              disabled={busy}
              onClick={() => input.current?.click()}
            >
              <FolderOpen size={16} />
              파일에서 선택
            </button>
            <input
              ref={input}
              hidden
              type="file"
              multiple
              accept="image/png,image/jpeg,image/webp"
              onChange={(e) => {
                const files = Array.from(e.currentTarget.files ?? []);
                e.currentTarget.value = "";
                select(() =>
                  addLocal(picked, files, available, queue.maxBytes),
                );
              }}
            />
          </div>
          <div className="lp-date">
            <label title="선택한 날짜와 이전 사진 보기">
              <CalendarDays size={16} />
              {through || "날짜 선택"}
              <input
                type="date"
                aria-label="이 날짜부터 이전 사진 보기"
                value={through}
                onChange={(e) => chooseDate(e.target.value)}
                onClick={(e) => {
                  try {
                    e.currentTarget.showPicker?.();
                  } catch {
                    /* Native fallback */
                  }
                }}
              />
            </label>
            <button type="button" onClick={() => chooseDate(todayKst())}>
              오늘
            </button>
            {through && (
              <button type="button" onClick={() => chooseDate("")}>
                전체 날짜
              </button>
            )}
          </div>
        </div>
        <div ref={scroll} className="lp-scroll" data-large={largeGrid}>
          {visible.map(
            (source) =>
              library[source].error && (
                <p key={source} role="alert">
                  {library[source].error}{" "}
                  <button type="button" onClick={library[source].retry}>
                    다시 시도
                  </button>
                </p>
              ),
          )}
          {waiting && !groups.length && (
            <div
              className="lp-skeleton"
              role="status"
              aria-label="사진을 불러오고 있습니다"
            >
              {Array.from({ length: 6 }, (_, i) => (
                <span key={i} className="lp-loading" />
              ))}
            </div>
          )}
          {!waiting &&
            !groups.length &&
            !visible.some((s) => library[s].error) && (
              <p>표시할 카메라 사진이 없습니다.</p>
            )}
          <div className="lp-days">
            {groups.slice(0, count).map(([date, items]) => (
              <section
                key={date}
                style={{ "--items": items.length } as React.CSSProperties}
                aria-label={date}
              >
                <div className="lp-heading">
                  <b>
                    <time dateTime={date} title={date}>
                      {dayLabel(date, today)}
                    </time>{" "}
                    <small>{items.length}장</small>
                  </b>
                  {items.length > 1 && (
                    <button
                      type="button"
                      disabled={busy}
                      onClick={() =>
                        select(() => toggleGroup(picked, items, available))
                      }
                    >
                      {items.every((p) => positions.has(pickKey(p))) ? (
                        <>
                          <Check size={14} />
                          선택 해제
                        </>
                      ) : (
                        "전체 선택"
                      )}
                    </button>
                  )}
                </div>
                <div className="lp-grid">
                  {items.map((p) => {
                    const n = positions.get(pickKey(p));
                    return (
                      <div key={pickKey(p)} className="lp-cell">
                        <button
                          type="button"
                          disabled={busy}
                          aria-label={describe(p)}
                          aria-pressed={!!n}
                          onClick={() =>
                            select(() => toggleGroup(picked, [p], available))
                          }
                        >
                          <Photo
                            item={p}
                            owner={owner}
                            loadThumbnail={loadThumbnail}
                          />
                          <span className="lp-time">
                            <Clock3 size={14} aria-hidden />
                            <time dateTime={p.date + "T" + p.time}>
                              {clock(p.time)}
                            </time>
                            {tab === "all" && <small>{tabs[p.source]}</small>}
                          </span>
                          <span className="lp-check">{n}</span>
                        </button>
                        <button
                          type="button"
                          aria-label={describe(p) + " 확대"}
                          onClick={(event) => {
                            previewTrigger.current = event.currentTarget;
                            setPreview(p);
                          }}
                        >
                          <Maximize2 size={15} />
                        </button>
                      </div>
                    );
                  })}
                </div>
              </section>
            ))}
          </div>
          {groups.length > count && (
            <button
              ref={more}
              type="button"
              onClick={() => setCount((c) => c + 6)}
            >
              이전 사진 더 보기
            </button>
          )}
          {hasNext && (
            <button
              type="button"
              ref={earlier}
              disabled={waiting}
              onClick={() => {
                loadEarlier();
                setCount((current) => Math.max(current, groups.length + 6));
              }}
            >
              {waiting
                ? "이전 사진 불러오는 중…"
                : "이전 " + (tab === "all" ? "" : tabs[tab] + " ") + "사진 불러오기"}
            </button>
          )}
        </div>
        {picked.length > 0 && (
          <div className="lp-strip">
            {picked.map((p, i) => (
              <button
                key={pickKey(p)}
                type="button"
                disabled={busy}
                title={describe(p)}
                aria-label={describe(p) + " 선택 해제"}
                onClick={() => select(() => picked.filter((x) => x !== p))}
              >
                {i + 1} ·{" "}
                {p.source === "pc"
                  ? p.file.name
                  : tabs[p.source] + " " + clock(p.time)}{" "}
                ×
              </button>
            ))}
          </div>
        )}
        {message && <div role="alert">{message}</div>}
        <footer>
          <span>
            <b>{picked.length}</b> / {available}장 선택
          </span>
          <button type="button" onClick={close}>
            취소
          </button>
          <button
            type="button"
            disabled={!picked.length || busy}
            onClick={() => void submit()}
          >
            {busy
              ? "가져오는 중…"
              : picked.length
                ? "사진 " + picked.length + "장 추가"
                : "사진 추가"}
          </button>
        </footer>
      </div>
      {preview && (
        <div className="lp-preview">
          <header>
            <strong>{describe(preview)}</strong>
            <button
              ref={previewBack}
              type="button"
              onClick={() => setPreview(null)}
            >
              돌아가기
            </button>
          </header>
          <Photo
            owner={owner}
            item={preview}
            loadThumbnail={loadThumbnail}
            large
          />
        </div>
      )}
    </dialog>,
    document.body,
  );
}
