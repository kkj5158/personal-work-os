"use client";
import {useEffect,useRef,useState,type ReactNode} from 'react';
import {createPortal} from 'react-dom';
import {attentionApi} from '@/lib/api/attention';
import AttentionConnections from './AttentionConnections';
function GoalConsent(){
 const [enabled,setEnabled]=useState<boolean>(),[pending,setPending]=useState(false),[failed,setFailed]=useState(false);
 useEffect(()=>{let cancelled=false;attentionApi.chatConsent().then(value=>{if(!cancelled)setEnabled(value);}).catch(()=>{if(!cancelled)setFailed(true);});return()=>{cancelled=true;};},[]);
 return <section><h3>ChatGPT 업무 보고</h3>
  <p>연결한 ORBIT 앱이 도구를 호출하면 작업명, 요약, 세부 항목과 원본 참조를 저장합니다. 모든 대화가 자동으로 전달되지는 않습니다. 중지해도 지금까지의 카드와 메모는 유지됩니다.</p>
  <button disabled={enabled===undefined||pending} onClick={async()=>{setPending(true);setFailed(false);try{setEnabled(await attentionApi.chatConsent(!enabled));}catch{setFailed(true);}finally{setPending(false);}}}>{enabled?'새 보고 수신 중지':'동의하고 보고 수신'}</button>
  {failed&&<p role="alert">연결 설정을 확인하지 못했습니다. 다시 시도해 주세요.</p>}
 </section>;
}
export default function AttentionSettings({onClose,onHistory,history}:{onClose:()=>void;onHistory:()=>void;history:ReactNode}){
 const dialog=useRef<HTMLDialogElement>(null);const [tab,setTab]=useState<'connections'|'history'>('connections');
 useEffect(()=>{const previous=document.activeElement as HTMLElement|null,element=dialog.current!;element.showModal();const overflow=document.body.style.overflow;document.body.style.overflow='hidden';return()=>{element.close();document.body.style.overflow=overflow;previous?.focus();};},[]);
 return createPortal(<dialog ref={dialog} className="aq-settings-drawer" aria-labelledby="aq-settings-title" aria-modal="true" onKeyDown={e=>{if(e.key!=='Tab')return;const nodes=[...e.currentTarget.querySelectorAll<HTMLElement>('button:not(:disabled),input:not(:disabled),a[href],summary,[tabindex="0"]')].filter(node=>node.getClientRects().length);const first=nodes[0],last=nodes.at(-1);if(e.shiftKey&&document.activeElement===first){e.preventDefault();last?.focus();}else if(!e.shiftKey&&document.activeElement===last){e.preventDefault();first?.focus();}}} onCancel={e=>{e.preventDefault();onClose();}} onClick={e=>{if(e.target===dialog.current){const r=dialog.current.getBoundingClientRect();if(e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom)onClose();}}}><header><div><h2 id="aq-settings-title">WORK QUEUE 설정</h2><p>연결 상태를 확인하고 안전하게 관리합니다.</p></div><button autoFocus aria-label="설정 닫기" onClick={onClose}>×</button></header><nav aria-label="설정 메뉴"><button aria-pressed={tab==='connections'} onClick={()=>setTab('connections')}>연결 관리</button><button aria-pressed={tab==='history'} onClick={()=>{setTab('history');onHistory();}}>숨김 기록</button></nav><div className="aq-settings-body">{tab==='connections'?<><GoalConsent/><AttentionConnections/></>:<>{history||<p>숨김 기록을 불러오는 중…</p>}</>}</div></dialog>,document.body);
}
