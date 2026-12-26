import { useRef, useState } from "react";
import { command, mapRequest, type MapData, type Position } from "./data";

type Placement = Pick<Position, "x" | "y" | "collapsed">;

export function usePositions(data: MapData | undefined, setData: React.Dispatch<React.SetStateAction<MapData | undefined>>,
  setError: (message: string) => void) {
  const [placements, setPlacements] = useState<Record<string, Position>>({});
  const pending = useRef(new Map<string, { latest?: Placement; version: number }>());

  function move(id: string, point: Pick<Position, "x" | "y">, collapsed: boolean) {
    if (!data) return;
    const owner = data.ownerId;
    const next = { ...point, collapsed };
    const current = pending.current.get(id);
    const version = current?.version ?? data.positions[id]?.version ?? 0;
    setPlacements(value => ({ ...value, [id]: { ...next, id, version } }));
    if (current) { current.latest = next; return; }
    const queue = { latest: next as Placement | undefined, version };
    pending.current.set(id, queue);
    setError("");

    const adopt = (position: Position | undefined) => setData(value => {
      if (!value) return value;
      const positions = { ...value.positions };
      if (position) positions[id] = position;
      else delete positions[id];
      return { ...value, positions };
    });

    void (async () => {
      try {
        while (queue.latest) {
          const placement = queue.latest;
          queue.latest = undefined;
          const saved = await command<Position>(owner, "position", {
            id, ...placement, expectedVersion: queue.version, operationKey: crypto.randomUUID(),
          });
          queue.version = saved.version;
          adopt(saved);
        }
      } catch {
        try {
          const latest = await mapRequest<MapData>(owner, "");
          adopt(latest.positions[id]);
          setError("노드 위치를 저장하지 못했습니다. 서버 위치를 다시 불러왔습니다.");
        } catch { setError("노드 위치를 저장하지 못했습니다. 마지막으로 확인된 위치를 표시합니다."); }
      } finally {
        pending.current.delete(id);
        setPlacements(value => { const next = { ...value }; delete next[id]; return next; });
      }
    })();
  }

  return { positions: { ...data?.positions, ...placements }, move };
}
