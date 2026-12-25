"use client";

import { useEffect, useState } from "react";
import { apiClient } from "@/lib/api/client";
import { allowedUrl, command, copyText, mapRequest, realId, type CoachVersion, type LibraryData, type MapData, type Node, type Reference } from "./data";

export default function Library({ map, node, panel, onNode, onReference, onCoach, onDirty }: {
  map: MapData; node?: Node; panel: "library" | "coach"; onNode: (node: Node) => void;
  onReference: (reference: Reference) => void; onCoach: (version: CoachVersion) => void; onDirty: (dirty: boolean) => void;
}) {
  const [data, setData] = useState<LibraryData>();
  const [retry, setRetry] = useState(0);
  const [query, setQuery] = useState("");
  const [title, setTitle] = useState(""), [memo, setMemo] = useState(""), [url, setUrl] = useState("");
  const [session, setSession] = useState("");
  const [prompt, setPrompt] = useState<string>();
  const [notice, setNotice] = useState("");
  const [busy, setBusy] = useState(false);
  const active = map.coach.at(-1);
  const original = active?.prompt ?? data?.coachPrompt ?? "";
  useEffect(() => { onDirty(busy || !!(title || memo || url || session) || (prompt !== undefined && prompt !== original)); }, [busy, memo, onDirty, original, prompt, session, title, url]);
  useEffect(() => {
    const controller = new AbortController();
    mapRequest<LibraryData>(map.ownerId, "/library", "GET", undefined, controller.signal).then(setData).catch(error => {
      if (!controller.signal.aborted) setNotice(error.message);
    });
    return () => controller.abort();
  }, [map.ownerId, retry]);
  async function run(task: () => Promise<void>) {
    if (busy) return;
    setBusy(true); setNotice("");
    try { await task(); } catch (error) { setNotice(error instanceof Error ? error.message : "저장에 실패했습니다."); }
    finally { setBusy(false); }
  }
  async function download(assetId: string, name: string) {
    const blob = await apiClient.scopedBlob("/api/study/assets/" + assetId + "/content", map.ownerId);
    const url = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = url; link.download = name; link.click();
    window.setTimeout(() => URL.revokeObjectURL(url), 30000);
  }
  async function register(input: Omit<Reference, "id">) {
    const reference = await command<Reference>(map.ownerId, "reference", { ...input, operationKey: crypto.randomUUID() });
    onReference(reference);
    return reference;
  }
  async function link(payload: { referenceId: string } | { sessionId: string }, linked: boolean) {
    if (!node) return;
    const result = await command<Node>(map.ownerId, "link", {
      ...payload, linked, id: node.id, expectedVersion: node.version, operationKey: crypto.randomUUID(),
    });
    onNode(result);
  }
  function matches(value: string) { return value.toLocaleLowerCase().includes(query.trim().toLocaleLowerCase()); }

  if (panel === "coach") return <div className="sm-panel-body">
    <form className="sm-form" onSubmit={event => {
      event.preventDefault();
      void run(async () => {
        const version = await command<CoachVersion>(map.ownerId, "coach", { expectedVersion: active?.version ?? 0, operationKey: crypto.randomUUID(), prompt: prompt ?? original });
        onCoach(version); setPrompt(undefined); setNotice("학습코치를 저장했습니다.");
      });
    }}>
      <label>활성 학습 프롬프트<textarea rows={12} maxLength={20000} value={prompt ?? original} onChange={event => setPrompt(event.target.value)} /></label>
      <div><button className="sm-primary" disabled={busy || prompt === undefined || prompt === original}>프롬프트 저장</button>
        <button type="button" onClick={() => void run(() => copyText(prompt ?? original))}>복사</button></div>
    </form>
    <h3>이전 버전</h3>
    {[...map.coach].reverse().map(version => <details key={version.version} className="sm-row">
      <summary>v{version.version} · {new Date(version.createdAt).toLocaleString("ko-KR")}</summary><pre>{version.prompt}</pre>
      {version.version !== active?.version && <button disabled={busy || prompt !== undefined} onClick={() => void run(async () => {
        const restored = await command<CoachVersion>(map.ownerId, "coach", { expectedVersion: active?.version ?? 0, operationKey: crypto.randomUUID(), restoreVersion: version.version });
        onCoach(restored); setNotice("새 버전으로 복원했습니다.");
      })}>새 버전으로 복원</button>}
    </details>)}
    {notice && <p role="status">{notice}</p>}
  </div>;

  return <div className="sm-panel-body">
    {node && <p>연결할 노드 · <strong>{node.title}</strong></p>}
    <label>자료 검색<input type="search" value={query} onChange={event => setQuery(event.target.value)} /></label>
    <h3>지도 자료</h3>
    {Object.values(map.references).filter(ref => matches(ref.title + " " + ref.memo)).map(ref => {
      const url = allowedUrl(ref.url), linked = node?.referenceIds.includes(ref.id) ?? false;
      return <div className="sm-row" key={ref.id}><strong>{ref.title}</strong>{ref.memo && <span>{ref.memo}</span>}
        <div>{url && <a href={url} target="_blank" rel="noreferrer">링크 열기</a>}
          {ref.assetId && <button disabled={busy} onClick={() => void run(() => download(ref.assetId!, ref.title))}>원본 다운로드</button>}
          {node && <button disabled={busy} onClick={() => void run(() => link({ referenceId: ref.id }, !linked))}>{linked ? "연결 해제" : "노드에 연결"}</button>}</div>
      </div>;
    })}
    <h3>기존 학습자료</h3>
    {!data && <button onClick={() => setRetry(value => value + 1)}>자료 다시 불러오기</button>}
    {data?.materials.filter(material => matches(material.title + " " + material.scope)).map(material => <div className="sm-row" key={material.id}>
      <strong>{material.title}</strong><span>{material.domain} {material.scope}</span>
      {node && !Object.values(map.references).some(ref => ref.materialId === material.id) &&
        <button disabled={busy} onClick={() => void run(async () => {
          const created = await register({ title: material.title, memo: material.scope ?? "", materialId: material.id });
          await link({ referenceId: created.id }, true);
        })}>자료 정보 연결</button>}
      {data.assets.filter(asset => asset.materialId === material.id).map(asset => {
        const name = asset.name ?? asset.displayName ?? material.title;
        const ref = Object.values(map.references).find(ref => ref.assetId === asset.id);
        return <div key={asset.id}>
          <button disabled={busy} onClick={() => void run(() => download(asset.id, name))}>{name} 다운로드</button>
          {node && !ref && <button disabled={busy} onClick={() => void run(async () => {
            const created = await register({ title: name, memo: "", assetId: asset.id });
            await link({ referenceId: created.id }, true);
          })}>지도에 연결</button>}
        </div>;
      })}
    </div>)}
    <form className="sm-form" onSubmit={event => {
      event.preventDefault();
      void run(async () => {
        if (url && !allowedUrl(url)) throw Error("http 또는 https 링크를 입력하세요.");
        const reference = await register({ title, memo, url: url || undefined });
        setTitle(""); setMemo(""); setUrl("");
        if (node) await link({ referenceId: reference.id }, true);
        setNotice("자료를 등록했습니다.");
      });
    }}>
      <h3>자료 등록</h3>
      <label>자료 제목<input maxLength={200} value={title} required onChange={event => setTitle(event.target.value)} /></label>
      <label>메모<textarea maxLength={4000} value={memo} onChange={event => setMemo(event.target.value)} /></label>
      <label>링크<input type="url" maxLength={2000} value={url} onChange={event => setUrl(event.target.value)} /></label>
      <button className="sm-primary" disabled={busy}>등록</button>
    </form>
    {node && <form className="sm-form" onSubmit={event => {
      event.preventDefault();
      const id = realId(session.trim());
      if (!id) { setNotice("학습 기록 ID를 확인하세요."); return; }
      void run(async () => { await link({ sessionId: id }, true); setSession(""); });
    }}>
      <label>학습 기록 ID<input value={session} maxLength={36} onChange={event => setSession(event.target.value)} /></label>
      <button disabled={busy || !session}>학습 기록 연결</button>
      {node.sessionIds?.map(id => <button type="button" key={id} disabled={busy} onClick={() => void run(() => link({ sessionId: id }, false))}>{id} 연결 해제</button>)}
    </form>}
    {notice && <p role="status">{notice}</p>}
  </div>;
}
