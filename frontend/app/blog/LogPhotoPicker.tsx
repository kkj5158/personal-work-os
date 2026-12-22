"use client";
import { useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { useLogScope } from "@/lib/log/scope";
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
} from "@/lib/log/photoLibrary";
import "./log-photo-picker.css";

const tabs = { daily: "일상", diet: "다이어트", all: "전체" };
type Tab = keyof typeof tabs;
const sources: Source[] = ["daily", "diet"];
const describe = (p: Pick) =>
  p.source === "pc"
    ? p.file.name
    : tabs[p.source] + " " + p.date + " " + p.time;
function Photo({
  owner,
  item,
  large = false,
}: {
  owner: string;
  item: Pick;
  large?: boolean;
}) {
  const [src, setSrc] = useState<string>();
  const target = useRef<HTMLSpanElement>(null);
  useEffect(() => {
    const controller = new AbortController();
    let url: string | undefined;
    const show = async () => {
      try {
        const blob =
          item.source === "pc"
            ? item.file
            : await photoBlob(owner, item, !large, controller.signal);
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
      observer = new IntersectionObserver(([entry]) => {
        if (entry.isIntersecting) {
          observer?.disconnect();
          void show();
        }
      });
      observer.observe(target.current!);
    }
    return () => {
      controller.abort();
      observer?.disconnect();
      if (url) URL.revokeObjectURL(url);
    };
  }, [owner, item, large]);
  return (
    <span className="lp-source" ref={target}>
      {src ? (
        // eslint-disable-next-line @next/next/no-img-element
        <img src={src} alt={describe(item)} onError={() => setSrc("")} />
      ) : src === "" ? (
        "불러오기 실패"
      ) : (
        "…"
      )}
    </span>
  );
}

function usePhotos(owner: string, source: Source, active: boolean) {
  const [items, setItems] = useState<LibraryItem[]>();
  const [error, setError] = useState<string>();
  useEffect(() => {
    if (!active || items || error) return;
    const request = new AbortController();
    const { signal } = request;
    loadLibrary(owner, source, signal)
      .then((rows) => {
        if (!signal.aborted) setItems(rows);
      })
      .catch((e) => {
        if (!signal.aborted)
          setError(
            source === "daily" &&
              e instanceof Error &&
              e.message.includes("연결 설정")
              ? e.message
              : tabs[source] + " 갤러리에 연결할 수 없습니다.",
          );
      });
    return () => request.abort();
  }, [active, owner, source, items, error]);
  return { items, error, retry: () => setError(undefined) };
}

export function LogPhotoPicker({
  owner,
  queue,
  onClose,
}: {
  owner: string;
  queue: AttachmentQueue;
  onClose: () => void;
}) {
  const scope = useLogScope();
  const [tab, setTab] = useState<Tab>(scope === "diet" ? "diet" : "daily");
  const library = {
    daily: usePhotos(owner, "daily", tab !== "diet"),
    diet: usePhotos(owner, "diet", tab !== "daily"),
  };
  const [through, setThrough] = useState("");
  const [count, setCount] = useState(6);
  const [picked, setPicked] = useState<Pick[]>([]);
  const [preview, setPreview] = useState<Pick | null>(null);
  const [message, setMessage] = useState("");
  const [busy, setBusy] = useState(false);
  const modal = useRef<HTMLDialogElement>(null);
  const input = useRef<HTMLInputElement>(null);
  const scroll = useRef<HTMLDivElement>(null);
  const more = useRef<HTMLButtonElement>(null);
  const transfer = useRef<AbortController | null>(null);
  const available = queue.limit - queue.items.length;
  const visible = tab === "all" ? sources : [tab];
  const waiting = visible.some(
    (source) => !library[source].items && !library[source].error,
  );
  const groups = groupPhotos(
    visible.flatMap((source) => library[source].items ?? []),
    through,
  );
  const positions = new Map(picked.map((p, i) => [pickKey(p), i + 1]));
  useEffect(() => {
    const dialog = modal.current!;
    dialog.showModal();
    return () => {
      transfer.current?.abort();
      dialog.close();
    };
  }, []);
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
  function reset() {
    setCount(6);
    setMessage("");
    if (scroll.current) scroll.current.scrollTop = 0;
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
          <button type="button" aria-label="닫기" onClick={close}>
            ×
          </button>
        </header>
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
              select(() => addLocal(picked, files, available, queue.maxBytes));
            }}
          />
        </div>
        <div className="lp-date">
          <input
            type="date"
            aria-label="이 날짜부터 이전 사진 보기"
            value={through}
            onChange={(e) => {
              setThrough(e.target.value);
              reset();
            }}
          />
          <button
            type="button"
            onClick={() => {
              setThrough(
                new Intl.DateTimeFormat("sv-SE", {
                  timeZone: "Asia/Seoul",
                }).format(new Date()),
              );
              reset();
            }}
          >
            오늘
          </button>
          {through && (
            <button
              type="button"
              onClick={() => {
                setThrough("");
                reset();
              }}
            >
              전체 날짜
            </button>
          )}
        </div>
        <div ref={scroll} className="lp-scroll">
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
          {waiting && <p role="status">사진을 불러오고 있습니다…</p>}
          {!waiting &&
            !groups.length &&
            !visible.some((s) => library[s].error) && (
              <p>표시할 카메라 사진이 없습니다.</p>
            )}
          {groups.slice(0, count).map(([date, items]) => (
            <section key={date}>
              <div className="lp-heading">
                <b>
                  {date} · {items.length}장
                </b>
                <button
                  type="button"
                  disabled={busy}
                  onClick={() =>
                    select(() => toggleGroup(picked, items, available))
                  }
                >
                  {items.every((p) => positions.has(pickKey(p)))
                    ? "선택 해제"
                    : "전체 선택"}
                </button>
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
                        <Photo item={p} owner={owner} />
                        <span className="lp-time">
                          {tab === "all" && tabs[p.source] + " "}
                          {p.time.slice(0, 5)}
                        </span>
                        <span className="lp-check">{n}</span>
                      </button>
                      <button
                        type="button"
                        aria-label={describe(p) + " 확대"}
                        onClick={() => setPreview(p)}
                      >
                        ⤢
                      </button>
                    </div>
                  );
                })}
              </div>
            </section>
          ))}
          {groups.length > count && (
            <button
              ref={more}
              type="button"
              onClick={() => setCount((c) => c + 6)}
            >
              이전 사진 더 보기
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
                  : tabs[p.source] + " " + p.time.slice(0, 5)}{" "}
                ×
              </button>
            ))}
          </div>
        )}
        {message && <div role="alert">{message}</div>}
        <footer>
          <span>
            {picked.length} / {available}장
          </span>
          <button type="button" onClick={close}>
            취소
          </button>
          <button
            type="button"
            disabled={!picked.length || busy}
            onClick={() => void submit()}
          >
            {busy ? "가져오는 중…" : "사진 " + picked.length + "장 추가"}
          </button>
        </footer>
      </div>
      {preview && (
        <div className="lp-preview">
          <header>
            <strong>{describe(preview)}</strong>
            <button type="button" onClick={() => setPreview(null)}>
              돌아가기
            </button>
          </header>
          <Photo owner={owner} item={preview} large />
        </div>
      )}
    </dialog>,
    document.body,
  );
}
