"use client";

import { useEffect, useRef, useState } from "react";
import { ApiError } from "@/lib/api/client";
import { copyText, kindLabel, mapRequest, readDraft, type Change, type Draft, type MapData } from "./data";

function changedText(before: string, after: string) {
  let start = 0, end = 0;
  const size = Math.min(before.length, after.length);
  while (start < size && before[start] === after[start]) start++;
  while (end < size - start && before[before.length - end - 1] === after[after.length - end - 1]) end++;
  const render = (text: string) => <>{text.slice(0, start)}{start < text.length - end && <mark>{text.slice(start, text.length - end)}</mark>}{end > 0 && text.slice(-end)}</>;
  return [render(before), render(after)];
}

export default function Review({ map, draft, onDraft, selected, onSelect, onDirty, onClose, onApplied, reloadMap, onBranch, preview, setPreview }: {
  map: MapData; draft: Draft; onDraft: (draft: Draft) => void; selected: string; onSelect: (id: string) => void;
  onDirty: (value: boolean) => void; onClose: () => void; onApplied: () => Promise<void>; reloadMap: () => Promise<void>;
  onBranch: () => void; preview: boolean; setPreview: (value: boolean) => void;
}) {
  const [mode, setMode] = useState<"list" | "compare" | "notes" | "history">("list");
  const [note, setNote] = useState(draft.note);
  const [edit, setEdit] = useState<Change>();
  const [confirm, setConfirm] = useState(false);
  const [notice, setNotice] = useState("");
  const [incoming, setIncoming] = useState<Draft>();
  const [working, setWorking] = useState(false);
  const [unconfirmed, setUnconfirmed] = useState("");
  const pending = useRef<{ name: string; payload: Record<string, unknown> } | null>(null);
  const dialog = useRef<HTMLDialogElement>(null);
  const dirty = !!edit || note !== draft.note || working || !!unconfirmed;
  useEffect(() => { onDirty(dirty); }, [dirty, onDirty]);
  useEffect(() => {
    if (draft.state === "HELD" || draft.state === "APPLIED") return;
    let active = true, running = false;
    const poll = async () => {
      if (!active || running || document.visibilityState !== "visible") return;
      running = true;
      try {
        const next = await readDraft(map.ownerId, draft.id);
        if (!active || (next.revision === draft.revision && next.state === draft.state && next.note === draft.note)) return;
        if (dirty || confirm) setIncoming(next);
        else { onDraft(next); setNote(next.note); }
      } catch { /* Manual retry remains available when the connection recovers. */ }
      finally { running = false; }
    };
    const timer = window.setInterval(() => void poll(), 3500);
    document.addEventListener("visibilitychange", poll);
    return () => { active = false; window.clearInterval(timer); document.removeEventListener("visibilitychange", poll); };
  }, [confirm, dirty, draft.id, draft.note, draft.revision, draft.state, map.ownerId, onDraft]);
  useEffect(() => {
    if (confirm && !dialog.current?.open) dialog.current?.showModal();
    if (!confirm && dialog.current?.open) dialog.current.close();
  }, [confirm]);
  const change = draft.changes.find(item => item.id === selected) ?? draft.changes[0];
  const [oldTitle, newTitle] = changedText(change?.before?.title ?? "", change?.kind === "ARCHIVE" ? "" : change?.title ?? change?.before?.title ?? "");
  const [oldBody, newBody] = changedText(change?.before?.body ?? "", change?.kind === "ARCHIVE" ? "" : change?.body ?? change?.before?.body ?? "");
  const parentName = (id?: string | null) => id ? draft.changes.find(item => item.id === id)?.title || map.nodes[id]?.title || "상위 주제" : "최상위 주제";

  async function send(name: string, data: Record<string, unknown> = {}) {
    if (working) return;
    setNotice("");
    let request = pending.current;
    if (request && request.name !== name) { setNotice("결과를 확인하지 못한 요청을 먼저 재시도하세요."); return; }
    request ??= { name, payload: { operationKey: crypto.randomUUID(), expectedDraftRevision: draft.revision, ...data } };
    pending.current = request;
    setUnconfirmed(request.name);
    setWorking(true);
    try {
      if (name === "apply") {
        await mapRequest(map.ownerId, "/drafts/" + draft.id + "/apply", "POST", request.payload);
        pending.current = null;
        setUnconfirmed("");
        setConfirm(false);
        await onApplied();
      } else {
        const path = name === "change" ? "/proposals" : "/drafts/" + draft.id + "/" + name;
        const next = await mapRequest<Draft>(map.ownerId, path, "POST", request.payload);
        pending.current = null;
        setUnconfirmed("");
        onDraft(next);
        setNote(next.note);
        setEdit(undefined);
        setConfirm(false);
        setIncoming(undefined);
        setNotice("저장했습니다.");
      }
    } catch (error) {
      if (error instanceof ApiError && error.status < 500) {
        pending.current = null;
        setUnconfirmed("");
      }
      if (error instanceof ApiError && error.status === 409) {
        setConfirm(false);
        try { setIncoming(await readDraft(map.ownerId, draft.id)); } catch { /* Keep local input. */ }
        void reloadMap().catch(() => {});
      }
      setNotice(error instanceof Error ? error.message : "저장에 실패했습니다.");
    } finally { setWorking(false); }
  }
  function saveChange(value: Change) {
    const { id, kind, baseVersion, title, body, summary, parentId } = value;
    void send("change", { mapId: map.mapId, draftId: draft.id, changes: [{ id, kind, baseVersion, title, body, summary, parentId }] });
  }
  function beginEdit(item: Change) {
    setEdit({ ...item, kind: item.kind === "ARCHIVE" ? "UPDATE" : item.kind, title: item.title ?? item.before?.title ?? "",
      body: item.body ?? item.before?.body ?? "", summary: item.summary ?? item.before?.summary ?? "",
      parentId: item.parentId === undefined ? item.before?.parentId ?? null : item.parentId });
  }
  const locked = working || draft.state === "APPLIED" || !!unconfirmed;

  return <section className="sm-panel sm-review" aria-label="초안 검토">
    <header className="sm-panel-head"><div><h2>초안 검토 <small>v{draft.revision}</small></h2>
      <span>{draft.state === "HELD" ? "보류 중" : draft.state === "APPLIED" ? "반영됨" : "검토 중"}</span></div>
      <button onClick={() => void copyText(draft.id).then(() => setNotice("초안 ID를 복사했습니다."), () => setNotice("복사할 수 없습니다."))}>ID 복사</button>
      <button onClick={onClose} aria-label="초안 닫기">×</button>
    </header>
    <nav className="sm-panel-tabs" aria-label="검토 보기">
      <button aria-pressed={mode === "list"} onClick={() => setMode("list")}>변경 목록 {draft.changes.length}</button>
      <button aria-pressed={mode === "compare"} onClick={() => setMode("compare")}>문서 비교</button>
      <button aria-pressed={mode === "notes"} onClick={() => setMode("notes")}>검토 메모</button>
      <button aria-pressed={mode === "history"} onClick={() => setMode("history")}>버전 기록</button>
    </nav>
    <div className="sm-panel-body">
      {incoming && <div role="alert" className="sm-conflict">
        <p>{incoming.revision > draft.revision ? `새 제안 v${incoming.revision}이 도착했습니다.` : "서버에 저장된 검토 상태를 확인하세요."}</p>
        <button disabled={working} onClick={() => {
          onDraft(incoming);
          if (note === draft.note) setNote(incoming.note);
          setIncoming(undefined);
        }}>최신 버전 열기</button>
      </div>}
      {mode === "list" && <>
        <div className="sm-panel-tabs"><button aria-pressed={!preview} onClick={() => setPreview(false)}>기존 지도</button>
          <button aria-pressed={preview} onClick={() => setPreview(true)}>변경 미리보기</button><button onClick={onBranch}>가지 / 전체</button></div>
        {draft.changes.map(item => <button className="sm-row" key={item.id} aria-pressed={change?.id === item.id}
          onClick={() => onSelect(item.id)} onDoubleClick={() => setMode("compare")}>
          <small>{kindLabel[item.kind]}</small><strong>{item.title || item.before?.title || map.nodes[item.id]?.title}</strong>
          <span>{parentName(item.parentId === undefined ? item.before?.parentId : item.parentId)}</span>
        </button>)}
        {!!change && <button onClick={() => setMode("compare")}>선택 문서 비교</button>}
      </>}
      {mode === "compare" && change && <>
        <label>비교할 문서<select value={change.id} onChange={event => onSelect(event.target.value)}>
          {draft.changes.map(item => <option key={item.id} value={item.id}>{item.title || item.before?.title || item.id}</option>)}
        </select></label>
        <div className="sm-compare">
          <article><small>기존 문서</small><h3>{change.before ? oldTitle : "새 문서"}</h3><pre>{oldBody}</pre></article>
          <article><small>{kindLabel[change.kind]} 제안</small><h3>{change.kind === "ARCHIVE" ? "보관 예정" : newTitle}</h3>
            <pre>{newBody}</pre></article>
        </div>
        <button disabled={locked} onClick={() => beginEdit(change)}>초안 직접 수정</button>
        <button disabled={locked} onClick={() => saveChange({ id: change.id, kind: "KEEP", baseVersion: change.baseVersion })}>원본 유지</button>
        {map.nodes[change.id] && map.nodes[change.id].version !== change.baseVersion &&
          <button disabled={locked} onClick={() => {
            beginEdit(change);
            setEdit(value => value && ({ ...value, baseVersion: map.nodes[change.id].version }));
          }}>최신 원본 기준으로 다시 편집</button>}
      </>}
      {edit && <form className="sm-form" onSubmit={event => { event.preventDefault(); saveChange(edit); }}>
        <label>제목<input required maxLength={200} value={edit.title ?? ""} onChange={event => setEdit({ ...edit, title: event.target.value })} /></label>
        <label>본문<textarea maxLength={50000} rows={8} value={edit.body ?? ""} onChange={event => setEdit({ ...edit, body: event.target.value })} /></label>
        <label>상위 주제<select value={edit.parentId ?? ""} onChange={event => setEdit({ ...edit, parentId: event.target.value || null })}>
          <option value="">최상위 주제</option>
          {Object.values(map.nodes).filter(node => !node.archived && node.id !== edit.id).map(node => <option key={node.id} value={node.id}>{node.title}</option>)}
          {draft.changes.filter(item => item.kind === "ADD" && item.id !== edit.id).map(item => <option key={item.id} value={item.id}>{item.title}</option>)}
        </select></label>
        <div><button className="sm-primary" disabled={locked || !!incoming}>초안 저장</button> <button type="button" onClick={() => setEdit(undefined)}>닫기</button></div>
      </form>}
      {mode === "notes" && <form className="sm-form" onSubmit={event => { event.preventDefault(); void send("note", { note, previousNote: draft.note }); }}>
        <label>나만 보는 검토 메모<textarea maxLength={12000} rows={7} value={note} onChange={event => setNote(event.target.value)} /></label>
        <button disabled={locked || note === draft.note}>메모 저장</button>
      </form>}
      {mode === "history" && draft.history.map(row => <div key={row.revision} className="sm-row">
        <strong>v{row.revision}</strong><span>{row.actor === "ORBIT" ? "오르빗" : "웹"} · {new Date(row.createdAt).toLocaleString("ko-KR")}</span>
        {row.revision !== draft.revision && <button disabled={locked || dirty} onClick={() => void send("restore", { revision: row.revision })}>새 버전으로 복원</button>}
      </div>)}
    </div>
    <footer className="sm-panel-footer">
      <span role="status">{notice}</span>
      {unconfirmed && !working && <button onClick={() => void send(unconfirmed)}>이전 요청 재시도</button>}
      {draft.state !== "APPLIED" && <>
        <button disabled={locked || dirty} onClick={() => void send(draft.state === "HELD" ? "resume" : "hold")}>{draft.state === "HELD" ? "검토 재개" : "보류"}</button>
        <button className="sm-primary" disabled={locked || dirty || !!incoming || draft.state !== "OPEN" || !draft.changes.length}
          onClick={() => setConfirm(true)}>반영 검토</button>
      </>}
    </footer>
    <dialog ref={dialog} className="sm-dialog" onCancel={event => { event.preventDefault(); if (!working) setConfirm(false); }}>
      <h2>초안 v{draft.revision} 반영</h2>
      <p>{draft.changes.length}개 변경을 지도에 반영합니다.</p>
      <ul>{draft.changes.map(item => <li key={item.id}>{kindLabel[item.kind]} · {item.title || item.before?.title || item.id}</li>)}</ul>
      {incoming && <p role="alert">새 버전이 도착했습니다. 검토 화면에서 확인하세요.</p>}
      {notice && <p role="status">{notice}</p>}
      <div className="sm-panel-footer">
        <button autoFocus disabled={working} onClick={() => setConfirm(false)}>더 검토하기</button>
        <button className="sm-primary" disabled={working || !!incoming} onClick={() => void send("apply", { confirmed: true })}>확정하고 반영</button>
      </div>
    </dialog>
  </section>;
}
