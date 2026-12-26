"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { ApiError } from "@/lib/api/client";
import { command, mapRequest, type MapData, type Node } from "./data";

type Fields = Pick<Node, "title" | "body" | "summary" | "parentId">;
type Revision = { version: number; createdAt: string; document: Node | null };
const fields = ({ title, body, summary, parentId }: Node): Fields => ({ title, body, summary, parentId });

export default function DocumentEditor({ node, map, onSaved, onDirty, onClose, openLibrary, fullscreen, setFullscreen, relations }: {
  node: Node; map: MapData; onSaved: (node: Node) => void; onDirty: (dirty: boolean) => void;
  onClose: () => void; openLibrary: () => void; fullscreen: boolean; setFullscreen: (value: boolean) => void;
  relations?: React.ReactNode;
}) {
  const [value, setValue] = useState<Fields>(fields(node));
  const [baseline, setBaseline] = useState<Fields>(fields(node));
  const [status, setStatus] = useState("");
  const [conflict, setConflict] = useState<Node>();
  const [history, setHistory] = useState<Revision[]>();
  const [busy, setBusy] = useState(false);
  const [composing, setComposing] = useState(false);
  const [paused, setPaused] = useState(false);
  const active = useRef(false), revision = useRef(node.version);
  const request = useRef<{ fields: Fields; operationKey: string; expectedVersion: number } | null>(null);
  const dirty = JSON.stringify(baseline) !== JSON.stringify(value);
  useEffect(() => { onDirty(dirty || busy); }, [dirty, busy, onDirty]);

  const save = useCallback(async () => {
    if (active.current || composing || !value.title.trim() || conflict) return;
    if (!request.current && !dirty && revision.current > 0) return;
    const pending = request.current ?? { fields: value, operationKey: crypto.randomUUID(), expectedVersion: revision.current };
    request.current = pending;
    active.current = true;
    setBusy(true);
    setStatus("저장 중…");
    try {
      const saved = await command<Node>(map.ownerId, "node", {
        ...pending.fields, id: node.id, operationKey: pending.operationKey, expectedVersion: pending.expectedVersion,
      });
      request.current = null;
      revision.current = saved.version;
      setBaseline(pending.fields);
      setPaused(false);
      onSaved(saved);
      setStatus("저장 완료");
    } catch (error) {
      setPaused(true);
      setStatus(error instanceof Error ? error.message : "저장에 실패했습니다.");
      if (error instanceof ApiError && error.status < 500) request.current = null;
      if (error instanceof ApiError && error.status === 409) {
        try {
          const current = await mapRequest<MapData>(map.ownerId, "");
          setConflict(current.nodes[node.id]);
          if (!current.nodes[node.id] || current.nodes[node.id].archived) setStatus("문서가 보관되었습니다. 작성한 내용을 복사할 수 있습니다.");
        } catch { setStatus("원본을 가져올 수 없습니다. 입력을 유지합니다."); }
      }
    } finally {
      active.current = false;
      setBusy(false);
    }
  }, [composing, conflict, dirty, map.ownerId, node.id, onSaved, value]);

  useEffect(() => {
    if (!dirty || composing || paused || conflict || busy || request.current || !value.title.trim()) return;
    const timeout = window.setTimeout(() => void save(), 680);
    return () => window.clearTimeout(timeout);
  }, [busy, composing, conflict, dirty, paused, save, value.title]);
  useEffect(() => {
    const commandKey = (event: KeyboardEvent) => {
      if (!(event.metaKey || event.ctrlKey)) return;
      if (event.key.toLowerCase() === "s") {
        event.preventDefault();
        if (!event.isComposing) void save();
      }
      if (event.shiftKey && event.key === "Enter") {
        event.preventDefault();
        setFullscreen(!fullscreen);
      }
    };
    window.addEventListener("keydown", commandKey);
    return () => window.removeEventListener("keydown", commandKey);
  }, [fullscreen, save, setFullscreen]);
  const update = (next: Partial<Fields>) => { setPaused(false); setValue(previous => ({ ...previous, ...next })); };
  const composingEvents = { onCompositionStart: () => setComposing(true), onCompositionEnd: () => setComposing(false) };

  return <section className={`sm-panel sm-document ${fullscreen ? "sm-fullscreen" : ""}`} aria-label="노드 문서">
    <div className="sm-panel-head">
      <button onMouseDown={event => event.preventDefault()} onClick={() => setFullscreen(!fullscreen)}>{fullscreen ? "문서 패널로" : "전체화면"}</button>
      <button onClick={openLibrary}>연결 자료</button>
      <button disabled={!node.version} onClick={() => {
        if (history) { setHistory(undefined); return; }
        void mapRequest<{ items: Revision[] }>(map.ownerId, "/nodes/" + node.id + "/history")
          .then(value => setHistory(value.items)).catch(error => setStatus(error.message));
      }}>문서 기록</button>
      <button onClick={onClose} aria-label="문서 닫기">×</button>
    </div>
    <div className="sm-paper">
      <label>상위 주제<select value={value.parentId ?? ""} onChange={event => update({ parentId: event.target.value || null })}>
        <option value="">최상위 주제</option>
        {Object.values(map.nodes).filter(item => item.id !== node.id && !item.archived).map(item => <option key={item.id} value={item.id}>{item.title}</option>)}
      </select></label>
      <input aria-label="문서 제목" className="sm-doc-title" placeholder="주제 제목" maxLength={200} value={value.title}
        {...composingEvents} onChange={event => update({ title: event.target.value })} />
      <input aria-label="노드 요약" placeholder="요약" maxLength={1000} value={value.summary}
        {...composingEvents} onChange={event => update({ summary: event.target.value })} />
      <textarea aria-label="문서 본문" placeholder="배운 내용과 남은 질문을 적으세요." rows={13} maxLength={50000}
        value={value.body} {...composingEvents} onChange={event => update({ body: event.target.value })} />
      {history?.map(item => <details className="sm-row" key={item.version}>
        <summary>v{item.version} · {new Date(item.createdAt).toLocaleString("ko-KR")}</summary>
        <strong>{item.document?.title ?? "반영 취소됨"}</strong><pre>{item.document?.body}</pre>
      </details>)}
      {!!node.sessionIds?.length && <details><summary>연결된 학습 기록 {node.sessionIds.length}개</summary><ul>{node.sessionIds.map(id => <li key={id}>{id}</li>)}</ul></details>}
      {conflict && <div role="alert" className="sm-conflict">
        <strong>서버에 저장된 v{conflict.version}</strong>
        <p>{conflict.title}</p><pre>{conflict.body}</pre>
        <button onClick={() => {
          revision.current = conflict.version;
          setBaseline(fields(conflict));
          setConflict(undefined);
          setStatus("작성한 내용을 유지했습니다. 문서를 확인하고 저장하세요.");
        }}>작성한 내용 유지 후 다시 편집</button>
        <button onClick={() => {
          revision.current = conflict.version;
          setBaseline(fields(conflict));
          setValue(fields(conflict));
          setConflict(undefined);
          onSaved(conflict);
        }}>서버 내용 불러오기</button>
      </div>}
      {relations}
    </div>
    <footer className="sm-panel-footer">
      <span role="status">{status || (dirty ? "저장 대기" : node.version ? "저장됨" : "")}</span>
      <button className="sm-primary" onClick={() => void save()} disabled={busy || composing || !!conflict || !value.title.trim()}>저장</button>
    </footer>
  </section>;
}
