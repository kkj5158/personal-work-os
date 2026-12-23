"use client";
import {useContext,useEffect,useRef,useState} from 'react';
import {useSearchParams} from 'next/navigation';
import {createPortal} from 'react-dom';
import {ArrowDownLeft,ArrowUpRight,ArrowLeftRight,ChevronRight,Ellipsis,Plus,Search,SlidersHorizontal} from 'lucide-react';
import {moneyApi as api,seoul,type Account,type Category,type Transaction} from '@/lib/money/model';
import {moneyAmount} from '@/lib/money/accounts';
import {UNIFIED} from '@/lib/money/unified';
import {ACCOUNT_LEDGER,categoryEligible,ledgerDisplayType,ledgerTypes,type LedgerRow,type LedgerOperation} from '@/lib/money/accountLedger';
import {baseDirection,type BaseDirection} from '@/lib/money/categorySemantics';
import type {BookCategoryFilter,LoanFilter,ProvisionalFilter} from '@/lib/money/monthly';
import {reviewLedgerHref} from '@/lib/money/reviewWorkflow';
import {processingPath} from '@/lib/money/processing';
import {resourceKey} from '@/lib/money/cache';
import {useMoneyCache,useMoneyViewState,useMoneyRows,useMoneyRow} from './MoneyDataProvider';
import {LoadState,useMoneyData,type BookFields,type BookRow} from './MoneyWebData';
import {GroupedAccountFilter} from './MoneyGroupedAccountFilter';
import {CategoryFilters} from './MoneyCategoryPicker';
import {LedgerCategory,useLedgerCategories} from './MoneyLedgerCategory';
import {MoneyFinancialEngine} from './MoneyFinancialEngine';
import {AccountLedgerEditor} from './MoneyAccountLedgerEditor';
import {FinancialTypePicker,useFinancialDecisions,DecisionStatus} from './MoneyLedgerFinancialType';
import {useMoneyProcessing} from './MoneyProcessingRows';
import {RegistrationAction,CancellationHistory} from './MoneyRegistration';
import {AccountLabel,type Props} from './MoneyWebViews';
import {InlineText} from './MoneyBookkeeping';
import {MoneyPanel,PanelContext} from './MoneyPanel';
import './money-unified.css';

export {UnifiedFinancialAction} from './MoneyFinancialEditor';

type Slice = BookCategoryFilter | {kind:'FAMILY_SUPPORT';categoryId:string;label:string};
type TableRow = LedgerRow & {originalTitle?:string|null;contributionAmount?:number|null;contributionCategoryId?:string|null};
type Direction = BaseDirection | 'ALL';
type TablePage = {
 items:TableRow[];
 total:number;
 filteredAmount?:number|null;
 currency?:string|null;
 directionCounts?:Record<Direction,number>;
};
type LedgerProps = Props & {
 slice:Slice|null;
 provisional?:ProvisionalFilter|null;
 repayment:LoanFilter|null;
 accountIds:string[]|null;
 onAccounts:(ids:string[]|null)=>void;
 onClear:()=>void;
 scroll:number;
};
const directions = [['ALL','전체'],['INCOME','입금'],['EXPENSE','출금'],['TRANSFER','이체']] as const;
const pageSize=10;
const headers = [
 ['date','일시'],['description','거래처 · 메모'],['account','계좌'],
 ['type','금융 유형'],['category','카테고리'],['amount','금액'],['detail','상세'],
] as const;

export function ledgerTitle(row:TableRow) {
 const title=row.book?.overrides.title?.trim() || row.book?.ruleDefaults.title?.trim() || row.originalTitle?.trim();
 return title || row.book?.counterpartyText?.trim() || row.counterparty_text?.trim() || row.title?.trim() || '거래처 미확인';
}
function LedgerDate({row}:{row:TableRow}) {
 const [date,time]=seoul(row.occurred_at,row.occurrence_precision).split(/[T ]/,2);
 return <time dateTime={row.occurrence_precision==='DAY'?date:row.occurred_at} title={seoul(row.occurred_at,row.occurrence_precision)+' KST'}>
  <strong>{date.replaceAll('-','.')}</strong><small>{row.occurrence_precision==='DAY'?'시각 미제공':time?.slice(0,5)}</small>
 </time>;
}
function LedgerAccounts({row,accounts}:{row:TableRow;accounts:Account[]}) {
 const transfer=baseDirection(row)==='TRANSFER';
 const source=row.from_account_id,destination=row.to_account_id;
 const fallback=row.transfer_destination_status==='UNTRACKED_OWNED'?'과거 본인 계좌 · 관리 제외':'받는 계좌 미확정';
 if(transfer) return <div className="money-unified-account-path">
  <AccountLabel id={source} accounts={accounts} fallback="보내는 계좌 미확정"/>
  <span className="money-unified-destination"><span aria-hidden="true">→ </span><AccountLabel id={destination} accounts={accounts} fallback={fallback}/></span>
 </div>;
 const incoming=baseDirection(row)==='INCOME';
 return <AccountLabel id={incoming?destination:source} accounts={accounts} fallback={incoming?'받는 계좌 미확인':'보내는 계좌 미확인'}/>;
}
function rowAmount(row:TableRow) {
 const direction=baseDirection(row);
 return (direction==='TRANSFER'?'':direction==='INCOME'?'+':'−')+moneyAmount(Math.abs(row.amount),row.currency);
}

function UnifiedDetail({id,repayment,onClose,accounts,categories,pending,onPending,openAdvanced,openOriginal}:{id:string;repayment:boolean;onClose:()=>void;accounts:Account[];categories:Category[];pending:LedgerOperation|null;onPending:(value:LedgerOperation|null)=>void;openAdvanced:boolean;openOriginal:(id:string)=>Promise<void>}) {
 const panel=useContext(PanelContext);
 const detail=useMoneyData<TableRow>(ACCOUNT_LEDGER+'/rows/'+encodeURIComponent(id));
 const [advanced,setAdvanced]=useState(openAdvanced),[error,setError]=useState('');
 const [dirty,setDirty]=useState(false);
 const cache=useMoneyCache(),coordinator=useMoneyRows();
 const row=detail.data;
 function close(){if(dirty&&!window.confirm('저장하지 않은 정정 입력을 닫으시겠습니까?'))return;panel.setDirty(false);onClose();}
 async function save(book:BookRow,patch:Partial<BookFields>,resetFields:string[]=[]){
  await coordinator.edit(book,patch,resetFields,'unified-detail');
  cache.mutate('transaction');
 }
 return createPortal(<PanelContext.Provider value={{...panel,drawer:true}}><div className="money-unified-drawer">
  <button className="money-drawer-backdrop" type="button" tabIndex={-1} aria-label="거래 상세 닫기" onClick={close}/>
  <MoneyPanel title="거래 상세" onClose={close} trackDirty={false}>
   <LoadState loading={detail.loading} error={detail.error||error} hideLastChecked/>
   {row&&<>
    <div className="money-unified-detail-summary"><LedgerDate row={row}/><strong>{ledgerTitle(row)}</strong><b>{rowAmount(row)}</b>
     <LedgerAccounts row={row} accounts={accounts}/>
    </div>
    {row.book&&!repayment&&<DetailMetadata row={row} book={row.book} save={save} categories={categories} onDetails={()=>setAdvanced(true)}/>}
    <details><summary>원본 거래와 수정 이력</summary>
     <p>원본 거래처 · {row.counterparty_text??'미확인'}</p><p>유효 제목 · {row.title??ledgerTitle(row)}</p>
     <p>연결된 원본 {row.sourceCount}건</p>
     <button type="button" onClick={()=>void openOriginal(id).catch(e=>setError(e instanceof Error?e.message:'원본 조회 실패'))}>원본·정정 이력 열기</button>
    </details>
    {!repayment&&<RegistrationAction id={row.id} version={row.version}/>}
    <details open={advanced} onToggle={e=>setAdvanced(e.currentTarget.open)}><summary>금융 상세 및 정정</summary>
      {advanced&&<div onChangeCapture={()=>{setDirty(true);panel.setDirty(true);}}>
       <AccountLedgerEditor id={id} accounts={accounts} categories={categories} pending={pending} onPending={onPending} onClose={close}/>
      </div>}
    </details>
   </>}
  </MoneyPanel>
 </div></PanelContext.Provider>,document.body);
}
function DetailMetadata({row,book,save,categories,onDetails}:{row:TableRow;book:BookRow;categories:Category[];onDetails:()=>void;save:(book:BookRow,patch:Partial<BookFields>,reset?:string[])=>Promise<void>}) {
 const latest=useMoneyRow(book);
 const category=useLedgerCategories(true);
 const entry=category.entries[row.id];
 return <div className="money-unified-detail-fields">
  <div><span>거래 제목</span><InlineText id={row.id} field="title" label="거래 제목"
   value={latest.overrides.title??''} emptyLabel={latest.title} onSave={v=>v?save(latest,{title:v}):save(latest,{},['title'])}/>
   <small>비워 두면 거래처와 계좌를 사용한 기본 제목을 표시합니다.</small></div>
  <div><span>메모</span><InlineText id={row.id} field="memo" label="거래 메모" value={latest.memo??''} emptyLabel="+ 메모" onSave={v=>save(latest,{memo:v})}/></div>
  {categoryEligible(row)&&<div><span>카테고리</span><LedgerCategory row={row} categories={categories} disabled={entry?.phase==='saving'||entry?.phase==='unknown'} save={category.save} retry={category.retry} entry={entry} onDetails={onDetails}/></div>}
 </div>;
}
function RowMemo({row,book}:{row:TableRow;book:BookRow}) {
 const latest=useMoneyRow(book),coordinator=useMoneyRows(),cache=useMoneyCache();
 return <InlineText id={row.id} field="memo" label={ledgerTitle(row)+' 메모'} value={latest.memo??''} emptyLabel="+ 메모" onSave={async value=>{
  await coordinator.edit(latest,{memo:value},[],'unified-inline');
  cache.mutate('transaction');
 }}/>;
}

export function UnifiedLedger(p:LedgerProps) {
 const {slice,provisional,repayment,accountIds}=p;
 const categories=useLedgerCategories(true),decisions=useFinancialDecisions(),cache=useMoneyCache(),coordinator=useMoneyRows();
 const incoming=useSearchParams(),deepLink=incoming.get('transactionId');
 const [search,setSearch]=useMoneyViewState('unified-search-false',()=>incoming.get('search')??'');
 const [direction,setDirection]=useMoneyViewState<Direction>('unified-direction',()=>{
  const type=incoming.get('type');
  return type==='INCOME'||type==='EXPENSE'||type==='TRANSFER'?type:'ALL';
 });
 const [categoryIds,setCategoryIds]=useMoneyViewState<string[]|null>('unified-categories',()=>incoming.get('categoryId')?[incoming.get('categoryId')!]:null);
 const [uncategorized,setUncategorized]=useMoneyViewState('unified-uncategorized',()=>false);
 const [onlyEstimates,setOnlyEstimates]=useMoneyViewState('unified-auto-estimates',()=>false);
 const [amountRange,setAmountRange]=useMoneyViewState('unified-amount-range',()=>({min:'',max:''}));
 const [filterOpen,setFilterOpen]=useState(false),[engineOpen,setEngineOpen]=useState(false),[history,setHistory]=useState(false);
 const [drawer,setDrawer]=useState<{id:string;advanced:boolean}|null>(null),[dismissed,setDismissed]=useState('');
 const [pending,setPending]=useMoneyViewState<Record<string,LedgerOperation|null>>('book-confirmed-detail-operations',()=>({}));
 const [error,setError]=useState('');
 const heading=useRef<HTMLElement>(null),previousScope=useRef(p.scroll),previousLink=useRef(incoming.toString());
 useEffect(()=>{
  if(p.scroll===previousScope.current)return;
  previousScope.current=p.scroll;
  heading.current?.focus({preventScroll:true});
  heading.current?.scrollIntoView?.({block:'start'});
 },[p.scroll]);
 useEffect(()=>{
  const url=incoming.toString();
  if(previousLink.current===url)return;
  previousLink.current=url;
  const account=incoming.get('accountId')??incoming.get('account');
  const ids=incoming.get('accountIds');
  if(ids!==null||account)p.onAccounts(ids!==null?ids.split(',').filter(Boolean):[account!]);
  if(incoming.has('search'))setSearch(incoming.get('search')??'');
  if(incoming.has('categoryId'))setCategoryIds([incoming.get('categoryId')!]);
  const type=incoming.get('type');
  if(type==='INCOME'||type==='EXPENSE'||type==='TRANSFER')setDirection(type);
 },[incoming,p,setSearch,setCategoryIds,setDirection]);
 const [page,setPage]=useState({key:'',offset:0});
 const scopeKey=slice?slice.kind+':'+slice.categoryId:'';
 const [sliceDirection,setSliceDirection]=useState<{key:string;value:Direction}>({key:'',value:'ALL'});
 const activeDirection=repayment?'ALL':slice?(sliceDirection.key===scopeKey?sliceDirection.value:'ALL'):direction;
 const query=new URLSearchParams({from:p.period.from,to:p.period.to,limit:String(pageSize)});
 const showEstimates=onlyEstimates&&!repayment&&!provisional;
 if(showEstimates)query.set('autoEstimated','true');
 if(!provisional)query.set('search',search);
 if(accountIds!==null)query.set('accountIds',[...accountIds].sort().join(',')||'none');
 if(repayment){
  query.set('type','LOAN_PAYMENT');
  query.set('bookkeepingScope','true');
  if(repayment.part)query.set('repaymentPart',repayment.part);
  else query.set('repaymentGroup',repayment.loanId??'unlinked');
 }else if(provisional){
  query.set('bucket',provisional.bucket);
  query.set('currency','KRW');
 }else{
  if(slice){
   query.set('bucket',slice.kind==='INCOME'?'I':slice.kind==='EXPENSE'?'E':slice.kind);
   query.set('category',slice.kind==='FAMILY_SUPPORT'?'direct:'+slice.categoryId:slice.categoryId);
   query.set('currency','KRW');
  }else{
   const ids=categoryIds?.filter(id=>id!=='uncategorized');
   if(uncategorized||categoryIds?.includes('uncategorized'))query.set('uncategorized','true');
   if(ids?.length&&!uncategorized)query.set('categoryIds',ids.join(','));
  }
  if(activeDirection!=='ALL')query.set('baseDirection',activeDirection);
  if(amountRange.min)query.set('minAmount',amountRange.min);
  if(amountRange.max)query.set('maxAmount',amountRange.max);
 }
 const pageKey=query.toString();
 const offset=page.key===pageKey?page.offset:0;
 const setOffset=(offset:number)=>setPage({key:pageKey,offset});
 query.set('offset',String(offset));
 const listPath=UNIFIED+(repayment?'':'/table')+'?'+query;
 const path=repayment&&accountIds===null?null:listPath;
 const result=useMoneyData<TablePage>(path);
 const summaryQuery=new URLSearchParams({from:p.period.from,to:p.period.to,currency:'KRW'});
 if(accountIds!==null)summaryQuery.set('accountIds',[...accountIds].sort().join(',')||'none');
 const summaryPath='/v4/summary?'+summaryQuery;
 type Comparison={actualIncome:number;totalExpense:number};
 const withEstimates=useMoneyData<Comparison>(showEstimates?summaryPath:null);
 const withoutEstimates=useMoneyData<Comparison>(showEstimates?summaryPath+'&excludeEstimated=true':null);
 useMoneyProcessing(repayment?null:processingPath(p.period.from,p.period.to),listPath);
 useEffect(()=>{
  if(!result.loading&&result.data&&offset>=result.data.total&&offset>0){
   const lastOffset=Math.max(0,Math.floor((result.data.total-1)/pageSize)*pageSize);
   const frame=requestAnimationFrame(()=>setPage({key:pageKey,offset:lastOffset}));
   return ()=>cancelAnimationFrame(frame);
  }
 },[offset,pageKey,result.data,result.loading]);
 const detail=drawer??(deepLink&&dismissed!==deepLink?{id:deepLink,advanced:false}:null);
 const rows=result.data?.items??[], total=result.data?.total;
 const activeLabel=repayment?.label??provisional?.label??slice?.label;
 function reset(){
  if(activeLabel)p.onClear();
  setDirection('ALL');setCategoryIds(null);setUncategorized(false);setOnlyEstimates(false);setAmountRange({min:'',max:''});setSearch('');setOffset(0);
 }
 async function openOriginal(id:string){
  const transaction=await api.get<Transaction>('/transactions/'+id);
  if(p.changeContext?.()===false)return;
  setDrawer(null);setDismissed(id);p.select({kind:'transaction',value:transaction});
 }
 function open(id:string,advanced=false){if(p.changeContext?.()!==false)setDrawer({id,advanced});}
 return <section className="money-unified-ledger" data-scope={repayment?'repayment':provisional?'provisional':slice?'slice':'all'} aria-label={repayment?'대출상환 거래':'통합 거래표'} tabIndex={-1} ref={heading}>
  <header className="money-unified-toolbar">
   <h2>통합 거래표 {total!=null&&<small>{total.toLocaleString('ko-KR')}건</small>}</h2>
   <div className="money-unified-actions">
    {!provisional&&<label className="money-unified-search"><Search size={16} aria-hidden="true"/><input type="search" aria-label={repayment?'대출상환 거래 검색':'거래 검색'} placeholder="거래 검색" value={search} onChange={e=>setSearch(e.target.value)}/></label>}
    <button type="button" aria-label="거래 필터" aria-expanded={filterOpen} onClick={()=>setFilterOpen(!filterOpen)}><SlidersHorizontal size={15} aria-hidden="true"/> 필터</button>
    {!repayment&&<button type="button" className="money-primary" onClick={()=>p.select({kind:'transaction',value:null})}><Plus size={16} aria-hidden="true"/> 거래 추가</button>}
    {!repayment&&<details className="money-unified-overflow"><summary aria-label="통합 거래표 더보기"><Ellipsis size={18}/></summary><div>
     <button type="button" onClick={()=>setHistory(!history)}>등록 취소 내역</button>
     <button type="button" onClick={()=>setEngineOpen(!engineOpen)}>금융유형 자동분류</button>
    </div></details>}
   </div>
  </header>
  {filterOpen&&<div className="money-unified-filters">
   <fieldset className="money-unified-account-filter"><legend>{repayment?'상환 조회 계좌':'기간 집계 및 거래표 계좌'}</legend>
    <GroupedAccountFilter accounts={p.accounts} value={accountIds} onChange={p.onAccounts}/></fieldset>
   {!repayment&&!provisional&&<div className="money-filter-rows">{!slice&&<CategoryFilters categories={p.categories} value={categoryIds} onChange={setCategoryIds}/>}
    <label><input type="checkbox" checked={onlyEstimates} onChange={e=>setOnlyEstimates(e.target.checked)}/>자동 추정만</label>
    <label>최소 금액<input type="number" min="0" value={amountRange.min} onChange={e=>setAmountRange({...amountRange,min:e.target.value})}/></label>
    <label>최대 금액<input type="number" min="0" value={amountRange.max} onChange={e=>setAmountRange({...amountRange,max:e.target.value})}/></label>
   </div>}
   <button type="button" onClick={reset}>필터 초기화</button>
  </div>}
  {engineOpen&&!repayment&&<MoneyFinancialEngine rows={rows}/>}
  {showEstimates&&withEstimates.data&&withoutEstimates.data&&<p role="status">
   추정 포함 소득 {moneyAmount(withEstimates.data.actualIncome,'KRW')} · 지출 {moneyAmount(withEstimates.data.totalExpense,'KRW')}
   {' / '}추정 제외 소득 {moneyAmount(withoutEstimates.data.actualIncome,'KRW')} · 지출 {moneyAmount(withoutEstimates.data.totalExpense,'KRW')}
  </p>}
  {history&&!repayment&&<CancellationHistory accounts={p.accounts} categories={p.categories}/>}
  {Object.entries(categories.entries).filter(([id,entry])=>entry.phase==='unknown'&&!rows.some(row=>row.id===id)).map(([id])=>
   <p key={id} role="status">카테고리 저장 결과 확인 필요 <button type="button" onClick={()=>void categories.retry(id)}>원래 요청 재확인</button></p>)}
  <LoadState loading={result.loading} error={result.error||error} hideLastChecked/>
  {result.error&&path&&<button type="button" onClick={()=>cache.expire(resourceKey(path))}>다시 조회</button>}
  <div className="money-unified-surface">
   {!repayment&&!provisional&&<div className="money-unified-tabs"><div role="group" aria-label={slice?'현재 구성 범위별 건수':'금융 유형별 거래'}>
    {directions.map(([key,label])=><button key={key} type="button" aria-pressed={key===activeDirection} onClick={()=>slice?setSliceDirection({key:scopeKey,value:key}):setDirection(key)}>{label}
     {result.data?.directionCounts&&<small>{result.data.directionCounts[key].toLocaleString('ko-KR')}</small>}</button>)}
   </div><label><input type="checkbox" role="switch" checked={slice?slice.categoryId==='uncategorized':uncategorized}
    disabled={!!slice} onChange={e=>setUncategorized(e.target.checked)}/>미분류만</label></div>}
   {(activeLabel||showEstimates)&&<div className="money-unified-chip" role="status">
    {activeLabel&&<button type="button" onClick={p.onClear} aria-label={activeLabel+' 구성 필터 해제'}>{slice?.kind==='INCOME'?'소득 · ':slice?.kind==='EXPENSE'?'일반 소비 · ':''}{activeLabel} ×</button>}
    {showEstimates&&<button type="button" onClick={()=>setOnlyEstimates(false)}>자동 추정 ×</button>}
    <button type="button" onClick={reset}>필터 초기화</button>
    <strong>{total==null?'—':total.toLocaleString('ko-KR')+'건'}{result.data?.filteredAmount!=null?' · '+moneyAmount(result.data.filteredAmount,result.data.currency):''}</strong>
   </div>}
   <table className="money-unified-table">
    <thead><tr>{headers.map(([key,label])=><th className={'money-unified-'+key} key={key} scope="col">{label}{key==='date'?' ↓':''}</th>)}</tr></thead>
    <tbody>{rows.map(row=>{
     const direction=baseDirection(row),Icon=direction==='INCOME'?ArrowDownLeft:direction==='EXPENSE'?ArrowUpRight:ArrowLeftRight;
     const decision=decisions.entries[row.id],category=categories.entries[row.id],type=ledgerDisplayType(row),title=ledgerTitle(row);
     const busy=!!pending[row.id]||decision?.phase==='saving'||decision?.phase==='unknown'||category?.phase==='saving'||category?.phase==='unknown';
     return <tr key={row.id} data-transaction-id={row.id} data-direction={direction}>
      <td className="money-unified-date"><LedgerDate row={row}/></td>
      <td className="money-unified-description"><div><span className="money-unified-row-icon"><Icon size={17} aria-hidden="true"/></span><div>
       <strong title={row.title??title}>{title}</strong>{row.book&&!repayment?<RowMemo row={row} book={row.book}/>:row.memo&&<small>{row.memo}</small>}
      </div></div></td>
      <td className="money-unified-account"><LedgerAccounts row={row} accounts={p.accounts}/></td>
      <td className="money-unified-type">
       {repayment?<span>대출 상환</span>:<FinancialTypePicker row={row} disabled={busy} onChoose={next=>void decisions.save(row,next)}/>}
       {!['INCOME','EXPENSE','TRANSFER','UNRESOLVED'].includes(type)&&!repayment&&<small>{ledgerTypes[type]}</small>}
       {row.meaning_state==='UNRESOLVED'&&!repayment&&<small>금융 의미 잠정</small>}
       {row.autoEstimated&&!repayment&&<small title={row.estimateReason==='OBSERVED_CASH_DIRECTION'?'확인된 입출금 방향으로 적용':'동일 거래처의 직접 분류 이력 또는 기존 기타 카테고리'}>자동 추정</small>}
       {row.cashPair&&!repayment&&<small>현금 이동 연결</small>}
       {decision&&!repayment&&<DecisionStatus row={row} entry={decision} retry={decisions.retry} undo={decisions.undo}/>}
       {type==='LOAN_PAYMENT'&&(row.principal==null||row.interest==null||row.fee==null)&&<small>상환 배분 미확정</small>}
      </td>
      <td className="money-unified-category">{!repayment&&categoryEligible(row)&&row.book?
       <LedgerCategory row={row} categories={p.categories} disabled={busy} compact entry={category} save={(fact,choice)=>void coordinator.flush([fact.id]).then(()=>categories.save(fact,choice)).catch(e=>setError(e instanceof Error?e.message:'저장 실패'))} retry={categories.retry} onDetails={()=>open(row.id,true)}/>
       :row.type==='REFUND'?<span>{p.categories.find(c=>c.id===(row.book?.originalCategoryId??row.contributionCategoryId))?.name??'—'}<small>원소비 분류</small></span>
       :direction==='TRANSFER'?<small>계좌 간 이동</small>:!repayment&&(row.meaning_state==='UNRESOLVED'||type==='LOAN_PAYMENT')?
        <button type="button" onClick={()=>open(row.id,true)}>{p.categories.find(c=>c.id===row.book?.categoryId)?.name??'분류 확인'}</button>:
        <span>{p.categories.find(c=>c.id===row.book?.categoryId)?.name??'—'}</span>}</td>
      <td className="money-unified-amount"><strong>{rowAmount(row)}</strong>
       {row.contributionAmount!=null&&row.contributionAmount!==row.amount&&<small>집계 {moneyAmount(row.contributionAmount,row.currency)}</small>}
       {repayment?.part&&repayment.part!=='UNALLOCATED'&&<small>{repayment.label} {moneyAmount(row[repayment.part==='PRINCIPAL'?'principal':repayment.part==='INTEREST'?'interest':'fee'],row.currency)}</small>}
      </td>
      <td className="money-unified-detail">{repayment&&row.type!=='LOAN_PAYMENT'?<a href={reviewLedgerHref(row.id)} aria-label={title+' 상환 배분 상세'}><ChevronRight size={17}/></a>:
       <button type="button" aria-label={title+' 거래 상세'} aria-expanded={detail?.id===row.id} onClick={()=>repayment?p.select({kind:'transaction',value:{id:row.id,type:'LOAN_PAYMENT'}}):open(row.id)}><ChevronRight size={17}/></button>}</td>
     </tr>;
    })}</tbody>
   </table>
   {!rows.length&&!result.loading&&<p className="money-empty">조건에 맞는 거래가 없습니다.</p>}
   {total!=null&&total>0&&<footer className="money-unified-pages"><span>{Math.min(offset+1,total)}–{Math.min(offset+pageSize,total)} / {total}건</span>
    <div><button type="button" disabled={!offset} onClick={()=>setOffset(offset-pageSize)}>이전</button>
     <span aria-current="page">{Math.floor(offset/pageSize)+1}</span><button type="button" disabled={offset+pageSize>=total||offset>=10000} onClick={()=>setOffset(offset+pageSize)}>다음</button></div>
   </footer>}
  </div>
  {detail&&<UnifiedDetail key={detail.id} id={detail.id} accounts={p.accounts} categories={p.categories} repayment={!!repayment}
   pending={pending[detail.id]??null} onPending={operation=>setPending(old=>({...old,[detail.id]:operation}))} openAdvanced={detail.advanced}
   openOriginal={openOriginal} onClose={()=>{setDrawer(null);if(deepLink)setDismissed(deepLink);}}/>}
 </section>;
}
