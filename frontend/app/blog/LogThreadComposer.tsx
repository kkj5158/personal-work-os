"use client";

import { useEffect, useRef, useState } from "react";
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

const maxParts = 20;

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

  useEffect(() => {
    if (drafts.length > 1) scrollArea.current?.lastElementChild?.scrollIntoView({ block: "nearest" });
  }, [drafts.length]);

  const valid = drafts.filter((draft) => draft.trim());
  async function save() {
    if (!thread || !valid.length || pending.current) return;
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
      if (failure instanceof ApiError && [400, 409, 413].includes(failure.status)) {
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
  const total = (thread?.parts.length ?? 0) + drafts.length;
  return (
    <Modal title={title} className="thread-composer" close={() => {
      if (!pending.current) close();
    }}>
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
            {drafts.map((draft, index) => {
              const position = thread.parts.length + index + 1;
              return (
                <li key={index} className="thread-part">
                  <Avatar owner={owner} profile={profile} size="avatar-sm" />
                  <div className="thread-part-content">
                    <label className="thread-part-meta" htmlFor={`thread-draft-${index}`}>
                      <b>이어 쓸 글</b>
                      <span>{position}/{total}</span>
                    </label>
                    <AutoTextarea
                      id={`thread-draft-${index}`}
                      aria-label={`이어 쓸 글 ${position}`}
                      placeholder="이어서 기록하기…"
                      maxLength={50000}
                      autoFocus={index > 0 && index === drafts.length - 1}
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
          <div className="thread-footer-actions">
            {thread ? (
              <button
                type="button"
                className="btn-quiet"
                disabled={attempt !== null || drafts.length >= maxParts || !drafts.at(-1)?.trim()}
                onClick={() => setDrafts((old) => [...old, ""])}
              >스레드에 추가</button>
            ) : error && (
              <button type="button" className="btn-quiet" onClick={() => {
                setError("");
                setReload((value) => value + 1);
              }}>다시 불러오기</button>
            )}
            <div className="thread-save-actions">
              <button type="button" className="btn-outline" disabled={saving} onClick={close}>취소</button>
              {thread && (
                <button type="submit" className="btn-dark" disabled={saving || !valid.length}>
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
