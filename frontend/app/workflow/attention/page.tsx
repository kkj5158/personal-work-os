"use client";
import {Profiler,useCallback,useEffect,useMemo,useRef,useState,type FormEvent} from 'react';
import {attentionApi,type AttentionItem,type AttentionMutation,type AttentionFeed,type AttentionGroup} from '@/lib/api/attention';
import {ApiError,apiClient} from '@/lib/api/client';
import WorkQueueBoard from './WorkQueueBoard';
import {useWorkflow} from '../WorkflowContext';
import AttentionSettings from './AttentionSettings';
import AttentionCard from './AttentionCard';
import ManagedConsent from './ManagedConsent';
import AttentionBoard from './AttentionBoard';
import {GROUPS,itemGroup,groundedSummary,originLabel,chronological} from './cardModel';
import './attention.css';
const emptyDraft={action:'',projectId:'',projectLabel:'',workTaskId:'',url:''};
const emptyLanes:never[]=[];
function profile(_id:string,phase:string,actualDuration:number,_base:number,start:number,commit:number){if(location.hostname==='127.0.0.1')performance.measure('attention:render',{start,end:commit,detail:{phase,actualDuration}});}
function paint(){requestAnimationFrame(()=>requestAnimationFrame(()=>{performance.mark('attention:group-paint');const inputs=performance.getEntriesByName('attention:group-input');if(inputs.length)performance.measure('attention:group-visible',{start:inputs.at(-1)!.startTime,end:performance.now()});}));}
export default function AttentionPage(){
 const [mode,setMode]=useState<"current"|"legacy"|"error"|"paused">();
 useEffect(()=>{
  const controller=new AbortController();
  void apiClient.get<{enabled:boolean;legacyPaused?:boolean}>("/api/workflow/work-queue/mode",controller.signal)
   .then(value=>setMode(value.enabled && new URLSearchParams(location.search).get("legacy") !== "1" ? "current" : value.legacyPaused ? "paused" : "legacy"))
   .catch((error:unknown)=>{if(!controller.signal.aborted)setMode(error instanceof ApiError && error.status===404 ? "legacy" : "error");});
  return ()=>controller.abort();
 },[]);
 if(mode==="current")return <WorkQueueBoard/>;
 if(mode==="legacy")return <LegacyAttentionPage/>;
 return <p role="status">{mode==="error"?"작업큐에 연결하지 못했습니다.":mode==="paused"?"작업큐 접수를 일시 중지했습니다.":"작업큐 연결 중…"}</p>;
}
function LegacyAttentionPage(){
 const workflow=useWorkflow();
 const [feed,setFeed]=useState<AttentionFeed|null>(null),[mode,setMode]=useState<'GROUP'|'STACK'>('GROUP'),[query,setQuery]=useState(''),[search,setSearch]=useState(''),[kind,setKind]=useState(''),[intent,setIntent]=useState(''),[incomplete,setIncomplete]=useState(false);
 const [error,setError]=useState(''),[offline,setOffline]=useState(false),[busy,setBusy]=useState(false),[settings,setSettings]=useState(false),[capture,setCapture]=useState(false),[draft,setDraft]=useState(emptyDraft),[edit,setEdit]=useState<AttentionItem|null>(null),[editAction,setEditAction]=useState(''),[incoming,setIncoming]=useState<AttentionFeed|null>(null),[held,setHeld]=useState(0),[dragging,setDragging]=useState(false),[undo,setUndo]=useState<AttentionItem|null>(null),[retry,setRetry]=useState<{item:AttentionItem;group:AttentionGroup;body:object;conflict:boolean}|null>(null),[history,setHistory]=useState<AttentionItem[]|null>(null),[historyCursor,setHistoryCursor]=useState<string|null>(null),[recovery,setRecovery]=useState<AttentionItem|null>(null),[recoveryUrl,setRecoveryUrl]=useState('');
 const current=useRef<AttentionFeed|null>(null),holds=useRef(new Set<string>()),drag=useRef(false),working=useRef(false),tag=useRef<string|undefined>(undefined),serial=useRef(0),applied=useRef(0),searchComposing=useRef(false),filterKey=useRef('');
 const filters=useMemo(()=>({q:search,kind,intent,incomplete}),[search,kind,intent,incomplete]);
 const install=useCallback((next:AttentionFeed)=>{if(current.current?.ownerScope===next.ownerScope&&next.queueRevision<current.current.queueRevision)return;current.current=next;setFeed(next);},[]);
 const hold=useCallback((id:string,value:boolean)=>{if(value)holds.current.add(id);else holds.current.delete(id);setHeld(holds.current.size);},[]);
 const detailHold=useCallback((id:string,value:boolean)=>hold('detail-memo:'+id,value),[hold]);
 const dragHold=useCallback((value:boolean)=>{drag.current=value;setDragging(value);},[]);
 useEffect(()=>{if(searchComposing.current)return;const t=setTimeout(()=>setSearch(query),250);return()=>clearTimeout(t);},[query]);
 const refresh=useCallback(async(force=false)=>{
  const request=++serial.current,key=JSON.stringify(filters),changedFilter=key!==filterKey.current;if(changedFilter){filterKey.current=key;tag.current=undefined;}
  try{
   const first=await attentionApi.feed(filters,'',force?undefined:tag.current);if(request<applied.current)return;
   if(!first.data){setOffline(false);return;}
   let next=first.data;const changedOwner=!!current.current&&next.ownerScope!==current.current.ownerScope;
   const wanted=changedFilter||changedOwner?100:current.current?.items.length??100;
   while(next.nextCursor&&next.items.length<wanted){const page=await attentionApi.feed(filters,next.nextCursor);if(page.data&&page.data.ownerScope===next.ownerScope)next={...page.data,items:[...next.items,...page.data.items]};else break;}
   if(request<applied.current||key!==filterKey.current)return;applied.current=request;setOffline(false);tag.current=first.etag??undefined;
   if(changedOwner){holds.current.clear();drag.current=false;setHeld(0);setDragging(false);setEdit(null);setCapture(false);setUndo(null);setHistory(null);setSettings(false);setRetry(null);setRecovery(null);}
   if(!changedOwner&&current.current&&next.queueRevision<current.current.queueRevision)return;
   if(!changedOwner&&(holds.current.size||drag.current||working.current)){setIncoming(next);}else{install(next);setIncoming(null);}
  }catch(e){if(e instanceof ApiError&&e.status===409){tag.current=undefined;setError('목록이 갱신되었습니다. 새로고침으로 최신 시간순 목록을 확인해 주세요.');}else setOffline(true);}
 },[filters,install]);
 useEffect(()=>{void refresh();const timer=setInterval(()=>void refresh(),10000),focus=()=>void refresh();window.addEventListener('focus',focus);return()=>{clearInterval(timer);window.removeEventListener('focus',focus);};},[refresh]);
 const accept=useCallback((result:AttentionMutation)=>{const old=current.current;if(!old||!result.item)return;const item=result.item;const next={...old,queueRevision:Math.max(old.queueRevision,result.queueRevision),items:old.items.map(value=>value.id===item.id&&value.revision<=item.revision?{...item,content:value.content??item.content}:value)};install(next);setIncoming(value=>value&&value.queueRevision>result.queueRevision?value:null);setEdit(value=>value?.id===item.id&&value.revision<=item.revision?{...item,content:value.content??item.content}:value);tag.current=undefined;},[install]);
 async function more(){if(!current.current?.nextCursor||working.current)return;working.current=true;setBusy(true);try{const page=await attentionApi.feed(filters,current.current.nextCursor);if(page.data&&page.data.ownerScope===current.current.ownerScope)install({...page.data,items:[...current.current.items,...page.data.items].sort(chronological)});setError('');}catch(e){setError(e instanceof ApiError&&e.status===409?'다른 곳에서 목록이 바뀌었습니다. 새로고침 후 더 불러와 주세요.':'다음 페이지를 불러오지 못했습니다.');}finally{working.current=false;setBusy(false);}}
 async function mutate(work:()=>Promise<AttentionMutation>){if(working.current||offline)return null;working.current=true;setBusy(true);setError('');try{const result=await work();accept(result);return result;}catch(e){setError(e instanceof ApiError&&e.status===409?'다른 곳에서 바뀌었습니다. 입력 내용은 유지됩니다. 최신 항목을 확인해 주세요.':'저장하지 못했습니다. 입력 내용은 유지됩니다.');if(e instanceof ApiError&&e.details.latest)setEdit(value=>value?.id===(e.details.latest as AttentionItem).id?e.details.latest as AttentionItem:value);return null;}finally{working.current=false;setBusy(false);tag.current=undefined;void refresh(true);}}
 const transition=useCallback(async(item:AttentionItem,group:AttentionGroup,replay?:{body:object;conflict:boolean})=>{
  if(working.current||offline)return;
  const latest=current.current?.items.find(i=>i.id===item.id)??item;
  if(latest.source.generation!==item.source.generation){setError('출처 이벤트가 바뀌었습니다. 항목을 다시 확인해 주세요.');return;}
  const body=replay&&!replay.conflict?replay.body:{operationId:crypto.randomUUID(),expectedRevision:latest.revision,expectedGeneration:item.source.generation,group};
  const before=current.current;if(!before)return;working.current=true;setBusy(true);setError('');setRetry(null);
  performance.mark('attention:group-input');
  const from=itemGroup(latest),totals={...before.totals};if(from!==group){totals[from]--;totals[group]++;}
  install({...before,totals,items:before.items.map(i=>i.id===item.id?{...i,status:group==='COMPLETED'?'COMPLETED':'OPEN',queueGroup:group,previousOpenGroup:from==='COMPLETED'?i.previousOpenGroup:from}:i)});paint();
  let reconcile=true;
  try{const result=await attentionApi.command(item.id,'group',body);reconcile=result.queueRevision!==before.queueRevision+1;accept(result);tag.current=undefined;if(group==='COMPLETED'&&result.item)setUndo(result.item);else setUndo(null);}
  catch(e){install(before);const conflict=e instanceof ApiError&&e.status===409;if(conflict&&e.details.latest)accept({operationId:'',queueRevision:Number(e.details.queueRevision??before.queueRevision),item:e.details.latest as AttentionItem});setRetry({item,group,body,conflict});setError(conflict?'다른 곳에서 바뀌었습니다. 최신 항목을 확인하고 이동을 다시 시도할 수 있습니다.':'연결 오류로 표시를 복원했습니다. 같은 요청을 안전하게 다시 시도할 수 있습니다.');}
  finally{working.current=false;setBusy(false);tag.current=undefined;if(reconcile)void refresh(true);}
 },[offline,install,accept,refresh]);
 const toggle=useCallback((item:AttentionItem)=>void transition(item,item.status==='COMPLETED'?item.previousOpenGroup??'ACTIVE':'COMPLETED'),[transition]);
 const move=useCallback((item:AttentionItem,group:string)=>void transition(item,group as AttentionGroup),[transition]);
 const source=useCallback((item:AttentionItem)=>{try{if(item.source.url&&new URL(item.source.url).protocol==='https:'){window.open(item.source.url,'_blank','noopener,noreferrer');return;}}catch{}setRecovery(item);setRecoveryUrl('');},[]);
 const select=useCallback((item:AttentionItem)=>{setEdit(item);setEditAction(item.action);},[]);
 useEffect(()=>{hold('detail',!!edit);return()=>hold('detail',false);},[edit?.id,hold]);
 const cardProps=useMemo(()=>({lanes:emptyLanes,disabled:offline,groupMode:mode==='GROUP',onComplete:toggle,onSource:source,onEdit:select,onMemo:accept,onHold:hold,onMove:move}),[offline,mode,toggle,source,select,accept,hold,move]);
 async function submit(e:FormEvent){e.preventDefault();const id=crypto.randomUUID(),task=workflow.tasks.find(t=>t.id===draft.workTaskId);const result=await mutate(()=>attentionApi.create({operationId:crypto.randomUUID(),id,action:draft.action,projectId:task?.projectId??(draft.projectId||undefined),projectLabel:draft.projectLabel,workTaskId:draft.workTaskId||undefined,source:{kind:task?'POS':draft.url?'WEB':'LOCAL_APP',reference:task?.id??id,url:draft.url||undefined,producer:'MANUAL',intent:'REVIEW_REQUIRED',generation:id,completionPolicy:'ACK_ONLY'}}));if(result){setCapture(false);setDraft(emptyDraft);}}
 async function hidden(cursor=''){try{const result=await attentionApi.history('DISMISSED','',cursor);setHistory(old=>cursor?[...old??[],...result.items]:result.items);setHistoryCursor(result.nextCursor??null);}catch{setError('숨김 기록을 불러오지 못했습니다.');}}
 const total=feed?Object.values(feed.totals).reduce((a,b)=>a+b,0):0;
 return <main className="aq-page"><header className="aq-heading"><div><h1>WORK QUEUE</h1><span>확인할 결과와 다음 행동을 한눈에 관리합니다.</span></div><div><button onClick={()=>setCapture(true)}>＋ 빠른 추가</button><button aria-label="WORK QUEUE 설정" onClick={()=>setSettings(!settings)}>⚙</button></div></header>
 {feed?.managedContentEnabled&&<ManagedConsent onAccepted={()=>void refresh(true)}/>}
 <div className="aq-overview"><div><b>{total}</b><span>전체</span></div>{GROUPS.map(g=><div key={g.id}><b>{feed?.totals[g.id]??0}</b><span>{g.name}</span></div>)}</div>
 <div className="aq-toolbar"><div role="group" aria-label="보기 방식"><button aria-pressed={mode==='GROUP'} disabled={busy||!!held||dragging} onClick={()=>setMode('GROUP')}>그룹</button><button aria-pressed={mode==='STACK'} disabled={busy||!!held||dragging} onClick={()=>setMode('STACK')}>스택</button></div><input aria-label="작업 검색" placeholder="작업명 · 프로젝트 · 요약 · 메모 검색" maxLength={100} value={query} disabled={busy||!!held||dragging} onCompositionStart={()=>{searchComposing.current=true;}} onCompositionEnd={e=>{searchComposing.current=false;setSearch(e.currentTarget.value);}} onChange={e=>setQuery(e.target.value)}/><select aria-label="출처 필터" value={kind} disabled={busy||!!held||dragging} onChange={e=>setKind(e.target.value)}><option value="">모든 출처</option>{['CHATGPT','CODEX_DESKTOP','CODEX_WEB','CLAUDE_CODE','POS','TEAM_KAFKA','WEB','LOCAL_APP'].map(k=><option key={k}>{k}</option>)}</select><select aria-label="이벤트 필터" value={intent} disabled={busy||!!held||dragging} onChange={e=>setIntent(e.target.value)}><option value="">모든 이벤트</option>{[['MANAGED_CODEX','관리형 Codex'],['RESPONSE_COMPLETED','응답 완료'],['COMPLETED','작업 완료'],['NEEDS_USER_INPUT','입력 필요'],['FAILED','실패'],['BLOCKED','진행 막힘'],['REVIEW_REQUIRED','검토 필요']].map(([id,label])=><option key={id} value={id}>{label}</option>)}</select><label><input type="checkbox" checked={incomplete} disabled={busy||!!held||dragging} onChange={e=>setIncomplete(e.target.checked)}/> 정보 부족만</label></div>
 <p className="aq-legend">스택은 세 그룹을 생성 시각 최신순으로 합칩니다. 완료는 작업큐 확인 완료이며, 원본 업무 상태는 변경되지 않습니다.</p>
 {offline&&<p className="aq-status" role="status">연결이 끊겼습니다. 마지막 목록을 보고 있습니다.</p>}{error&&<p className="aq-error" role="alert">{error}{retry&&<button disabled={busy||offline} onClick={()=>void transition(retry.item,retry.group,retry)}>이동 다시 시도</button>}</p>}
 {incoming&&<button className="aq-incoming" disabled={busy||!!held||dragging} onClick={()=>{install(incoming);setIncoming(null);}}>목록 변경 · 표시</button>}
 {!feed?<p className="aq-empty">불러오는 중…</p>:<fieldset disabled={busy} className="aq-board-fieldset" aria-busy={busy}><Profiler id="AttentionBoard" onRender={profile}><AttentionBoard feed={feed} mode={mode} cardProps={cardProps} onDragHold={dragHold} onMove={move}/></Profiler></fieldset>}
 <footer className="aq-footer"><span>{feed?.items.length??0} / {total}개 표시{feed?.nextCursor?' · 다음 페이지 있음':''}</span>{feed?.nextCursor&&<button disabled={busy||!!held||dragging} onClick={()=>void more()}>100개 더 불러오기</button>}<button disabled={busy||!!held||dragging} onClick={()=>void refresh(true)}>새로고침</button></footer>
 {undo&&<p className="aq-undo" role="status">작업큐 확인 완료 <button disabled={busy||offline} onClick={()=>void transition(undo,undo.previousOpenGroup??'ACTIVE')}>되돌리기</button></p>}
 {settings&&<AttentionSettings onClose={()=>setSettings(false)} onHistory={()=>void hidden()} history={history&&<section className="aq-history"><h2>숨김 기록</h2>{history.length===0&&<p>숨긴 항목이 없습니다.</p>}{history.map(item=><AttentionCard key={item.id} {...cardProps} item={item} history onComplete={async value=>{if(await mutate(()=>attentionApi.command(value.id,'reopen',{operationId:crypto.randomUUID(),expectedRevision:value.revision,expectedGeneration:value.source.generation})))void hidden();}}/>)}{historyCursor&&<button onClick={()=>void hidden(historyCursor)}>더 보기</button>}</section>}/>}
 {capture&&<div className="aq-overlay"><form className="aq-dialog" onSubmit={e=>void submit(e)}><h2>빠른 추가</h2><label>확인할 일<input autoFocus required maxLength={100} value={draft.action} onChange={e=>setDraft({...draft,action:e.target.value})}/></label><label>프로젝트<select value={draft.projectId} onChange={e=>setDraft({...draft,projectId:e.target.value,workTaskId:''})}><option value="">직접 입력</option>{workflow.projects.map(p=><option key={p.id} value={p.id}>{p.title}</option>)}</select></label>{!draft.projectId&&<input aria-label="프로젝트 이름" maxLength={40} placeholder="프로젝트 이름 (선택)" value={draft.projectLabel} onChange={e=>setDraft({...draft,projectLabel:e.target.value})}/>}<label>연결할 작업<select value={draft.workTaskId} onChange={e=>setDraft({...draft,workTaskId:e.target.value})}><option value="">없음</option>{workflow.tasks.filter(t=>!draft.projectId||t.projectId===draft.projectId).map(t=><option key={t.id} value={t.id}>{t.title}</option>)}</select></label><label>출처 URL<input type="url" pattern="https://.*" value={draft.url} onChange={e=>setDraft({...draft,url:e.target.value})}/></label><div className="aq-dialog-buttons"><button type="button" onClick={()=>setCapture(false)}>취소</button><button disabled={busy||offline}>추가</button></div></form></div>}
 {edit&&<aside className="aq-details-pane" role="dialog" aria-modal="false" aria-label="작업 상세"><header><h2>작업 상세</h2><button onClick={()=>setEdit(null)}>닫기</button></header><form onSubmit={async e=>{e.preventDefault();const result=await mutate(()=>attentionApi.edit(edit.id,{operationId:crypto.randomUUID(),expectedRevision:edit.revision,action:editAction}));if(result?.item){setEdit(result.item);setEditAction(result.item.action);}}}><label>작업 제목<input autoFocus required maxLength={100} value={editAction} onChange={e=>setEditAction(e.target.value)}/></label><button disabled={busy||offline}>제목 저장</button></form><dl><dt>생성 시각</dt><dd>{new Date(edit.createdAt).toLocaleString('ko-KR')}</dd><dt>프로젝트</dt><dd>{edit.projectLabel||'개인'}</dd><dt>출처</dt><dd>{edit.source.kind} · {edit.source.reference||'참조 없음'}</dd><dt>원본 URL</dt><dd>{edit.source.url||'연결 없음'}</dd><dt>요약 출처</dt><dd>{originLabel[groundedSummary(edit).origin]}</dd><dt>요약</dt><dd>{groundedSummary(edit).text}</dd></dl><AttentionCard {...cardProps} item={edit} disabled={busy||offline} onHold={detailHold} onEdit={()=>{}}/><div className="aq-movement">{GROUPS.filter(g=>g.id!==itemGroup(edit)).map(g=><button key={g.id} disabled={busy||offline} onClick={()=>void transition(edit,g.id)}>{g.name}(으)로 이동</button>)}</div>{edit.status==='OPEN'&&<button disabled={busy||offline} onClick={async()=>{if(await mutate(()=>attentionApi.command(edit.id,'dismiss',{operationId:crypto.randomUUID(),expectedRevision:edit.revision,expectedGeneration:edit.source.generation})))setEdit(null);}}>숨기기</button>}</aside>}
 {recovery&&<div className="aq-overlay"><form className="aq-dialog" onSubmit={async e=>{e.preventDefault();if(await mutate(()=>attentionApi.command(recovery.id,'target',{operationId:crypto.randomUUID(),expectedRevision:recovery.revision,expectedGeneration:recovery.source.generation,source:{...recovery.source,url:recoveryUrl}})))setRecovery(null);}}><h2>출처 다시 연결</h2><p>저장된 HTTPS 주소가 없습니다. 원본 주소를 연결해 주세요.</p>{recovery.source.reference&&<button type="button" onClick={()=>void navigator.clipboard.writeText(recovery.source.reference!)}>참조 ID 복사</button>}<input required type="url" pattern="https://.*" aria-label="원본 HTTPS 주소" value={recoveryUrl} onChange={e=>setRecoveryUrl(e.target.value)}/><button disabled={busy||offline}>연결 저장</button><button type="button" onClick={()=>setRecovery(null)}>닫기</button></form></div>}
 </main>;
}
