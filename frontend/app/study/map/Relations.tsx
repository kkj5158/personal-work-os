import { useEffect, useRef, useState } from "react";
import type { Node, Relation, RelationEdit } from "./data";

export function RelationList({ node, nodes, edges, adding, add, open, edit }: {
  node: Node; nodes: Record<string, Node>; edges: Relation[]; adding: boolean;
  add: (target: string) => Promise<boolean>; open: (id: string) => void; edit: (id: string) => void;
}) {
  const [search, setSearch] = useState("");
  const [direction, setDirection] = useState<"outgoing" | "incoming">("outgoing");
  const [saving, setSaving] = useState(false);
  const searchField = useRef<HTMLInputElement>(null);
  useEffect(() => { if (adding) searchField.current?.focus(); }, [adding]);
  const outgoing = edges.filter(edge => edge.sourceId === node.id);
  const incoming = edges.filter(edge => edge.targetId === node.id);
  const term = search.trim().toLocaleLowerCase();
  const candidates = Object.values(nodes).filter(candidate => !candidate.archived && candidate.id !== node.id &&
    candidate.title.toLocaleLowerCase().includes(term) && !outgoing.some(edge => edge.targetId === candidate.id));
  const items = (direction === "outgoing" ? outgoing : incoming).flatMap(edge => {
    const other = nodes[direction === "outgoing" ? edge.targetId : edge.sourceId];
    return other && `${other.title} ${edge.label}`.toLocaleLowerCase().includes(term) ? [{ edge, other }] : [];
  });

  return <section className="sm-relations" aria-label="노드 연결">
    <div className="sm-relations-actions">
      <button type="button" aria-pressed={direction === "outgoing"} onClick={() => setDirection("outgoing")}>연결 {outgoing.length}</button>
      <button type="button" aria-pressed={direction === "incoming"} onClick={() => setDirection("incoming")}>백링크 {incoming.length}</button>
    </div>
    <input aria-label={adding ? "연결할 주제 검색" : "연결 제목과 설명 검색"} type="search" value={search}
      onChange={event => setSearch(event.target.value)} ref={searchField} />
    {adding ? <ul aria-label="연결할 주제">
      {candidates.map(candidate => <li key={candidate.id}>
        <button type="button" disabled={saving} onClick={async () => {
          setSaving(true);
          try { if (await add(candidate.id)) { setSearch(""); setDirection("outgoing"); } }
          finally { setSaving(false); }
        }}>{candidate.title}</button>
      </li>)}
      {!candidates.length && <li>연결할 주제가 없습니다.</li>}
    </ul> : <ul>
      {items.map(({ edge, other }) => <li key={edge.id}>
        <button type="button" onClick={() => open(other.id)}>{other.title}{edge.label && <small>{edge.label}</small>}</button>
        <button type="button" aria-label={`${other.title}과의 연결 편집`} onClick={() => edit(edge.id)}>편집</button>
      </li>)}
      {!items.length && <li>{term ? "검색 결과가 없습니다." : "연결된 주제가 없습니다."}</li>}
    </ul>}
  </section>;
}

export function RelationEditor({ edge, nodes, save, close, error }: {
  edge: Relation; nodes: Record<string, Node>; save: (edit: RelationEdit) => Promise<Relation | undefined>; close: () => void;
  error: string;
}) {
  const [label, setLabel] = useState(edge.label);
  const [busy, setBusy] = useState(false);
  const dialog = (element: HTMLDialogElement | null) => { if (element && !element.open) element.showModal(); };
  async function change(operation: "rename" | "remove") {
    setBusy(true);
    try {
      const identity = { id: edge.id, expectedVersion: edge.version };
      if (await save(operation === "rename" ? { ...identity, operation, label } : { ...identity, operation })) close();
    } finally { setBusy(false); }
  }
  return <dialog ref={dialog} className="sm-relation-dialog" aria-label="연결 편집" onCancel={event => { event.preventDefault(); close(); }}>
    <form className="sm-form" onSubmit={event => { event.preventDefault(); void change("rename"); }}>
      <h2>{nodes[edge.sourceId]?.title} → {nodes[edge.targetId]?.title}</h2>
      <label>관계 설명<input value={label} onChange={event => setLabel(event.target.value)} maxLength={300} autoFocus /></label>
      {error && <p role="alert">{error}</p>}
      <div className="sm-relations-actions">
        <button type="button" disabled={busy} onClick={() => void change("remove")}>연결 끊기</button>
        <button type="button" onClick={close}>닫기</button>
        <button className="sm-primary" disabled={busy || label.trim() === edge.label}>저장</button>
      </div>
    </form>
  </dialog>;
}
