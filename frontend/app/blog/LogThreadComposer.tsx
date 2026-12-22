"use client";

import { useEffect, useRef, useState } from "react";
import { MAX_CONTINUATIONS, MAX_LOG_TEXT, submittedParts } from "@/lib/log/threadParts";
import { ApiError } from "@/lib/api/client";
import { useLogScope } from "@/lib/log/scope";
import {
  appendThread,
  errorText,
  loadThread,
  type LogThread,
  type Profile,
  type ThreadAppend,
} from "@/lib/log/api";
import { Avatar, AutoTextarea, Modal } from "./LogMedia";


export function LogThreadComposer({
  owner,
  profile,
  postId,
  close,
  saved,
}: {
  owner: string;
  profile: Profile;
  postId: string;
  close: () => void;
  saved: () => void;
}) {
  const scope = useLogScope();
  const [thread, setThread] = useState<LogThread | null>(null);
  const [drafts, setDrafts] = useState([""]);
  const [loadingMore, setLoadingMore] = useState(false);
  const [reload, setReload] = useState(0);
  const [error, setError] = useState("");
  const [saving, setSaving] = useState(false);
  const [attempt, setAttempt] = useState<ThreadAppend | null>(null);
  const pending = useRef(false);
  const alive = useRef(true);
  const scrollArea = useRef<HTMLOListElement>(null);

  useEffect(() => {
    let active = true;
    alive.current = true;
    loadThread(owner, profile.id, postId, scope)
      .then((result) => {
        if (active) setThread(result);
      })
      .catch((failure) => {
        if (active) setError(errorText(failure));
      });
    return () => {
      active = false;
      alive.current = false;
    };
  }, [owner, profile.id, postId, reload, scope]);

  function focusDraft(index: number) {
    requestAnimationFrame(() => {
      const field = document.getElementById(`thread-draft-${index}`);
      field?.focus({ preventScroll: true });
      field?.scrollIntoView({ block: "nearest" });
    });
  }
  async function loadMore() {
    if (!thread?.nextOffset || loadingMore) return;
    setLoadingMore(true);
    setError("");
    try {
      const page = await loadThread(owner, profile.id, postId, scope, thread.nextOffset);
      if (alive.current) setThread({
        ...page,
        parts: [...thread.parts, ...page.parts.filter(part => !thread.parts.some(old => old.id === part.id))],
      });
    } catch (failure) {
      if (alive.current) setError(errorText(failure));
    } finally {
      if (alive.current) setLoadingMore(false);
    }
  }
  useEffect(() => {
    if (thread && !thread.nextOffset && !drafts.some(Boolean)) focusDraft(0);
  }, [thread, drafts]);

  const valid = submittedParts(drafts);
  const oversized = drafts.some(part => part.length > MAX_LOG_TEXT);
  function cancel() {
    if (pending.current) return;
    if ((attempt || drafts.some(part => part.trim())) &&
      !window.confirm(attempt ? "저장 여부를 확인하지 못했습니다. 창을 닫을까요?" : "작성 중인 글을 지우고 닫을까요?")) return;
    close();
  }
  async function save() {
    if (!thread || thread.nextOffset || !valid?.length || oversized || pending.current) return;
    const request = attempt ?? { requestId: crypto.randomUUID(), parts: valid };
    pending.current = true;
    setSaving(true);
    setAttempt(request);
    setError("");
    try {
      await appendThread(owner, profile.id, postId, request, scope);
      if (alive.current) saved();
    } catch (failure) {
      if (!alive.current) return;
      if (failure instanceof ApiError && [400, 404, 409, 413, 422].includes(failure.status)) {
        setAttempt(null);
        setError(errorText(failure));
      } else {
        setError(`${errorText(failure)} 저장 결과를 확인하려면 다시 시도해주세요.`);
      }
    } finally {
      pending.current = false;
      if (alive.current) setSaving(false);
    }
  }

  const title = "스레드 이어 쓰기";
  const contextCount = thread?.total ?? thread?.parts.length ?? 0;
  const ready = !!thread && !thread.nextOffset;
  const total = contextCount + (ready ? drafts.length : 0);
  return (
    <Modal title={title} className="thread-composer" close={cancel}>
      <form onSubmit={(event) => {
        event.preventDefault();
        void save();
      }}>
        <h2 className="dialog-title">{title}</h2>
        {thread ? (
          <ol className="thread-parts" ref={scrollArea}>
            {thread.parts.map((part, index) => (
              <li key={part.id} className="thread-part">
                <Avatar owner={owner} profile={profile} size="avatar-sm" />
                <div className="thread-part-content">
                  <div className="thread-part-meta">
                    <b>{profile.name}</b>
                    <time dateTime={new Date(part.createdAt).toISOString()}>
                      {new Date(part.createdAt).toLocaleDateString("ko-KR")}
                    </time>
                    <span>{index + 1}/{total}</span>
                  </div>
                  <p className="post-body">{part.text || "사진 기록"}</p>
                  {part.images.length > 0 && <small>사진 {part.images.length}장</small>}
                </div>
              </li>
            ))}
            {!!thread.nextOffset && <li><button type="button" className="btn-quiet"
              disabled={loadingMore} onClick={() => void loadMore()}>
              {loadingMore ? "불러오는 중…" : "스레드 글 더 보기"}
            </button></li>}
            {ready && drafts.map((draft, index) => {
              const position = contextCount + index + 1;
              return (
                <li key={index} className="thread-part">
                  <Avatar owner={owner} profile={profile} size="avatar-sm" />
                  <div className="thread-part-content">
                    <label className="thread-part-meta" htmlFor={`thread-draft-${index}`}>
                      <b>이어 쓸 글</b>
                      <span>{position}/{total}</span>
                    </label>
                    {drafts.length > 1 && <button type="button" className="btn-quiet"
                      aria-label={`${position}번째 글 삭제`} disabled={attempt !== null}
                      onClick={() => {
                        if (draft.trim() && !window.confirm("작성한 이어 쓰기 글을 지울까요?")) return;
                        setDrafts(drafts.filter((_, i) => i !== index));
                        focusDraft(Math.max(0, index - 1));
                      }}>삭제</button>}
                    <AutoTextarea
                      id={`thread-draft-${index}`}
                      aria-label={`이어 쓸 글 ${position}`}
                      placeholder="이어서 기록하기…"
                      aria-invalid={draft.length > MAX_LOG_TEXT}
                      onKeyDown={event => {
                        if (!event.nativeEvent.isComposing && event.key === "Enter" && (event.ctrlKey || event.metaKey)) {
                          event.preventDefault();
                          void save();
                        }
                      }}
                      readOnly={attempt !== null}
                      value={draft}
                      onChange={(event) => {
                        const value = event.target.value;
                        setDrafts((old) => old.map((entry, i) => i === index ? value : entry));
                      }}
                    />
                  </div>
                </li>
              );
            })}
          </ol>
        ) : !error && <p role="status">스레드를 불러오는 중…</p>}
        <div className="thread-footer">
          {error && <p className="error-banner" role="alert">{error}</p>}
          {oversized && <p className="error-banner" role="alert">이어 쓸 글은 각 50,000자까지 입력할 수 있습니다.</p>}
          {valid === null && <p className="error-banner" role="alert">빈 글을 채우거나 삭제해주세요.</p>}
          <div className="thread-footer-actions">
            {ready ? (
              <button
                type="button"
                className="btn-quiet"
                disabled={attempt !== null || drafts.length >= MAX_CONTINUATIONS || !drafts.at(-1)?.trim()}
                onClick={() => {
                  setDrafts([...drafts, ""]);
                  focusDraft(drafts.length);
                }}
              >스레드에 추가</button>
            ) : !thread && error && (
              <button type="button" className="btn-quiet" onClick={() => {
                setError("");
                setReload((value) => value + 1);
              }}>다시 불러오기</button>
            )}
            <div className="thread-save-actions">
              <button type="button" className="btn-outline" disabled={saving} onClick={cancel}>취소</button>
              {ready && (
                <button type="submit" className="btn-dark" disabled={saving || oversized || !valid?.length}>
                  {saving ? "저장 중…" : attempt ? "다시 시도" : "저장"}
                </button>
              )}
            </div>
          </div>
        </div>
      </form>
    </Modal>
  );
}
