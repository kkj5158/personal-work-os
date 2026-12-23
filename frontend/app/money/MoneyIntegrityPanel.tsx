"use client";

import {useRef,useState} from 'react';
import {moneyApi as api,seoul,won} from '@/lib/money/model';
import type {UnifiedOutcome} from '@/lib/money/unified';
import {useMoneyCache,useMoneyViewState} from './MoneyDataProvider';
import {LoadState,useMoneyData} from './MoneyWebData';

const path='/integrity';
type Policy={enabled:boolean;confirmOrdinary:boolean;publishDirection:boolean;linkTransfers:boolean;estimate?:boolean;fromDate:string;version:number;lastSuccessAt:string|null};
type Status={policy:Policy;counts:{status:string;count:number}[];trackingEstimates?:unknown[];incrementalMinutes:number;dailyKst:string};
type Trial={examined:number;partial:boolean;counts:Record<string,number>};
type Change={id:string;transactionId:string;action:string;undone:boolean};
type Run={id:string;started_at:string;trigger:string;scanned:number;applied:number;confirmed_amount:number;review:number;failed:number;changes:string};
type Exception={id:string;status:string;reason:string;attempts:number};
const labels:Record<string,string>={
 READY:'대기',REVIEW:'추가 근거 필요',FAILED:'실패',NO_CHANGE:'변경 없음',APPLIED:'자동 처리',UNDONE:'되돌림',
 OBSERVE:'입출금 방향 등록',CONFIRM:'금융 유형 확정',LINK:'본인 이체 연결',
 ESTIMATE:'금융 유형 추정',CATEGORY:'카테고리 추정',REFUND_LINK:'환불 원결제 연결',
 RELATION_ESTIMATE:'기존 관계 유형 반영',REFUND_ESTIMATE:'환불 추정',CASH_PAIR:'시각을 보존한 현금 이동 연결',
 QUEUED:'새 거래·근거 변경',INCREMENTAL:'증분 검사',DAILY:'일일 검사',OWNER_SCAN:'즉시 검사',
 FINANCIAL_MEANING_EVIDENCE_REQUIRED:'금융 유형 근거 부족',
 OWNER_OR_ACCOUNT_PROTECTED:'직접 결정 또는 계좌 보호',
 SOURCE_CONFLICT:'원천 근거 충돌',SOURCE_NOT_VERIFIED:'원천 미확인',
 REVIEW_RELATION:'관계 연결 검토',OUTSIDE_SCOPE:'적용 범위 밖',
 AMBIGUOUS_TRANSFER_PAIR:'이체 상대가 여러 건',RETRYABLE_FAILURE:'실행 오류',
};

export function MoneyIntegrityPanel(){
 const cache=useMoneyCache();
 const result=useMoneyData<Status>(path);
 const policy=result.data?.policy;
 const [details,setDetails]=useState(false);
 const runs=useMoneyData<Run[]>(details?path+'/runs':null);
 const exceptions=useMoneyData<Exception[]>(details?path+'/exceptions':null);
 const [from,setFrom]=useState('');
 const [estimate,setEstimate]=useState<boolean|null>(null);
 const fromDate=from||policy?.fromDate||'';
 const [busy,setBusy]=useState(false),locked=useRef(false);
 const [trial,setTrial]=useState<Trial|null>(null);
 const [message,setMessage]=useState(''),[error,setError]=useState('');
 const [undoIds,setUndoIds]=useMoneyViewState<Record<string,string>>('money-integrity-undo',()=>({}));
 const settings={fromDate,confirmOrdinary:policy?.confirmOrdinary??true,publishDirection:policy?.publishDirection??true,
  linkTransfers:policy?.linkTransfers??true,estimate:estimate??policy?.estimate??false};
 function refresh(financial=false){
  cache.invalidate(key=>key===path||key.startsWith(path+'/')||key==='/financial-engine/status');
  if(financial)cache.mutate('transaction');
 }
 async function execute(action:()=>Promise<void>){
  if(locked.current)return;
  locked.current=true;setBusy(true);setError('');setMessage('');
  try{await action();}
  catch(e){setError(e instanceof Error?e.message:'요청 결과를 다시 확인하세요.');}
  finally{locked.current=false;setBusy(false);}
 }
 function toggle(){
  if(!policy)return;
  void execute(async()=>{
   const next=await api.put<Policy>(path+'/policy',{...settings,enabled:!policy.enabled,expectedVersion:policy.version});
   setMessage(next.enabled?'서버 자동 처리를 켰습니다.':'서버 자동 처리를 일시정지했습니다.');
   setEstimate(null);
   refresh();
  });
 }
 function undo(target:string,kind:'runs'|'changes'|'tracking-estimates'){
  void execute(async()=>{
   const key=target?kind+'/'+target:kind,requestId=undoIds[key]??crypto.randomUUID();
   setUndoIds(old=>({...old,[key]:requestId}));
   let outcome:UnifiedOutcome;
   try{outcome=await api.post<UnifiedOutcome>(path+'/'+key+'/undo',{requestId});}
   catch{outcome=await api.get<UnifiedOutcome>('/bookkeeping/unified/outcomes/'+requestId);}
   if(outcome.status==='UNKNOWN'){
    setMessage('결과 확인이 필요합니다. 같은 되돌리기 버튼으로 원래 요청을 다시 확인할 수 있습니다.');
    return;
   }
   setUndoIds(old=>Object.fromEntries(Object.entries(old).filter(([id])=>id!==key)));
   if(outcome.status!=='APPLIED')throw Error(outcome.result?.message??'후속 변경을 먼저 확인하세요.');
   setMessage('자동 처리 되돌리기를 완료했습니다.');
   refresh(true);
  });
 }
 return <section className="money-card al-integrity" aria-label="가계부 상시 자동 처리">
  <h3>가계부 상시 자동 처리</h3>
  <LoadState loading={result.loading||busy} error={error||result.error||runs.error||exceptions.error} hideLastChecked/>
  {policy&&<>
   <p><strong>{policy.enabled?'작동 중':policy.version?'일시정지':'미설정'}</strong>
    {' · '}최근 성공 {policy.lastSuccessAt?seoul(policy.lastSuccessAt):'기록 없음'}
    {' · '}증분 검사 {result.data?.incrementalMinutes}분 · 일일 검사 {result.data?.dailyKst} KST</p>
   <p>검증된 입출금 방향과 금융 유형을 반영하고 근거가 일치한 본인 이체를 연결합니다.</p>
   <div className="al-engine-actions">
    <label><input type="checkbox" checked={settings.estimate} disabled={busy||policy.enabled}
     onChange={e=>{setEstimate(e.target.checked);setTrial(null);}}/> 금융 유형·카테고리 추정 및 과거 추적 공백 보완</label>
    <label>자동 검사 시작일 <input type="date" value={fromDate} disabled={busy||policy.enabled}
     onChange={e=>{setFrom(e.target.value);setTrial(null);}}/></label>
    <button type="button" disabled={busy||!fromDate} onClick={()=>void execute(async()=>{
     setTrial(await api.post<Trial>(path+'/preview',settings));
    })}>읽기 전용 검사</button>
    <button type="button" disabled={busy||!fromDate} onClick={toggle}>
     {policy.enabled?'일시정지':policy.version?'재개':'자동 처리 켜기'}
    </button>
    <button type="button" disabled={busy||!policy.enabled} onClick={()=>void execute(async()=>{
     const run=await api.post<Pick<Run,'applied'|'scanned'>>(path+'/scan',{});
     setMessage(String(run.scanned)+'건 검사 · '+run.applied+'건 적용');
     refresh(true);
    })}>지금 검사</button>
    <button type="button" aria-expanded={details} onClick={()=>setDetails(!details)}>실행 이력 및 예외</button>
   </div>
   {result.data?.counts?.length? <p>{result.data.counts.map(item=>(labels[item.status]??item.status)+' '+item.count+'건').join(' · ')}</p>:null}
   {!!result.data?.trackingEstimates?.length&&<p>과거 추적 추정 {result.data.trackingEstimates.length}개 기간
    {' '}<button type="button" disabled={busy} onClick={()=>undo('','tracking-estimates')}>추적 추정 되돌리기</button></p>}
  </>}
  {trial&&<p role="status">예상 결과 {trial.examined}건{trial.partial?' · 일부 조회':''} · {Object.entries(trial.counts).map(([k,n])=>(labels[k]??k)+' '+n+'건').join(' · ')}</p>}
  {message&&<p role="status">{message}</p>}
  {details&&<>
   <h4>최근 실행</h4>
   {runs.data?.map(run=>{
    const changes=JSON.parse(run.changes) as Change[];
    return <details key={run.id}>
     <summary>{seoul(run.started_at)} · {labels[run.trigger]??run.trigger} · 검사 {run.scanned}건 · 적용 {run.applied}건 · 확정 금액 {won(run.confirmed_amount)}</summary>
     <p>추가 검토 {run.review}건 · 실패 {run.failed}건</p>
     {changes.some(x=>!x.undone)&&<button type="button" disabled={busy} onClick={()=>undo(run.id,'runs')}>이 실행 되돌리기</button>}
     <ul>{changes.map(change=><li key={change.id}>
      {labels[change.action]??change.action} · <a href={'/money/bookkeeping?transactionId='+change.transactionId}>거래 보기</a>
      {change.undone?' · 되돌림':<button type="button" disabled={busy} onClick={()=>undo(change.id,'changes')}>이 처리 되돌리기</button>}
     </li>)}</ul>
    </details>;
   })}
   <h4>추가 검토 및 실패</h4>
   {exceptions.data?.length?<ul>{exceptions.data.map(item=><li key={item.id}>
    {labels[item.reason]??item.reason} · <a href={'/money/bookkeeping?transactionId='+item.id}>거래 보기</a>
   </li>)}</ul>:<p>표시할 예외가 없습니다.</p>}
  </>}
 </section>;
}
