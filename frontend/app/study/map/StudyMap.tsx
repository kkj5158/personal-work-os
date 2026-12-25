"use client";

import "./map.css";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import { ArrowLeft, BookOpen, Clock3, FileText, GitPullRequest, Layers, Map, Plus, Search } from "lucide-react";
import { useShellNavigationGuard } from "@/components/GlobalTabs";
import Canvas from "./Canvas";
import DocumentEditor from "./DocumentEditor";
import Library from "./Library";
import Review from "./Review";
import { command, copyText, fetchMap, mapRequest, readDraft, realId, withProposal, type Application, type Draft, type MapData, type Node, type Position } from "./data";

type Panel = "document" | "library" | "coach" | "drafts" | "applications" | "search" | "";
const discard = "저장하지 않은 입력이 있습니다. 이 화면에서 나갈까요?";

export default function StudyMap() {
  const router = useRouter(), query = useSearchParams();
  const book = realId(query.get("draft")), prior = query.get("from");
  const back = prior && /^\/study(?:\?(?:tab=(?:history|log)(?:&historyDate=\d{4}-\d{2}-\d{2})?))?$/.test(prior) ? prior : "/study";
  const [data, setData] = useState<MapData>();
  const [panel, setPanel] = useState<Panel>("");
  const [nodeId, setNodeId] = useState(""), [newNode, setNewNode] = useState<Node>();
  const [draft, setDraft] = useState<Draft>();
  const [selection, select] = useState("");
  const [preview, setPreview] = useState(true);
  const [branch, setBranch] = useState("");
  const [fullscreen, setFullscreen] = useState(false);
  const [reframe, setReframe] = useState(0);
  const [dirty, setDirty] = useState(false);
  const [error, setError] = useState("");
  const [search, setSearch] = useState("");
  const [draftCode, setDraftCode] = useState("");
  const [applied, setApplied] = useState<Application[]>([]);
  const [archived, setArchived] = useState<Record<string, Node | null>>();
  const [undo, setUndo] = useState<Application>();
  const undoKey = useRef<string | null>(null), positionBusy = useRef(new Set<string>());
  const documentNode = newNode ?? data?.nodes[nodeId];

  useEffect(() => {
    const controller = new AbortController();
    fetchMap(controller.signal).then(setData).catch(reason => { if (!controller.signal.aborted) setError(reason.message); });
    return () => controller.abort();
  }, []);
  const owner = data?.ownerId;
  useEffect(() => {
    if (!owner || !book) return;
    const controller = new AbortController();
    readDraft(owner, book, controller.signal).then(value => {
      setDraft(value); select(value.changes[0]?.id ?? ""); setPanel(""); setDirty(false);
    }).catch(reason => { if (!controller.signal.aborted) setError(reason.message); });
    return () => controller.abort();
  }, [book, owner]);
  useEffect(() => {
    if (!dirty) return;
    const url = location.href;
    const unload = (event: BeforeUnloadEvent) => { event.preventDefault(); event.returnValue = ""; };
    const pop = () => { if (!window.confirm(discard)) window.history.pushState(null, "", url); };
    window.addEventListener("beforeunload", unload);
    window.addEventListener("popstate", pop, { capture: true });
    return () => { window.removeEventListener("beforeunload", unload); window.removeEventListener("popstate", pop, { capture: true }); };
  }, [dirty]);
  useShellNavigationGuard(proceed => { if (!dirty || window.confirm(discard)) return proceed(); }, dirty);

  const allowed = () => !dirty || window.confirm(discard);
  const setDraftUrl = (id?: string) => {
    const params = new URLSearchParams(location.search);
    if (id) params.set("draft", id);
    else params.delete("draft");
    window.history.replaceState(null, "", "/study/map" + (params.size ? "?" + params : ""));
  };
  function show(next: Panel) {
    if (panel === next || !allowed()) return;
    setDirty(false); setFullscreen(false); setDraft(undefined); setDraftUrl(); setBranch(""); setPanel(next);
    setNewNode(undefined); setError("");
    if (next === "drafts" && owner) void refresh().catch(reason => setError(reason.message));
    if (next === "applications" && owner) {
      setArchived(undefined);
      void refreshApplications(owner).catch(reason => setError(reason.message));
    }
  }
  function openNode(id: string) {
    if (draft) { select(id); return; }
    if (nodeId === id && panel === "document") return;
    if (!allowed()) return;
    setDirty(false); setFullscreen(false); setNewNode(undefined); setNodeId(id); setPanel("document");
  }
  function createNode(parent?: string) {
    if (!allowed()) return;
    const id = crypto.randomUUID();
    setDirty(false); setFullscreen(false); setDraft(undefined); setDraftUrl(); setBranch(""); setNodeId(id); setPanel("document");
    setNewNode({ id, title: "", body: "", summary: "", parentId: parent ?? null, version: 0, archived: false, referenceIds: [] });
  }
  async function refresh() {
    if (!owner) return;
    setData(await mapRequest<MapData>(owner, ""));
  }
  async function refreshApplications(ownerId: string) {
    const result = await mapRequest<{ items: Application[] }>(ownerId, "/applications");
    setApplied(result.items);
  }
  const adoptNode = useCallback((saved: Node) => {
    setData(value => value && ({ ...value, nodes: { ...value.nodes, [saved.id]: saved } }));
    setNewNode(value => value?.id === saved.id ? undefined : value);
  }, []);
  const adoptDraft = useCallback((next: Draft) => {
    setDraft(next);
    setData(value => value && ({ ...value, drafts: [next, ...value.drafts.filter(item => item.id !== next.id)] }));
  }, []);
  function openDraft(id: string) {
    if (!owner || !realId(id) || !allowed()) return;
    setError(""); setDirty(false); setFullscreen(false); setNewNode(undefined); setPanel("");
    if (book === id) void readDraft(owner, id).then(adoptDraft).catch(reason => setError(reason.message));
    else setDraftUrl(id);
    setBranch(""); setPreview(true);
  }
  function close() {
    if (!allowed()) return;
    setDirty(false); setPanel(""); setDraft(undefined); setDraftUrl(); setNewNode(undefined); setFullscreen(false); setBranch("");
  }
  function move(id: string, point: { x: number; y: number }, collapsed: boolean) {
    if (!data || positionBusy.current.has(id)) return;
    positionBusy.current.add(id);
    setError("");
    void command<Position>(data.ownerId, "position", {
      id, x: point.x, y: point.y, collapsed, expectedVersion: data.positions[id]?.version ?? 0, operationKey: crypto.randomUUID(),
    })
      .then(saved => setData(value => value && ({ ...value, positions: { ...value.positions, [saved.id]: saved } })))
      .catch(reason => setError(reason.message)).finally(() => positionBusy.current.delete(id));
  }
  useEffect(() => {
    function key(event: KeyboardEvent) {
      if (event.defaultPrevented || event.isComposing) return;
      if (event.key === "Escape" && !document.querySelector("dialog[open]")) {
        if (fullscreen) setFullscreen(false);
        else if (!dirty || window.confirm(discard)) {
          setDirty(false); setPanel(""); setDraft(undefined); setNewNode(undefined); setBranch("");
          const params = new URLSearchParams(location.search);
          params.delete("draft");
          window.history.replaceState(null, "", "/study/map" + (params.size ? "?" + params : ""));
        }
      }
      if (event.key === "/" && !/INPUT|TEXTAREA|SELECT/.test((event.target as Element)?.tagName ?? "") && !dirty && !draft) {
        event.preventDefault(); setPanel("search");
      }
    }
    window.addEventListener("keydown", key);
    return () => window.removeEventListener("keydown", key);
  }, [dirty, draft, fullscreen]);
  const visible = useMemo(() => data ? draft && preview ? withProposal(data.nodes, draft.changes) : data.nodes : {}, [data, draft, preview]);
  const titles = Object.values(visible).filter(node => !node.archived);
  const panelTitle = { search: "지도 검색", library: "학습자료", coach: "학습코치", drafts: "초안 검토", applications: "반영 기록", document: "", "": "" }[panel];

  return <div className="study-map">
    <header className="sm-top">
      <div className="sm-brand"><button aria-label={draft ? "전체 지도로 돌아가기" : "POS로 돌아가기"} onClick={() => {
        if (draft) close();
        else if (allowed()) { setDirty(false); router.push(back); }
      }}><ArrowLeft size={19} /></button><Map size={19} /><h1>스터디맵</h1></div>
      <nav aria-label="스터디맵 메뉴">
        <button title="지도 검색" onClick={() => show("search")}><Search size={17} /><span>검색</span></button>
        <button title="학습자료" onClick={() => show("library")}><FileText size={17} /><span>학습자료</span></button>
        <button title="학습코치" onClick={() => show("coach")}><BookOpen size={17} /><span>학습코치</span></button>
        <button title="초안 검토" onClick={() => show("drafts")}><GitPullRequest size={17} /><span>초안 검토</span></button>
        <button title="반영 기록" onClick={() => show("applications")}><Clock3 size={17} /><span>기록</span></button>
        <button className="sm-primary" title="주제 추가" disabled={!data} onClick={() => createNode()}><Plus size={17} /><span>주제 추가</span></button>
      </nav>
    </header>
    <div className={`sm-content ${draft || panel ? "split" : ""}`}>
      <Canvas nodes={visible} positions={data?.positions ?? {}} selected={draft ? selection : nodeId}
        changes={draft && preview ? draft.changes : []} branch={branch || undefined} reframe={reframe}
        onSelect={openNode} onPosition={draft ? undefined : move}
        empty={<div className="sm-empty">
          {!data ? <p role="status">{error ? "스터디맵 연결에 실패했습니다." : "스터디맵을 불러오는 중…"}</p> :
            <><Layers size={30} /><h2>빈 지도</h2><button className="sm-primary" onClick={() => createNode()}>첫 주제 추가</button></>}
        </div>} />
      {data && draft && <Review key={draft.id} map={data} draft={draft} onDraft={adoptDraft} selected={selection} onSelect={select}
        onDirty={setDirty} onClose={close} preview={preview} setPreview={setPreview} reloadMap={refresh}
        onBranch={() => { setBranch(branch ? "" : (visible[selection]?.parentId ?? selection)); setReframe(value => value + 1); }}
        onApplied={async () => { setDirty(false); setDraft(undefined); setDraftUrl(); setBranch(""); setPanel("applications"); await Promise.all([refresh(), refreshApplications(data.ownerId)]); }} />}
      {data && panel === "document" && documentNode && <DocumentEditor key={documentNode.id} node={documentNode} map={data}
        onDirty={setDirty} onSaved={adoptNode} onClose={close} openLibrary={() => show("library")} fullscreen={fullscreen} setFullscreen={setFullscreen} />}
      {data && panel && panel !== "document" && !draft && <section className="sm-panel" aria-label={panelTitle}>
        <header className="sm-panel-head"><h2>{panelTitle}</h2><button onClick={close} aria-label="패널 닫기">×</button></header>
        {panel === "search" && <div className="sm-panel-body">
          <label>제목과 본문 검색<input type="search" value={search} onChange={event => setSearch(event.target.value)} autoFocus /></label>
          {titles.filter(node => (node.title + " " + node.summary + " " + node.body).toLocaleLowerCase().includes(search.trim().toLocaleLowerCase())).map(node =>
            <button className="sm-row" key={node.id} onClick={() => openNode(node.id)}><strong>{node.title}</strong><span>{node.summary}</span></button>)}
        </div>}
        {(panel === "library" || panel === "coach") && <Library key={panel} map={data} node={data.nodes[nodeId]} panel={panel}
          onDirty={setDirty} onNode={adoptNode}
          onReference={item => setData(value => value && ({ ...value, references: { ...value.references, [item.id]: item } }))}
          onCoach={item => setData(value => value && ({ ...value, coach: [...value.coach, item] }))} />}
        {panel === "drafts" && <div className="sm-panel-body">
          <button onClick={() => void copyText(data.mapId).then(() => setError("지도 ID를 복사했습니다."), () => setError("복사할 수 없습니다."))}>지도 ID 복사</button>
          {data.nodes[nodeId] && <button onClick={() => void copyText(nodeId).then(() => setError("노드 ID를 복사했습니다."), () => setError("복사할 수 없습니다."))}>선택 노드 ID 복사</button>}
          <form className="sm-form" onSubmit={event => { event.preventDefault(); openDraft(draftCode.trim()); }}>
            <label>초안 ID<input value={draftCode} maxLength={36} onChange={event => setDraftCode(event.target.value)} /></label>
            <button disabled={!realId(draftCode.trim())}>초안 열기</button>
          </form>
          {data.drafts.filter(item => item.state !== "APPLIED").map(item => <button key={item.id} className="sm-row" onClick={() => openDraft(item.id)}>
            <strong>{item.state === "HELD" ? "보류" : "검토 중"} · v{item.revision}</strong><span>{item.id}</span>
          </button>)}
          {!data.drafts.some(item => item.state !== "APPLIED") && <p>검토 중인 초안이 없습니다.</p>}
        </div>}
        {panel === "applications" && <div className="sm-panel-body">
          {!applied.length && <p>반영 기록이 없습니다.</p>}
          {applied.map(item => <div key={item.id} className="sm-row">
            <button onClick={() => openDraft(item.draftId)}>초안 v{item.revision}</button><span>{new Date(item.appliedAt).toLocaleString("ko-KR")}</span>
            <div><button onClick={() => void mapRequest<{ previousNodes: Record<string, Node | null> }>(data.ownerId, "/applications/" + item.id)
              .then(value => setArchived(value.previousNodes)).catch(reason => setError(reason.message))}>반영 전 문서</button>
            {!item.undone && <button onClick={() => { setUndo(item); undoKey.current = crypto.randomUUID(); }}>반영 취소</button>}</div>
          </div>)}
          {archived && <div className="sm-compare">
            {Object.values(archived).filter(node => node !== null).map(node => <article key={node.id}><h3>{node.title}</h3><pre>{node.body}</pre></article>)}
            {!Object.values(archived).some(Boolean) && <p>신규 문서만 반영했습니다.</p>}
          </div>}
          {undo && <form className="sm-form" onSubmit={event => {
            event.preventDefault();
            const item = undo, key = undoKey.current;
            if (!key) return;
            void mapRequest(data.ownerId, "/applications/" + item.id + "/undo", "POST", { operationKey: key, confirmed: true })
              .then(async () => { setUndo(undefined); setArchived(undefined); await Promise.all([refresh(), refreshApplications(data.ownerId)]); })
              .catch(reason => setError(reason.message));
          }}><strong>초안 v{undo.revision} 반영을 취소하시겠습니까?</strong><div><button type="button" onClick={() => setUndo(undefined)}>닫기</button>
            <button className="sm-primary">반영 취소 확정</button></div></form>}
        </div>}
      </section>}
    </div>
    {data && panel === "document" && documentNode?.version ? <button className="sm-add-child" onClick={() => createNode(documentNode.id)}><Plus size={16} /> 하위 주제 추가</button> : null}
    {error && <div className="sm-error" role="status">{error} <button onClick={() => setError("")}>닫기</button></div>}
  </div>;
}
