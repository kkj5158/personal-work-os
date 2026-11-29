"use client";

import { useState } from "react";
import type { ChecklistItem, DietStore } from "@/lib/diet/types";
import { WorkLogModal } from "../worklog/WorkLogModal";
import { ChecklistRecordSection } from "./ChecklistRecord";
import { ChecklistMiniCalendar } from "./ChecklistMiniCalendar";
import { ItemEditor, newItem } from "./Record";
import { SortableList } from "./SortableList";

export default function DietChecklist({ store, initialDate }: { store: DietStore; initialDate?: string }) {
  const [manage, setManage] = useState(false);
  const [item, setItem] = useState<ChecklistItem | null>(null);
  const [removing, setRemoving] = useState<ChecklistItem | null>(null);
  return <>
    <header className="diet-heading">
      <h1>체크리스트</h1>
      <button onClick={() => setManage(true)}>항목 관리</button>
    </header>
    <ChecklistRecordSection store={store} initialDate={initialDate}/>
    <ChecklistMiniCalendar data={store.data} initialDate={initialDate}/>
  {manage&&!item&&<WorkLogModal titleId="diet-items" title="체크리스트 항목 관리" onClose={()=>setManage(false)}><div className="diet"><button onClick={()=>setItem(newItem(store.data.items.length))}>+ 항목 추가</button><SortableList ids={[...store.data.items].filter(i=>i.active).sort((a,b)=>a.sortOrder-b.sortOrder).map(i=>i.id)} onReorder={ids=>void store.reorder("items",ids).catch(()=>{})}>{(id,handle)=>{const i=store.data.items.find(i=>i.id===id)!;return <div className="diet-manage-row">{handle}<span>{i.title} <small>{i.importance}</small></span><button onClick={()=>setItem(i)}>편집</button><button aria-label={`${i.title} 삭제`} onClick={()=>setRemoving(i)}>삭제</button></div>;}}</SortableList><h3>보관된 항목</h3>{store.data.items.filter(i=>!i.active).map(i=><div key={i.id} className="diet-manage-row"><span>{i.title} <small>{i.importance} · 보관{(store.data.archivePeriods??[]).find(p=>p.itemId===i.id&&!p.restoredOn)?.archivedOn?` · ${(store.data.archivePeriods??[]).find(p=>p.itemId===i.id&&!p.restoredOn)?.archivedOn}`:""}</small></span><button aria-label={`${i.title} 복원`} disabled={store.busy||!store.restore} onClick={()=>void store.restore?.(i.id).catch(()=>{})}>복원</button></div>)}{!store.data.items.some(i=>!i.active)&&<p>보관된 항목이 없습니다.</p>}</div></WorkLogModal>}
  {removing&&<WorkLogModal titleId="diet-delete-item" title="체크리스트 항목 삭제" onClose={()=>setRemoving(null)}><div className="diet-form"><p>“{removing.title}” 항목을 보관할까요? 현재·이후 기록에서 숨겨지고 기존 기록과 통계는 보존됩니다. 보관 기간은 실패로 집계되지 않으며 항목 관리에서 같은 항목으로 복원할 수 있습니다.</p>{store.error&&<p role="alert">{store.error}</p>}<button onClick={()=>setRemoving(null)}>취소</button><button disabled={store.busy} onClick={()=>void store.remove("items",removing.id).then(()=>setRemoving(null)).catch(()=>{})}>보관(삭제) 확인</button></div></WorkLogModal>}
  {item&&<ItemEditor store={store} item={item} onClose={()=>setItem(null)}/>}
  </>;
}
