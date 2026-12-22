"use client";
import { useEffect, useRef, useState } from "react";
import { CalendarDays, PanelRightClose, Trash2 } from "lucide-react";
import type { CalendarCategory } from "./appearance";
import { editorCategories, timeMinutes, type CalendarEditorValue } from "./editorModel";

import { TITLE_KEY,PRESET_KEY,RECENT_BLOCK_KEY,readQuickBlocks,rememberQuickBlock,titleSuggestions,presetPatch,type TitleUse,type CalendarPreset } from "./creationPresets";
import { formatDuration } from "./duration";

export function CalendarEditor({ value, date, categories, status, error, guard, busy, onChange, onSave, onFlush, onDelete, onClose, onDiscard, onContinue, presentationColor="", onStateChange, onToWork, transitioning=false }: {
  onToWork?: (destination: WorkDestination) => void;
  onStateChange?:(kind:"plan"|"actual")=>void;transitioning?:boolean;
  /** The category's server color, recorded on a saved quick block for display only; applying a preset never recolors a category. */
  presentationColor?:string;
  value:CalendarEditorValue|null;date:string;categories:CalendarCategory[];status:string;error:string|null;guard:boolean;busy:boolean;
  onChange:(patch:Partial<CalendarEditorValue>)=>void;onSave:()=>void;onFlush:()=>void;onDelete:()=>void;onClose:()=>void;onDiscard:()=>void;onContinue:()=>void;
}) {
  const title = useRef<HTMLInputElement>(null);
  const [titles,setTitles]=useState<TitleUse[]>([]),[presets,setPresets]=useState<CalendarPreset[]>([]),[recent,setRecent]=useState<CalendarPreset[]>([]);
  // Hydrate browser-only history/preferences after SSR and selection changes.
  // eslint-disable-next-line react-hooks/set-state-in-effect
  useEffect(()=>{try {setTitles(JSON.parse(localStorage.getItem(TITLE_KEY) ?? "[]"));setPresets(readQuickBlocks(localStorage.getItem(PRESET_KEY)));setRecent(readQuickBlocks(localStorage.getItem(RECENT_BLOCK_KEY)));}catch{}},[value?.key]);
  function saveQuickBlock(){if(!value?.title.trim())return;const next=[...presets,{id:crypto.randomUUID(),title:value.title,domainType:value.domainType,categoryId:value.categoryId,duration:value.unscheduled?value.duration:timeMinutes(value.end)-timeMinutes(value.start),color:presentationColor}];setPresets(next);try{localStorage.setItem(PRESET_KEY,JSON.stringify(next));}catch{}}


  const duration = value ? timeMinutes(value.end)-timeMinutes(value.start) : NaN;
  // Selection key stays stable through the first-title commit; do not refocus on every keystroke.
  useEffect(() => { if(!value?.id)title.current?.focus(); }, [value?.key,value?.id]);
  return <aside className="calendar-editor" aria-label="일정 편집기">
    <header><span>{value ? (value.kind === "plan" ? "Plan" : "Actual") : "일정 상세"}</span><button aria-label="편집기 접기" onClick={onClose}><PanelRightClose size={17}/></button></header>
    {guard && <div className="cal-unsaved-guard" role="alert"><p>저장되지 않은 {value?.kind === "plan" ? "계획" : "Actual"} 기록이 있습니다.</p><button onClick={onDiscard}>변경사항 버리기</button><button onClick={onContinue}>계속 편집</button></div>}
    {!value ? <div className="cal-editor-empty"><CalendarDays size={27}/><h2>{date}</h2><p>빈 시간을 클릭하거나 드래그해 일정을 만드세요.</p><p>기존 블록을 클릭하면 여기에서 편집할 수 있습니다.</p></div> : <fieldset disabled={transitioning} className="cal-editor-fields" onBlur={onFlush} onKeyDown={e => { if(e.key === "Enter" && e.target instanceof HTMLInputElement) { e.preventDefault(); onFlush(); } }}>
      <div className="cal-state-control"><div role="group" aria-label="블록 상태" className="cal-state-selector">{(["plan","actual"] as const).map(kind=><button type="button" key={kind} aria-pressed={value.kind===kind} disabled={transitioning} onClick={()=>onStateChange ? onStateChange(kind) : onChange({kind})}>{kind==="plan" ? "Plan" : "Actual"}</button>)}</div></div>
      <label className="cal-title-label">제목<input ref={title} aria-label="제목" list="calendar-title-suggestions" placeholder="제목을 입력하세요…" value={value.title} onChange={e => onChange({title:e.target.value})}/></label>
      <datalist id="calendar-title-suggestions">{titleSuggestions(titles,value.title).map(t=><option key={t} value={t}/>)}</datalist><div className="cal-presets"><label>빠른 블록<select aria-label="빠른 블록" value="" onChange={e=>{const p=[...presets,...recent].find(p=>p.id===e.target.value);if(p){const patch=presetPatch(p,value);if(value.kind==="actual" && value.id && p.domainType!==value.domainType)return;onChange(patch);rememberQuickBlock({...value,...patch},p.color);setRecent(readQuickBlocks(localStorage.getItem(RECENT_BLOCK_KEY)));}}}><option value="">선택하면 바로 적용</option>{recent.length>0 && <optgroup label="최근 사용">{recent.map(p=><option key={p.id} value={p.id} disabled={value.kind==="actual" && !!value.id && p.domainType!==value.domainType}>{p.title} · {formatDuration(p.duration)}</option>)}</optgroup>}<optgroup label="저장한 블록">{presets.map(p=><option key={p.id} value={p.id} disabled={value.kind==="actual" && !!value.id && p.domainType!==value.domainType}>{p.title} · {formatDuration(p.duration)}</option>)}</optgroup></select></label><button type="button" disabled={!value.title.trim()} onClick={saveQuickBlock}>+ 빠른 블록으로 저장</button></div>
      <label>날짜<input type="date" value={value.date} onChange={e => onChange({date:e.target.value})}/></label>
      <label className="cal-inline-label"><input type="checkbox" checked={value.unscheduled} onChange={e => onChange({unscheduled:e.target.checked})}/>시간 미지정</label>
      {!value.unscheduled && <div className="cal-time-fields"><label>시작<input type="time" step="300" value={value.start} onChange={e => onChange({start:e.target.value})}/></label><label>종료<input type={value.end === "24:00" ? "text" : "time"} step="300" value={value.end} onChange={e => onChange({end:e.target.value})}/></label></div>}
      {value.unscheduled && value.kind === "plan" ? <p>시간 미지정 · 기본 {formatDuration(value.duration)}</p> : value.unscheduled && value.kind === "actual" ? <label>소요 시간 (분)<input type="number" min="1" value={value.duration} onChange={e => onChange({duration:Number(e.target.value)})}/></label> : <p className="cal-duration">{Number.isFinite(duration) ? formatDuration(duration) : "시간을 입력하세요"}</p>}
      <DomainFields key={value.kind + ":" + (value.id ?? value.key)} value={value} categories={categories}
        busy={busy} onChange={onChange} onToWork={onToWork}/>
      <label>메모<textarea rows={6} value={value.memo} onChange={e => onChange({memo:e.target.value})} placeholder="메모를 남겨보세요"/></label>
      {error && <p className="cal-error" role="alert">{error}</p>}
      <footer>{value.id && <button className="cal-delete" disabled={busy} onClick={onDelete}><Trash2 size={14}/>삭제</button>}<span role="status">{status}</span>{status === "저장 실패" && <button disabled={busy} onClick={onSave}>다시 저장</button>}</footer>
    </fieldset>}
  </aside>;
}

export type WorkDestination = {
  targetType:"WORK_TIME_ENTRY"|"SUPPLEMENTAL_WORK_ENTRY";
  categoryId:string;
};

// A saved Actual changes source only on explicit confirmation. Until then,
// blur/autosave, close and delete still refer to the original LIFE entry.
function DomainFields({value,categories,busy,onChange,onToWork}:{
  value:CalendarEditorValue;
  categories:CalendarCategory[];
  busy:boolean;
  onChange:(patch:Partial<CalendarEditorValue>)=>void;
  onToWork?:(destination:WorkDestination)=>void;
}) {
  const [draft,setDraft]=useState<WorkDestination|null>(null);
  const persisted=value.kind==="actual" && !!value.id;
  const canMove=persisted && value.sourceType==="LIFE_TIME_ENTRY" && !!onToWork;
  const domain=draft ? "WORK" : value.domainType;
  const category=editorCategories(categories,domain,draft ? draft.categoryId || null : value.categoryId);
  function pickCategory(categoryId:string|null) {
    if(draft) setDraft({...draft,categoryId:categoryId ?? ""});
    else onChange({categoryId});
  }
  return <>
    <label>Domain<select aria-label="Domain" value={domain}
      disabled={value.kind==="actual" && (busy || (persisted && !canMove))}
      onChange={e=>{
        const domainType=e.target.value as "WORK"|"LIFE";
        if(canMove) setDraft(domainType==="WORK" ? {targetType:"WORK_TIME_ENTRY",categoryId:""} : null);
        else onChange({domainType,categoryId:null,phaseId:null});
      }}>
      <option value="WORK">WORK OS</option><option value="LIFE">LIFE OS</option>
    </select></label>
        {value.kind === "actual" && domain === "WORK" && <label>기록 종류<select value={draft?.targetType ?? value.sourceType ?? "WORK_TIME_ENTRY"} disabled={busy || (!!value.id && !draft)} onChange={e => draft ? setDraft({...draft,targetType:e.target.value as WorkDestination["targetType"]}) : onChange({sourceType:e.target.value as CalendarEditorValue["sourceType"]})}><option value="WORK_TIME_ENTRY">정규 업무</option><option value="SUPPLEMENTAL_WORK_ENTRY">추가 업무</option></select></label>}{category && <div className="cal-time-fields cal-category-fields">
          <label>대분류<select aria-label="대분류" value={category.rootId} onChange={e => pickCategory(e.target.value || null)}>
            <option value="">카테고리 없음</option>
            {category.root && !category.root.isActive && <option disabled value={category.root.id}>{category.root.name} (비활성)</option>}
            {category.roots.map(c => <option key={c.id} value={c.id}>{c.name}</option>)}
          </select></label>
          <label>중분류<select aria-label="중분류" value={category.childId} disabled={!category.root?.isActive || category.children.length === 0} onChange={e => pickCategory(e.target.value || category.rootId || null)}>
            <option value="">대분류로 기록</option>
            {category.selected?.parentId && !category.children.some(c => c.id === category.childId) && <option disabled value={category.childId}>{category.selected.name} (비활성)</option>}
            {category.children.map(c => <option key={c.id} value={c.id}>{c.name}</option>)}
          </select></label>
        </div>}
    {draft && <div className="cal-domain-actions">
      {!draft.categoryId && <p role="status">업무 카테고리를 선택하세요.</p>}
      <button type="button" disabled={busy || !category.selected?.isActive}
        onClick={()=>onToWork?.(draft)}>도메인 변경 적용</button>
      <button type="button" disabled={busy} onClick={()=>setDraft(null)}>취소</button>
    </div>}
  </>;
}
