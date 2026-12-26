"use client";

import { useCallback, useLayoutEffect, useMemo, useRef, useState, type PointerEvent } from "react";
import { Crosshair, Link2, Minus, Plus, Undo2 } from "lucide-react";
import { kindLabel, type Change, type Node, type Position, type Relation } from "./data";

type Point = { x: number; y: number };
type View = Point & { scale: number };
const width = 174, height = 58;
const defaultView = { x: 0, y: 0, scale: 1 };

function layout(nodes: Record<string, Node>, positions: Record<string, Position>, includeArchived: boolean, branch?: string,
  reveal?: string, neighborhood?: Set<string>) {
  const at = new Map<string | null, Node[]>();
  for (const node of Object.values(nodes)) {
    if (node.archived && !includeArchived) continue;
    const parent = node.parentId && nodes[node.parentId] && (!nodes[node.parentId].archived || includeArchived) ? node.parentId : null;
    at.set(parent, [...(at.get(parent) ?? []), node]);
  }
  const cells: { node: Node; point: Point; depth: number; kids: number }[] = [], seen = new Set<string>();
  const revealPath = new Set<string>();
  for (let id = reveal; id && !revealPath.has(id); id = nodes[id]?.parentId ?? undefined) revealPath.add(id);
  function visit(node: Node, depth: number, hidden = false) {
    if (seen.has(node.id)) return;
    seen.add(node.id);
    const children = at.get(node.id) ?? [];
    const point = positions[node.id] ?? { x: depth * 244, y: (seen.size - 1) * 91 };
    if (neighborhood ? neighborhood.has(node.id) : !hidden || revealPath.has(node.id))
      cells.push({ node, point, depth, kids: children.length });
    children.forEach(child => visit(child, depth + 1, hidden || !!positions[node.id]?.collapsed));
  }
  if (branch && nodes[branch]) visit(nodes[branch], 0);
  else (at.get(null) ?? []).forEach(node => visit(node, 0));
  return cells;
}

function relationCurve(from: Point, to: Point) {
  const direction = to.x >= from.x ? 1 : -1;
  const reach = Math.max(28, Math.abs(to.x - from.x) * .42);
  const lift = direction * 23;
  return `M ${from.x} ${from.y} C ${from.x + direction * reach} ${from.y + lift}, ${to.x - direction * reach} ${to.y + lift}, ${to.x} ${to.y}`;
}

export default function Canvas({ nodes, positions, selected, changes, branch, reframe, onSelect, onPosition, empty,
  edges, focus, onFocusHandled, neighborhood, onConnect, onEditRelation, onConnectionSearch, onNeighborhood }: {
  nodes: Record<string, Node>; positions: Record<string, Position>; selected: string;
  changes: Change[]; branch?: string; reframe: number; onSelect: (id: string) => void;
  onPosition?: (id: string, point: Point, collapsed: boolean) => void; empty?: React.ReactNode;
  edges: Relation[]; focus?: { id: string }; onFocusHandled: () => void; neighborhood?: Set<string>;
  onConnect?: (from: string, to: string) => void; onEditRelation?: (id: string) => void;
  onConnectionSearch?: () => void; onNeighborhood?: () => void;
}) {
  const host = useRef<HTMLDivElement>(null);
  const [view, displayView] = useState<View>(defaultView), viewRef = useRef(view);
  const [dragTile, setDragTile] = useState<{ id: string; point: Point }>();
  const [wire, setWire] = useState<{ source: string; point: Point; target?: string }>();
  const [reveal, setReveal] = useState<string>();
  const [back, setBack] = useState<{ view: View; reveal?: string }[]>([]);
  const fullView = useRef<View | undefined>(undefined);
  const [tip, setTip] = useState("");
  const [viewport, setViewport] = useState({ width: 0, height: 0 });
  const hover = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const suppress = useRef(false);
  const pointers = useRef(new Map<number, Point>());
  const gesture = useRef<{ start: Point; view: View; node?: string; point?: Point; wire?: boolean; moved: boolean; distance?: number; center?: Point } | null>(null);
  const cells = useMemo(() => layout(nodes, positions, !!changes.length, branch, focus?.id ?? reveal, neighborhood),
    [nodes, positions, changes.length, branch, focus, reveal, neighborhood]);
  const status = useMemo(() => new Map(changes.map(change => [change.id, change.kind])), [changes]);
  const cellPoints = new Map(cells.map(cell => [cell.node.id, dragTile?.id === cell.node.id ? dragTile.point : cell.point]));
  const cellsRef = useRef(cells);
  useLayoutEffect(() => { cellsRef.current = cells; }, [cells]);

  function setView(next: View) { viewRef.current = next; displayView(next); }
  const fit = useCallback(() => {
    const area = host.current, current = cellsRef.current;
    if (!area || !current.length) return;
    const left = Math.min(...current.map(cell => cell.point.x)), top = Math.min(...current.map(cell => cell.point.y));
    const right = Math.max(...current.map(cell => cell.point.x)) + width, bottom = Math.max(...current.map(cell => cell.point.y)) + height;
    const scale = Math.min(1.2, (area.clientWidth - 38) / (right - left), (area.clientHeight - 108) / (bottom - top));
    const amount = Math.max(.08, scale);
    setView({ x: (area.clientWidth - (right + left) * amount) / 2, y: (area.clientHeight - (bottom + top) * amount) / 2, scale: amount });
  }, []);
  const populated = cells.length > 0;
  const isNeighborhood = !!neighborhood;
  useLayoutEffect(() => { fit(); }, [reframe, branch, populated, fit]);
  useLayoutEffect(() => {
    if (isNeighborhood) {
      fullView.current = viewRef.current;
      const frame = requestAnimationFrame(fit);
      return () => cancelAnimationFrame(frame);
    }
    const previous = fullView.current;
    if (previous) {
      fullView.current = undefined;
      const frame = requestAnimationFrame(() => setView(previous));
      return () => cancelAnimationFrame(frame);
    }
  }, [isNeighborhood, fit]);
  useLayoutEffect(() => {
    if (!focus) return;
    const cell = cells.find(item => item.node.id === focus.id), area = host.current;
    if (!cell || !area) return;
    const current = viewRef.current;
    const frame = requestAnimationFrame(() => {
      setBack(items => [...items.slice(-19), { view: current, reveal }]);
      setReveal(focus.id);
      onFocusHandled();
      setView({ scale: current.scale, x: area.clientWidth / 2 - (cell.point.x + width / 2) * current.scale,
        y: area.clientHeight / 2 - (cell.point.y + height / 2) * current.scale });
    });
    return () => cancelAnimationFrame(frame);
  }, [cells, focus, onFocusHandled, reveal]);

  const scaleAt = useCallback((factor: number, center?: Point, initial = viewRef.current, anchor?: Point) => {
    const area = host.current;
    const to = center ?? { x: (area?.clientWidth ?? 0) / 2, y: (area?.clientHeight ?? 0) / 2 };
    const from = anchor ?? to, scale = Math.min(2.5, Math.max(.08, initial.scale * factor));
    setView({ x: to.x - (from.x - initial.x) * scale / initial.scale, y: to.y - (from.y - initial.y) * scale / initial.scale, scale });
  }, []);
  useLayoutEffect(() => {
    const canvas = host.current;
    if (!canvas) return;
    const observer = new ResizeObserver(() => {
      setViewport({ width: canvas.clientWidth, height: canvas.clientHeight });
    });
    observer.observe(canvas);
    const wheel = (event: WheelEvent) => {
      event.preventDefault();
      const bounds = canvas.getBoundingClientRect();
      scaleAt(Math.exp(-event.deltaY * .002), { x: event.clientX - bounds.left, y: event.clientY - bounds.top });
    };
    canvas.addEventListener("wheel", wheel, { passive: false });
    return () => { observer.disconnect(); clearTimeout(hover.current); canvas.removeEventListener("wheel", wheel); };
  }, [scaleAt]);

  useLayoutEffect(() => {
    function escape(event: KeyboardEvent) {
      if (event.key !== "Escape" || !gesture.current) return;
      event.preventDefault();
      gesture.current = null;
      pointers.current.clear();
      suppress.current = true;
      setDragTile(undefined);
      setWire(undefined);
    }
    window.addEventListener("keydown", escape, true);
    return () => window.removeEventListener("keydown", escape, true);
  }, []);

  function local(event: PointerEvent): Point {
    const bounds = host.current!.getBoundingClientRect();
    return { x: event.clientX - bounds.left, y: event.clientY - bounds.top };
  }
  function hideTip() { clearTimeout(hover.current); setTip(""); }
  function queueTip(id: string, delay: number) {
    clearTimeout(hover.current);
    hover.current = setTimeout(() => setTip(id), delay);
  }
  function pinch() {
    const [first, last] = Array.from(pointers.current.values());
    return { distance: Math.max(1, Math.hypot(first.x - last.x, first.y - last.y)), center: { x: (first.x + last.x) / 2, y: (first.y + last.y) / 2 } };
  }
  function down(event: PointerEvent<HTMLDivElement>) {
    if (event.button !== 0 || (event.target as Element).closest("[data-control]")) return;
    const point = local(event);
    pointers.current.set(event.pointerId, point);
    if (pointers.current.size === 2) {
      hideTip();
      const zoom = pinch();
      gesture.current = { start: point, view: viewRef.current, moved: true, ...zoom };
      setDragTile(undefined);
      setWire(undefined);
      event.currentTarget.setPointerCapture(event.pointerId);
      suppress.current = true;
      return;
    }
    if (pointers.current.size !== 1) return;
    const connector = (event.target as Element).closest<HTMLElement>("[data-connector]")?.dataset.connector;
    const node = connector ?? (event.target as Element).closest<HTMLElement>("[data-node]")?.dataset.node;
    gesture.current = { start: point, view: viewRef.current, node, wire: !!connector, point: node ? cellPoints.get(node) : undefined, moved: false };
    suppress.current = false;
    if (!node) event.currentTarget.setPointerCapture(event.pointerId);
    if (event.pointerType !== "mouse" && node) queueTip(node, 470);
  }
  function targetAt(event: PointerEvent<HTMLDivElement>, source: string) {
    const target = document.elementFromPoint(event.clientX, event.clientY)?.closest<HTMLElement>("[data-node]")?.dataset.node;
    return target && target !== source && cellPoints.has(target) && !edges.some(edge => edge.sourceId === source && edge.targetId === target)
      ? target : undefined;
  }
  function move(event: PointerEvent<HTMLDivElement>) {
    const active = gesture.current;
    if (!active || !pointers.current.has(event.pointerId)) return;
    const point = local(event);
    pointers.current.set(event.pointerId, point);
    if (pointers.current.size === 2 && active.distance) {
      const next = pinch();
      scaleAt(next.distance / active.distance, next.center, active.view, active.center);
      return;
    }
    const dx = point.x - active.start.x, dy = point.y - active.start.y;
    if (!active.moved && Math.hypot(dx, dy) < 5) return;
    if (!active.moved) {
      event.currentTarget.setPointerCapture(event.pointerId);
      active.moved = true;
      hideTip();
    }
    suppress.current = true;
    if (active.node && active.wire) {
      const current = viewRef.current;
      setWire({ source: active.node, target: targetAt(event, active.node),
        point: { x: (point.x - current.x) / current.scale, y: (point.y - current.y) / current.scale } });
    } else if (active.node && active.point && onPosition) {
      setDragTile({ id: active.node, point: { x: active.point.x + dx / active.view.scale, y: active.point.y + dy / active.view.scale } });
    } else setView({ ...active.view, x: active.view.x + dx, y: active.view.y + dy });
  }
  function finish(event: PointerEvent<HTMLDivElement>, canceled = false) {
    if (!pointers.current.delete(event.pointerId)) return;
    const active = gesture.current;
    if (!active) return;
    if (active.distance && pointers.current.size) {
      gesture.current = { start: Array.from(pointers.current.values())[0], view: viewRef.current, moved: true };
      return;
    }
    if (!canceled && active.moved && active.node) {
      if (active.wire) {
        const target = targetAt(event, active.node);
        if (target) onConnect?.(active.node, target);
      } else if (active.point) {
        const point = local(event), area = host.current!;
        if (point.x >= 0 && point.y >= 0 && point.x <= area.clientWidth && point.y <= area.clientHeight) {
          onPosition?.(active.node, { x: active.point.x + (point.x - active.start.x) / active.view.scale,
            y: active.point.y + (point.y - active.start.y) / active.view.scale }, positions[active.node]?.collapsed ?? false);
        }
      }
    }
    if (tip && event.pointerType !== "mouse") suppress.current = true;
    clearTimeout(hover.current);
    gesture.current = null;
    setDragTile(undefined);
    setWire(undefined);
  }
  const tooltip = cells.find(cell => cell.node.id === tip);

  return <div ref={host} className="sm-canvas" aria-label="학습 지도" onPointerDown={down} onPointerMove={move}
    onPointerUp={event => finish(event)} onPointerCancel={event => finish(event, true)}
    onLostPointerCapture={event => finish(event, true)} onPointerLeave={event => {
      if (!event.currentTarget.hasPointerCapture(event.pointerId)) finish(event, true);
    }}>
    {cells.length === 0 && empty}
    <div className="sm-world" style={{ transform: `translate(${view.x}px,${view.y}px) scale(${view.scale})` }}>
      <svg className="sm-connections" aria-hidden="true">
        {cells.map(({ node }) => {
          const left = node.parentId && cellPoints.get(node.parentId), right = cellPoints.get(node.id);
          if (!left || !right) return null;
          const from = left.x + width, to = right.x, center = (from + to) / 2;
          const a = left.y + height / 2, b = right.y + height / 2;
          return <path key={node.id} className={status.get(node.id)?.toLowerCase()} d={`M ${from} ${a} C ${center} ${a}, ${center} ${b}, ${to} ${b}`} />;
        })}
      </svg>
      <svg className="sm-connections sm-relation-lines" aria-label="의미 관계">
        <defs><marker id="sm-relation-arrow" viewBox="0 0 8 8" refX="7" refY="4" markerWidth="5" markerHeight="5" orient="auto">
          <path d="M 1 1 L 7 4 L 1 7 Z" />
        </marker></defs>
        {edges.map(edge => {
          const from = cellPoints.get(edge.sourceId), to = cellPoints.get(edge.targetId);
          if (!from || !to) return null;
          const forward = from.x <= to.x;
          const path = relationCurve({ x: from.x + (forward ? width : 0), y: from.y + height * .68 },
            { x: to.x + (forward ? 0 : width), y: to.y + height * .68 });
          return <g key={edge.id} data-control role={onEditRelation ? "button" : undefined} tabIndex={onEditRelation ? 0 : undefined}
            aria-label={`${nodes[edge.sourceId].title} → ${nodes[edge.targetId].title}${edge.label ? ` · ${edge.label}` : ""}`}
            onClick={() => onEditRelation?.(edge.id)} onKeyDown={event => {
              if (onEditRelation && (event.key === "Enter" || event.key === " ")) { event.preventDefault(); onEditRelation(edge.id); }
            }}><path className="sm-relation-line" markerEnd="url(#sm-relation-arrow)" d={path} /><path className="sm-relation-hit" d={path} /></g>;
        })}
        {wire && cellPoints.has(wire.source) && <path className="sm-relation-preview" d={relationCurve({
          x: cellPoints.get(wire.source)!.x + width, y: cellPoints.get(wire.source)!.y + height * .68,
        }, wire.point)} />}
      </svg>
      {cells.map(({ node, kids, point }) => {
        const position = cellPoints.get(node.id) ?? point, kind = status.get(node.id);
        return <div className={`sm-node ${kind?.toLowerCase() ?? ""} ${selected === node.id ? "selected" : ""} ${wire?.target === node.id ? "connect-target" : ""}`}
          key={node.id} style={{ left: position.x, top: position.y }}>
          <button data-node={node.id} aria-pressed={selected === node.id}
            onClick={event => { if (event.detail === 0 || !suppress.current) { hideTip(); onSelect(node.id); } suppress.current = false; }}
            onFocus={() => queueTip(node.id, 420)} onBlur={hideTip}
            onPointerEnter={event => { if (event.pointerType === "mouse") queueTip(node.id, 340); }}
            onPointerLeave={event => { if (event.pointerType === "mouse") hideTip(); }}
            onKeyDown={event => {
              const arrows: Record<string, Point> = { ArrowLeft: { x: -18, y: 0 }, ArrowRight: { x: 18, y: 0 }, ArrowUp: { x: 0, y: -18 }, ArrowDown: { x: 0, y: 18 } };
              const delta = arrows[event.key];
              if (!delta || !event.altKey || !onPosition) return;
              event.preventDefault();
              onPosition(node.id, { x: position.x + delta.x, y: position.y + delta.y }, positions[node.id]?.collapsed ?? false);
            }}>
            <span>{node.title}</span>{kind && <small>{kindLabel[kind]}</small>}
          </button>
          {!!kids && onPosition && <button data-control className="sm-fold" aria-label={positions[node.id]?.collapsed ? "가지 펼치기" : "가지 접기"}
            onClick={() => onPosition(node.id, position, !positions[node.id]?.collapsed)}>{positions[node.id]?.collapsed ? kids : "−"}</button>}
          {onConnect && selected === node.id && <button className="sm-connector" data-connector={node.id} aria-label="연결 만들기"
            onClick={event => { if (event.detail === 0 || !suppress.current) onConnectionSearch?.(); suppress.current = false; }}><Link2 size={19} /></button>}
          {onNeighborhood && selected === node.id && <button data-control className="sm-neighborhood" aria-label="한 단계 이웃 보기"
            aria-pressed={isNeighborhood} onClick={onNeighborhood}><Crosshair size={19} /></button>}
        </div>;
      })}
    </div>
    {tooltip && <div role="tooltip" className="sm-tooltip" style={{
      left: Math.max(8, Math.min(viewport.width - 254, view.x + tooltip.point.x * view.scale)),
      top: Math.max(8, Math.min(viewport.height - 110, view.y + (tooltip.point.y + height) * view.scale + 9)),
    }}>
      <strong>{tooltip.node.title}</strong><p>{tooltip.node.summary || tooltip.node.body.slice(0, 130)}</p>
      <small>{tooltip.kids}개 하위 주제 · 자료 {tooltip.node.referenceIds.length}개</small>
    </div>}
    <div className="sm-zoom" data-control>
      <button aria-label="지도 축소" onClick={() => scaleAt(.8)}><Minus size={17} /></button>
      <button aria-label="전체 맞춤" title="전체 맞춤" onClick={fit}>{Math.round(view.scale * 100)}%</button>
      <button aria-label="지도 확대" onClick={() => scaleAt(1.25)}><Plus size={17} /></button>
      {onNeighborhood && isNeighborhood && <button aria-label="전체 보기로 복귀" onClick={onNeighborhood}>전체</button>}
      {!!back.length && <button aria-label="이전 지도 위치" onClick={() => {
        const previous = back.at(-1)!;
        setBack(back.slice(0, -1)); setReveal(previous.reveal); setView(previous.view);
      }}><Undo2 size={17} /></button>}
    </div>
  </div>;
}
