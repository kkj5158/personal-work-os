"use client";
import React, {useEffect,useRef,useState,type ReactNode} from 'react';
import {createPortal} from 'react-dom';
import {attentionApi} from '@/lib/api/attention';
import AttentionConnections from './AttentionConnections';
import {ApiError} from '@/lib/api/client';
import type {IntakeReceipt,IntakeState} from '@/lib/api/attention';

export function ReceiptLine({receipt,label}:{receipt?:IntakeReceipt|null;label:string}){
 const format=(date:string)=>new Date(date).toLocaleString('ko-KR',{timeZone:'Asia/Seoul',hour12:false});
 if(receipt===undefined)return <p>{label} 수신 기록 확인 중</p>;
 if(!receipt)return <p>{label} 목표 보고 수신 기록이 없습니다.</p>;
 const delay=Date.parse(receipt.receivedAt)-Date.parse(receipt.occurredAt);
 return <p>{label} 최근 수신 <time dateTime={receipt.receivedAt}>{format(receipt.receivedAt)}</time> (한국 시간)
   {label==='Desktop' && (delay<0?' · 기기 시간 확인 필요':delay>=30000?' · 발생 후 '+Math.floor(delay/1000)+'초 뒤 수신':'')}</p>;
}

export function GoalConsent(){
 const [status,setStatus]=useState<IntakeState>(), [pending,setPending]=useState(false);
 const [error,setError]=useState(''), [retry,setRetry]=useState(0);
 const epoch=useRef(0);
 useEffect(()=>{
  const current=++epoch.current;
  attentionApi.intake().then(value=>{
   if(current===epoch.current){setStatus(value);setError('');}
  }).catch(e=>{
   if(current===epoch.current)setError(e instanceof ApiError&&[401,403].includes(e.status)
     ?'계정 인증 또는 조회 권한을 확인해 주세요.':'수신 상태를 조회하지 못했습니다. 연결을 확인해 주세요.');
  });
  return ()=>{epoch.current++;};
 },[retry]);
 async function change(){
  if(!status||pending||error)return;
  const current=++epoch.current;
  setPending(true);
  try{
   const chatEnabled=await attentionApi.chatConsent(!status.chatEnabled);
   if(current===epoch.current)setStatus({...status,chatEnabled});
  }catch(e){
   if(current===epoch.current)setError(e instanceof ApiError&&[401,403].includes(e.status)
    ?'수신 설정 변경 권한이 없습니다. 계정을 확인해 주세요.':'변경 결과를 확인하지 못했습니다. 다시 조회해 주세요.');
  }finally{if(current===epoch.current)setPending(false);}
 }
 return <section aria-labelledby="wq-chat-consent">
  <h3 id="wq-chat-consent">ChatGPT 업무 보고</h3>
  <p>ORBIT 앱이 보고 도구를 호출하면 작업명, 요약, 세부 항목과 원본 참조를 저장합니다. 중지해도 기존 카드와 메모는 유지됩니다.</p>
  {error?<p role="alert">{error}</p>:<>
   <p role="status">{!status?'설정 확인 중':status.chatEnabled?'새 보고 수신 허용':'수신 동의 꺼짐 · 새 보고가 저장되지 않습니다.'}</p>
   <button disabled={!status||pending} onClick={change}>{status?.chatEnabled?'새 보고 수신 중지':'동의하고 보고 수신'}</button>
   <ReceiptLine receipt={status?.chat} label="ChatGPT"/>
   <ReceiptLine receipt={status?.desktop} label="Desktop"/>
  </>}
  <button disabled={pending} onClick={()=>{setError('');setStatus(undefined);setRetry(n=>n+1);}}>수신 상태 다시 조회</button>
  <details><summary>보고가 보이지 않을 때</summary>
   <p>ChatGPT 설정에서 ORBIT 앱의 work_queue_observe 노출과 작업큐 쓰기 권한을 확인하세요. 대화별 도구 호출 여부와 거부 사유는 이 화면에서 확인할 수 없습니다.</p>
   <p>Desktop은 기기 연결 후 폴더 승인과 훅 신뢰 검토가 필요합니다. 현재 훅 실행 여부와 기기의 미전송 수는 웹에서 알 수 없습니다.</p>
  </details>
 </section>;
}
export default function AttentionSettings({onClose,onHistory,history}:{onClose:()=>void;onHistory:()=>void;history:ReactNode}){
 const dialog=useRef<HTMLDialogElement>(null);const [tab,setTab]=useState<'connections'|'history'>('connections');
 useEffect(()=>{const previous=document.activeElement as HTMLElement|null,element=dialog.current!;element.showModal();const overflow=document.body.style.overflow;document.body.style.overflow='hidden';return()=>{element.close();document.body.style.overflow=overflow;previous?.focus();};},[]);
 return createPortal(<dialog ref={dialog} className="aq-settings-drawer" aria-labelledby="aq-settings-title" aria-modal="true" onKeyDown={e=>{if(e.key!=='Tab')return;const nodes=[...e.currentTarget.querySelectorAll<HTMLElement>('button:not(:disabled),input:not(:disabled),textarea:not(:disabled),a[href],summary,[tabindex="0"]')].filter(node=>node.getClientRects().length);const first=nodes[0],last=nodes.at(-1);if(e.shiftKey&&document.activeElement===first){e.preventDefault();last?.focus();}else if(!e.shiftKey&&document.activeElement===last){e.preventDefault();first?.focus();}}} onCancel={e=>{e.preventDefault();onClose();}} onClick={e=>{if(e.target===dialog.current){const r=dialog.current.getBoundingClientRect();if(e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom)onClose();}}}><header><div><h2 id="aq-settings-title">WORK QUEUE 설정</h2><p>연결 상태를 확인하고 안전하게 관리합니다.</p></div><button autoFocus aria-label="설정 닫기" onClick={onClose}>×</button></header><nav aria-label="설정 메뉴"><button aria-pressed={tab==='connections'} onClick={()=>setTab('connections')}>연결 관리</button><button aria-pressed={tab==='history'} onClick={()=>{setTab('history');onHistory();}}>숨김 기록</button></nav><div className="aq-settings-body">{tab==='connections'?<><GoalConsent/><AttentionConnections/></>:<>{history||<p>숨김 기록을 불러오는 중…</p>}</>}</div></dialog>,document.body);
}
