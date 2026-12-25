"use client";

import { useCallback, useLayoutEffect, useMemo, useRef, useState, type PointerEvent } from "react";
import { Crosshair, Minus, Plus } from "lucide-react";
import { kindLabel, type Change, type Node, type Position } from "./data";

type Point = { x: number; y: number };
type View = Point & { scale: number };
const width = 174, height = 58;
const defaultView = { x: 0, y: 0, scale: 1 };

function layout(nodes: Record<string, Node>, positions: Record<string, Position>, exclude?: string, branch?: string) {
  const at = new Map<string | null, Node[]>();
  for (const node of Object.values(nodes)) {
    if (node.archived && node.id !== exclude && exclude !== "*") continue;
    const parent = node.parentId && nodes[node.parentId] && (!nodes[node.parentId].archived || exclude === "*") ? node.parentId : null;
    at.set(parent, [...(at.get(parent) ?? []), node]);
  }
  const cells: { node: Node; point: Point; depth: number; kids: number }[] = [], seen = new Set<string>();
  function visit(node: Node, depth: number) {
    if (seen.has(node.id)) return;
    seen.add(node.id);
    const children = at.get(node.id) ?? [];
    const point = positions[node.id] ?? { x: depth * 244, y: cells.length * 91 };
    cells.push({ node, point, depth, kids: children.length });
    if (!positions[node.id]?.collapsed) children.forEach(child => visit(child, depth + 1));
  }
  if (branch && nodes[branch]) visit(nodes[branch], 0);
  else (at.get(null) ?? []).forEach(node => visit(node, 0));
  return cells;
}

export default function Canvas({ nodes, positions, selected, changes, branch, reframe, onSelect, onPosition, empty }: {
  nodes: Record<string, Node>; positions: Record<string, Position>; selected: string;
  changes: Change[]; branch?: string; reframe: number; onSelect: (id: string) => void;
  onPosition?: (id: string, point: Point, collapsed: boolean) => void; empty?: React.ReactNode;
}) {
  const host = useRef<HTMLDivElement>(null);
  const [view, displayView] = useState<View>(defaultView), viewRef = useRef(view);
  const [dragTile, setDragTile] = useState<{ id: string; point: Point }>();
  const [tip, setTip] = useState("");
  const [viewport, setViewport] = useState({ width: 0, height: 0 });
  const hover = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const suppress = useRef(false);
  const pointers = useRef(new Map<number, Point>());
  const gesture = useRef<{ start: Point; view: View; node?: string; point?: Point; moved: boolean; distance?: number; center?: Point } | null>(null);
  const cells = useMemo(() => layout(nodes, positions, changes.length ? "*" : undefined, branch), [nodes, positions, changes.length, branch]);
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
  useLayoutEffect(() => { fit(); }, [reframe, branch, cells.length, fit]);

  const scaleAt = useCallback((factor: number, center?: Point, initial = viewRef.current, anchor?: Point) => {
    const area = host.current;
    const to = center ?? { x: (area?.clientWidth ?? 0) / 2, y: (area?.clientHeight ?? 0) / 2 };
    const from = anchor ?? to, scale = Math.min(2.5, Math.max(.08, initial.scale * factor));
    setView({ x: to.x - (from.x - initial.x) * scale / initial.scale, y: to.y - (from.y - initial.y) * scale / initial.scale, scale });
  }, []);
  useLayoutEffect(() => {
    const canvas = host.current;
    if (!canvas) return;
    let timeout: ReturnType<typeof setTimeout>;
    const observer = new ResizeObserver(() => {
      setViewport({ width: canvas.clientWidth, height: canvas.clientHeight });
      clearTimeout(timeout);
      timeout = setTimeout(fit, 160);
    });
    observer.observe(canvas);
    const wheel = (event: WheelEvent) => {
      event.preventDefault();
      const bounds = canvas.getBoundingClientRect();
      scaleAt(Math.exp(-event.deltaY * .002), { x: event.clientX - bounds.left, y: event.clientY - bounds.top });
    };
    canvas.addEventListener("wheel", wheel, { passive: false });
    return () => { observer.disconnect(); clearTimeout(timeout); clearTimeout(hover.current); canvas.removeEventListener("wheel", wheel); };
  }, [fit, scaleAt]);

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
      suppress.current = true;
      return;
    }
    if (pointers.current.size !== 1) return;
    const node = (event.target as Element).closest<HTMLElement>("[data-node]")?.dataset.node;
    gesture.current = { start: point, view: viewRef.current, node, point: node ? cellPoints.get(node) : undefined, moved: false };
    suppress.current = false;
    if (!node) event.currentTarget.setPointerCapture(event.pointerId);
    if (event.pointerType !== "mouse" && node) queueTip(node, 470);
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
    if (active.node && active.point && onPosition) {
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
    if (!canceled && dragTile) onPosition?.(dragTile.id, dragTile.point, positions[dragTile.id]?.collapsed ?? false);
    if (tip && event.pointerType !== "mouse") suppress.current = true;
    clearTimeout(hover.current);
    gesture.current = null;
    setDragTile(undefined);
  }
  const tooltip = cells.find(cell => cell.node.id === tip);

  return <div ref={host} className="sm-canvas" aria-label="학습 지도" onPointerDown={down} onPointerMove={move}
    onPointerUp={event => finish(event)} onPointerCancel={event => finish(event, true)}>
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
      {cells.map(({ node, kids, point }) => {
        const position = cellPoints.get(node.id) ?? point, kind = status.get(node.id);
        return <div className={`sm-node ${kind?.toLowerCase() ?? ""} ${selected === node.id ? "selected" : ""}`}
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
      <button aria-label="가지 전체 맞춤" onClick={fit}><Crosshair size={17} /></button>
    </div>
  </div>;
}
