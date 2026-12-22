import {test} from 'node:test';
import assert from 'node:assert/strict';
import * as nodeModule from 'node:module';
import React,{act} from 'react';
import {JSDOM} from 'jsdom';
import {SearchParamsContext} from 'next/dist/shared/lib/hooks-client-context.shared-runtime';
import {moneyApi as api,type Account} from '@/lib/money/model';
import {MoneyDataProvider} from './MoneyDataProvider';
import type {Props} from './MoneyWebViews';
const {registerHooks}=nodeModule as unknown as {registerHooks:(hooks:{load:(url:string,context:unknown,next:(url:string,context:unknown)=>unknown)=>unknown})=>unknown};
registerHooks({load(url,context,next){if(url.endsWith('.css'))return {format:'module',source:'export {};',shortCircuit:true};return next(url,context);}});
const accounts=['source','installment'].map(id=>({id,displayName:id,archived:false,version:0,provider:'CASH',role:'CASH'}) as Account);
const incomeCategories=[{id:'earned',name:'근로소득',kind:'INCOME',parentId:null},{id:'salary',name:'급여',kind:'INCOME',parentId:'earned'}] as Props['categories'];
const props={accounts,categories:incomeCategories,ready:true,period:{preset:'month',from:'2026-11-01',to:'2026-11-30'},select:()=>{},navigate:()=>{}} as Props;
test('five V4 axes preserve tracked scope and drill into the loan and savings ledgers',async()=>{
 const dom=new JSDOM('<div id="root"></div>',{url:'https://test.example/money/bookkeeping'});
 Object.assign(globalThis,{React,self:dom.window,window:dom.window,document:dom.window.document,HTMLElement:dom.window.HTMLElement,HTMLInputElement:dom.window.HTMLInputElement,Element:dom.window.Element,Node:dom.window.Node,IS_REACT_ACT_ENVIRONMENT:true});
 Object.assign(dom.window.HTMLDialogElement.prototype,{showModal(this:HTMLDialogElement){this.open=true;}});
 Object.assign(dom.window.HTMLElement.prototype,{attachEvent(){},detachEvent(){}});
 Object.assign(globalThis,{ResizeObserver:class {observe(){} unobserve(){} disconnect(){}},requestAnimationFrame:(fn:()=>void)=>setTimeout(fn,0),cancelAnimationFrame:clearTimeout});
 const {Bookkeeping}=await import('./MoneyBookkeeping'),{createRoot}=await import('react-dom/client'),root=createRoot(document.getElementById('root')!);
 const get=api.get,post=api.post,put=api.put,paths:string[]=[];let writes=0,selected='';
 let tracking={version:1,expense:['source'],income:['installment']};
 let finishTracking!:()=>void,failDecember!:()=>void;
 const decemberRead=new Promise<void>(resolve=>{failDecember=resolve;});
 const trackingRead=new Promise<void>(resolve=>{finishTracking=resolve;});
 const allocated={id:'loan-row',type:'LOAN_PAYMENT',meaning_state:'CONFIRMED',amount:100000,principal:80000,interest:19000,fee:1000,currency:'KRW',occurred_at:'2026-11-09T00:00:00Z',title:'합성 분할 상환',from_account_id:'source',to_account_id:null,loan_id:'loan-a',sourceCount:2};
 const pending={...allocated,id:'pending-row',amount:40000,principal:null,interest:null,fee:null,title:'합성 미배분 상환'};
 const unlinked={...pending,type:'EXPENSE',meaning_state:'UNRESOLVED',declaredFinancialType:'LOAN_PAYMENT',relationStatus:'PENDING',id:'unlinked-row',amount:2000,loan_id:null,title:'합성 미연결 상환'};
 const rows=Array.from({length:51},(_,i)=>({id:'payment-'+i,amount:100,currency:'KRW',occurredAt:'2026-11-01T00:00:00Z',fromAccountId:'source',toAccountId:'installment',title:'counted-'+i,fromName:'ordinary',toName:'installment'}));
 api.get=async<T,>(path:string)=>{paths.push(path);const q=new URL(path,'https://test.example').searchParams;
  if(path==='/tracking'){await trackingRead;return tracking as T;}
  if(path.startsWith('/v4/statistical-balances?')){
   const member={accountId:"installment",displayName:"합성 저축 계좌",balance:5100,status:"OWNER_CHECKED",known:true,color:"#467",observedAt:"2026-11-30T14:59:59Z"};
   if(q.get('from')==='2027-01-01'){
    const common={...member,status:"LEDGER_ESTIMATE",confidence:"ESTIMATED",known:false,displayable:true,
     basisAt:"2027-01-20T03:00:00Z",bankObservedAt:"2027-01-24T04:00:00Z",source:"OWNER_CHECKPOINT"};
    const zero={...common,accountId:"zero",displayName:"합성 0원 계좌",displayBalance:"0",balance:0};
    const negative={...common,accountId:"negative",displayName:"합성 음수 계좌",displayBalance:"-0.25",balance:-0.25};
    const positive={...common,accountId:"positive",displayName:"양수 계좌",displayBalance:"1",balance:1};
    const estimated={...common,displayBalance:"9007199254740993.42",balance:9007199254740994};
    const unknown={...common,accountId:"unknown",displayName:"합성 미확인 계좌",confidence:"UNKNOWN",status:"UNKNOWN",
     reason:"LEDGER_COVERAGE_UNPROVEN",displayable:false,balance:null,displayBalance:null};
    return {asOfCutoff:"2027-01-31T14:59:59Z",unresolved:[],savings:{confidence:"ESTIMATED",total:null,
     displayTotal:"9007199254740993.42",knownCount:0,unknownCount:0,estimatedCount:2,memberCount:2,members:[estimated,zero]},
     installment:{confidence:"UNKNOWN",total:null,displayTotal:null,displaySubtotal:"0.75",partial:true,estimatedSubtotal:"0.75",
      knownCount:0,unknownCount:1,estimatedCount:2,memberCount:3,members:[negative,positive,unknown]}} as T;
   }
   return {asOfCutoff:"2026-11-30T14:59:59Z",savings:{total:5100,knownCount:1,memberCount:1,members:[member]},installment:{total:null,knownCount:0,memberCount:0,members:[]},unresolved:[]} as T;
  }
  if(path.startsWith('/transactions?')){
   const matches=q.get('search')?rows.filter(r=>r.title.includes(q.get('search')!)):rows;const offset=Number(q.get('offset'));
   return {items:matches.slice(offset,offset+50),total:matches.length} as T;
  }
  if(path.startsWith('/bookkeeping/unified/loan-repayments?')){
   if(q.get('from')==='2026-12-01'){await decemberRead;throw Error('상환 API 테스트 실패');}
   if(q.get('from')==='2027-01-01'||q.get('accountIds')!=='source')return {loanRepayment:'0',loanRepaymentBreakdown:{byLoan:[],byPart:{principal:'0',interest:'0',fee:'0'}},unallocatedAmount:'0',unallocatedCount:0} as T;
   return {loanRepayment:'142000',loanRepaymentBreakdown:{byLoan:[{loanId:'loan-a',label:'합성 대출 A',amount:'140000'},{loanId:null,label:'미연결 대출상환',amount:'2000'}],byPart:{principal:'80000',interest:'19000',fee:'1000',unallocated:'42000'}},unallocatedAmount:'42000',unallocatedCount:2} as T;
  }
  if(path.startsWith('/bookkeeping/unified/table?')&&q.get('bucket')==='PROVISIONAL_OUT'){
   const cash={...allocated,type:'EXPENSE',id:'awaiting-cash',amount:17,title:'합성 대기 출금',
    meaning_state:'UNRESOLVED',provisionalDirection:'EXPENSE',loan_id:null};
   return {items:[cash],total:2,filteredAmount:17,currency:'KRW'} as T;
  }
  if(path.startsWith('/bookkeeping/unified?')){
   let items:(typeof allocated|typeof pending|typeof unlinked)[]=q.has('repaymentGroup')?(q.get('repaymentGroup')==='unlinked'?[unlinked]:[allocated,pending]):q.get('repaymentPart')==='UNALLOCATED'?[pending,unlinked]:[allocated];
   if(q.get('accountIds')!=='source')items=[];
   const search=q.get('search')??'';
   items=items.filter(row=>row.title.includes(search));
   return {total:items.length,items} as T;
  }
  if(path.startsWith('/v4/summary?')){
   const zero=q.get('from')==='2027-01-01'||q.get('accountIds')!=='source';
   if(q.get('from')==='2026-12-01'){await decemberRead;throw Error('월간 합계 테스트 실패');}
   if(q.get('from')==='2027-01-01')return {actualIncome:0,consumption:-50000,totalExpense:-50000,loanRepayment:0,composition:[{bucket:'E',categoryId:null,amount:-50000,count:2}]} as T;
   return {actualIncome:100,consumption:100,provisionalIncome:11,provisionalExpense:17,totalExpense:zero?100:142100,loanRepayment:zero?0:142000,savingsIn:5100,savingsOut:900,savingsMovement:6000,savingsNet:4200,composition:[{bucket:"I",categoryId:null,amount:40,count:1},{bucket:"I",categoryId:"salary",amount:60,count:1},{bucket:"PROVISIONAL_IN",categoryId:null,amount:11,count:1},{bucket:"PROVISIONAL_OUT",categoryId:null,amount:17,count:2}]} as T;
  }
  if(path.startsWith('/v4/contributions?')){const matching=q.get('search')?rows.filter(r=>r.title.includes(q.get('search')!)):rows,offset=Number(q.get('offset'));return {items:matching.slice(offset,offset+50),total:matching.length,filteredAmount:matching.length*100,totals:{amount:5100,count:51,analyticsUnavailable:false,unknownHistoryCount:0,currencies:['KRW'],composition:[{accountId:'installment',label:'purpose installment',amount:5100,count:51}]}} as T;}
  if(path.includes('category-groups')||path==='/loans')return [] as T;
  if(path.startsWith('/transactions/'))return {id:path.split('/').at(-1)} as T;
  if(path.startsWith('/bookkeeping?'))return {items:[],total:0,summary:{total:100,count:0},composition:[],trend:[]} as T;
  if(path.includes('/selections/'))return {ids:[]} as T;
  return {items:[],count:0,expense:[],income:[],recommendations:[],saves:[]} as T;
 };
 api.put=async<T,>(path:string,body:unknown)=>{
  assert.equal(path,'/tracking');
  const draft=body as typeof tracking&{expectedVersion:number};
  assert.equal(draft.expectedVersion,tracking.version);
  tracking={version:tracking.version+1,expense:draft.expense,income:draft.income};
  return tracking as T;
 };
 api.post=async()=>{writes++;throw Error('Unexpected financial write');};
 const tick=()=>act(async()=>{await new Promise(r=>setTimeout(r,12));});
 try {
  const render=(period=props.period,accountId='source')=>root.render(<SearchParamsContext value={new URLSearchParams({accountId})}><MoneyDataProvider><Bookkeeping {...props} period={period} select={selection=>{if(selection.kind==='transaction')selected=selection.value?.id??'new-transaction';}}/></MoneyDataProvider></SearchParamsContext>);
  await act(()=>render());await tick();
  assert.ok(paths.includes('/tracking'));
  assert.ok(!paths.some(p=>p.includes('/loan-repayments?')));
  assert.equal(document.querySelector('.money-month-loan strong')!.textContent,'—');
  await act(()=>finishTracking());await tick();
  assert.deepEqual([...document.querySelectorAll('.money-month-kpi h3')].map(n=>n.textContent),['실제 소득','전체 지출','대출상환','저축 잔액','적금 잔액']);
  assert.deepEqual([...document.querySelectorAll('.money-month-donut h3')].map(n=>n.textContent),['소득 구성','일반 소비 구성','대출상환 구성','저축 구성','적금 구성']);
  assert.deepEqual([...document.querySelectorAll('.money-month-kpi strong')].map(n=>n.textContent),['100원','142,100원','142,000원','5,100원','확인 필요']);
  assert.match(document.querySelector('.money-month-cards')!.textContent!,/확인 대기 입금 1건 · 11원/);
  assert.match(document.querySelector('.money-month-cards')!.textContent!,/확인 대기 출금 2건 · 17원/);
  await act(()=>document.querySelector<HTMLButtonElement>('[data-tone="expense"] .money-month-pending')!.click());await tick();
  const pendingPath=paths.findLast(p=>p.includes('bucket=PROVISIONAL_OUT'))!;
  const pendingQuery=new URL(pendingPath,'https://test.example').searchParams;
  assert.deepEqual([...pendingQuery.entries()],[
   ['accountIds','source'],['bucket','PROVISIONAL_OUT'],['currency','KRW'],['from','2026-11-01'],
   ['limit','10'],['offset','0'],['to','2026-11-30'],
  ]);
  assert.match(document.querySelector('.money-unified-chip')!.textContent!,/2건 · 17원/);
  assert.equal(document.querySelector('[data-scope="provisional"] [role="switch"]'),null);
  await act(()=>document.querySelector<HTMLButtonElement>('.money-unified-chip button')!.click());await tick();
  assert.ok(document.querySelector('[data-scope="all"]'));
  assert.ok(paths.some(p=>p.startsWith('/v4/summary?')&&p.includes('accountIds=source')));
  assert.ok(paths.some(p=>p.includes('/loan-repayments?')&&p.includes('accountIds=source')));
  const incomeLegend=(label:string)=>[...document.querySelectorAll<HTMLButtonElement>('[data-tone="income"] .money-month-legend button')].find(button=>button.textContent?.startsWith(label))!;
  await act(()=>incomeLegend("미분류").click());await tick();
  assert.ok(incomeLegend("근로소득"),"미분류 선택 이후 소득 구성의 다른 분류를 선택할 수 있습니다.");
  await act(()=>incomeLegend("근로소득").click());await tick();
  assert.ok(incomeLegend("급여"),"실제 하위 분류가 있는 그룹만 탐색합니다.");
  await act(()=>incomeLegend("급여").click());await tick();
  await act(()=>document.querySelector<HTMLButtonElement>('.money-unified-chip button')!.click());await tick();
  assert.ok(incomeLegend("미분류"),"구성 필터 해제 시 최상위 범례로 돌아갑니다.");
  const loan=[...document.querySelectorAll('.money-month-donut')].find(n=>n.querySelector('h3')?.textContent==='대출상환 구성')!;
  assert.equal(loan.querySelector('.money-month-center strong')?.textContent,'142,000원');
  assert.equal(loan.querySelector('[aria-label="대출상환 보기"] button')?.getAttribute('aria-pressed'),'true');
  const segment=loan.querySelector('circle[role="button"]')!;
  await act(()=>{segment.dispatchEvent(new dom.window.KeyboardEvent('keydown',{key:'Enter',bubbles:true}));});await tick();
  assert.ok(paths.some(p=>p.includes('repaymentGroup=loan-a')&&p.includes('accountIds=source')));
  const loanTable=document.querySelector('[aria-label="대출상환 거래"]')!;
  assert.equal(document.activeElement,loanTable);
  assert.deepEqual([...loanTable.querySelectorAll('tbody tr')].map(n=>n.getAttribute('data-transaction-id')),['loan-row','pending-row']);
  assert.match(loanTable.querySelector('tbody')!.textContent!,/합성 미배분 상환.*배분 미확정/);
  await act(()=>loanTable.querySelector<HTMLButtonElement>('[aria-label="거래 필터"]')!.click());
  assert.match(loanTable.querySelector('.money-grouped-filter')!.textContent!,/source/);
  await act(()=>loanTable.querySelector<HTMLButtonElement>('tbody button')!.click());assert.equal(selected,'loan-row');
  await act(()=>[...loan.querySelectorAll<HTMLButtonElement>('header button')].find(b=>b.textContent==='원금·이자')!.click());await tick();
  assert.equal(document.querySelector('[aria-label="대출상환 거래"]'),null);
  const parts=[...loan.querySelectorAll<HTMLButtonElement>('.money-month-legend button')];
  assert.deepEqual(parts.map(n=>n.textContent),['원금80,000원','이자19,000원','수수료1,000원','배분 미확정42,000원']);
  await act(()=>parts[2].click());await tick();
  assert.ok(paths.some(p=>p.includes('repaymentPart=FEE')&&p.includes('type=LOAN_PAYMENT')));
  await act(()=>parts[3].click());await tick();
  const pendingTable=document.querySelector('[aria-label="대출상환 거래"]')!;
  const pendingRows=()=>[...pendingTable.querySelectorAll('tbody tr')].map(n=>n.getAttribute('data-transaction-id'));
  assert.deepEqual(pendingRows(),['pending-row','unlinked-row']);
  assert.match(document.querySelector('.money-month-summary')!.textContent!,/배분 미확정 2건 · 42,000원/);
  assert.equal(pendingTable.querySelector('[data-transaction-id="unlinked-row"] a')?.getAttribute('href'),'/money/bookkeeping?transactionId=unlinked-row');
  const search=pendingTable.querySelector<HTMLInputElement>('input[aria-label="대출상환 거래 검색"]')!;
  await act(()=>{Object.getOwnPropertyDescriptor(dom.window.HTMLInputElement.prototype,'value')!.set!.call(search,'미연결');search.dispatchEvent(new dom.window.Event('input',{bubbles:true}));});await tick();
  assert.deepEqual(pendingRows(),['unlinked-row']);
  await act(()=>[...pendingTable.querySelectorAll<HTMLButtonElement>('.money-grouped-filter header button')].find(b=>b.textContent==='전체 해제')!.click());await tick();
  assert.equal(document.querySelector('.money-month-loan strong')!.textContent,'142,000원');
  assert.equal(loan.querySelector('.money-month-center strong')?.textContent,'0원');
  assert.deepEqual(pendingRows(),[]);
  for(const path of paths.filter(p=>p.includes('/loan-repayments?')||p.includes('repaymentPart=')||p.includes('repaymentGroup='))){
   const params=new URL(path,'https://test.example').searchParams;
   assert.equal(params.get('bookkeepingScope'),'true');
   assert.ok(['source','none'].includes(params.get('accountIds')??''));
   assert.deepEqual([params.get('from'),params.get('to')],['2026-11-01','2026-11-30']);
  }
  assert.ok(paths.some(p=>p.includes('repaymentPart=UNALLOCATED')&&p.includes('accountIds=none')&&p.includes('offset=0')));
  const donut=[...document.querySelectorAll('.money-month-donut')].find(n=>n.querySelector('h3')?.textContent==='저축 구성')!;
  assert.equal(donut.querySelector('.money-month-center strong')?.textContent,'5,100원');
  await act(()=>donut.querySelector<HTMLButtonElement>('.money-month-legend button')!.click());await tick();
  assert.ok(document.querySelector('[aria-label="합성 저축 계좌 거래"]'));
  assert.equal(document.querySelectorAll('[aria-label="합성 저축 계좌 거래"] tbody tr').length,50);
  assert.ok(paths.some(p=>p.startsWith('/transactions?')&&p.includes('accountId=installment')));assert.ok(!paths.some(p=>p.startsWith('/bookkeeping/savings')));
  await act(()=>[...document.querySelectorAll<HTMLButtonElement>('[aria-label="합성 저축 계좌 거래"] button')].find(b=>b.textContent==='다음')!.click());await tick();
  assert.equal(document.querySelectorAll('[aria-label="합성 저축 계좌 거래"] tbody tr').length,1);assert.match(document.querySelector('tbody')!.textContent!,/counted-50/);
  await act(()=>[...document.querySelectorAll<HTMLButtonElement>('tbody button')].find(b=>b.textContent==='counted-50')!.click());await tick();assert.equal(selected,'payment-50');
  const input=document.querySelector<HTMLInputElement>('[aria-label="기간 거래 검색"]')!;
  await act(()=>{Object.getOwnPropertyDescriptor(dom.window.HTMLInputElement.prototype,'value')!.set!.call(input,'counted-1');input.dispatchEvent(new dom.window.Event('input',{bubbles:true}));});await tick();
  assert.equal(document.querySelectorAll('[aria-label="합성 저축 계좌 거래"] tbody tr').length,11);
  assert.ok(paths.some(p=>p.includes('search=counted-1')&&p.includes('offset=0')));
  await act(()=>document.querySelector<HTMLButtonElement>('.money-stock-clear')!.click());await tick();assert.equal(document.querySelector('[aria-label="합성 저축 계좌 거래"]'),null);
  await act(()=>render({...props.period,from:'2026-12-01',to:'2026-12-31'}));
  assert.match(document.querySelector('.money-month-summary')!.textContent!,/불러오는 중/);
  await act(()=>failDecember());await tick();
  assert.match(document.querySelector('.money-month-summary')!.textContent!,/대출상환 조회 실패/);
  assert.equal(document.querySelector('.money-month-loan strong')!.textContent,'—');
  await act(()=>render({...props.period,from:'2027-01-01',to:'2027-01-31'}));await tick();
  assert.equal(document.querySelector('.money-month-loan strong')!.textContent,'0원');
  assert.match(document.querySelector('.money-month-summary')!.textContent!,/확정된 대출상환이 없습니다/);
  const savings=[...document.querySelectorAll('.money-month-donut')].find(chart=>chart.querySelector('h3')?.textContent==='저축 구성')!;
  const installment=[...document.querySelectorAll('.money-month-donut')].find(chart=>chart.querySelector('h3')?.textContent==='적금 구성')!;
  assert.equal(savings.querySelector('.money-month-center strong')?.textContent,'9,007,199,254,740,993.42원');
  assert.match(savings.textContent!,/장부 기준 추정/);
  assert.equal(savings.querySelectorAll('circle[role="button"]').length,1);
  assert.equal(savings.querySelectorAll('.money-month-legend button').length,2);
  const zero=[...savings.querySelectorAll<HTMLButtonElement>('.money-month-legend button')].find(button=>button.textContent?.includes('합성 0원 계좌'))!;
  assert.match(zero.textContent!,/0원 · 추정/);
  await act(()=>zero.click());await tick();
  const stockTable=document.querySelector('[aria-label="합성 0원 계좌 거래"]')!;
  assert.match(stockTable.textContent!,/0원.*장부 기준 추정.*수동 기준점.*최근 은행 관측/);
  assert.equal(installment.querySelector('.money-month-center strong')?.textContent,'0.75원');
  assert.match(installment.textContent!,/부분 합계/);
  assert.match(installment.textContent!,/합성 미확인 계좌/);
  assert.match(installment.textContent!,/기준점 이후 장부 범위 미입증/);
  assert.equal(installment.querySelectorAll('circle[role="button"]').length,1);
  assert.match(installment.querySelector('circle[role="button"]')!.getAttribute('aria-label')!,/양수 계좌 1원/);
  assert.match(installment.textContent!,/-0.25원 · 추정/);
  const netChart=[...document.querySelectorAll('.money-month-donut')].find(chart=>chart.querySelector('h3')?.textContent==='일반 소비 구성')!;
  assert.equal(netChart.querySelector('.money-month-center strong')?.textContent,'-50,000원');
  assert.equal(netChart.querySelector('.money-month-legend strong')?.textContent,'-50,000원');
  assert.equal(netChart.querySelectorAll('svg circle[role="button"]').length,0);
  assert.match(netChart.textContent!,/음수 항목/);
  await act(()=>render());await tick();
  await act(()=>render(props.period,'installment'));await tick();
  assert.equal(document.querySelector('.money-month-loan strong')!.textContent,'0원','An income-only temporary account cannot widen expense tracking');
  assert.ok(paths.some(p=>p.includes('/loan-repayments?')&&(p.includes('accountIds=none')||p.includes('accountIds=installment'))));
  await act(()=>render());await tick();
  assert.equal(document.querySelector('.money-month-loan strong')!.textContent,'142,000원');
  const beforeSave=paths.length;
  await act(()=>document.querySelector<HTMLButtonElement>('.money-book-tracking')!.click());
  const dialog=document.querySelector('dialog[aria-label="가계부 추적 계좌 설정"]')!;
  await act(()=>dialog.querySelector<HTMLInputElement>('section input')!.click());
  await act(()=>dialog.querySelector<HTMLButtonElement>('button.money-primary')!.click());await tick();
  assert.deepEqual(tracking.expense,[]);
  assert.deepEqual(tracking.income,['installment']);
  assert.equal(document.querySelector('.money-month-loan strong')!.textContent,'142,000원');
  const afterSave=paths.slice(beforeSave);
  assert.ok(afterSave.includes('/tracking'));
  assert.ok(afterSave.some(p=>p.includes('/loan-repayments?')&&p.includes('accountIds=source')));
  assert.ok(afterSave.some(p=>p.startsWith('/v4/summary?')));
  const buttonWithText=(text:string)=>[...document.querySelectorAll<HTMLButtonElement>('button')].find(button=>button.textContent===text)!;
  await act(()=>buttonWithText(' 거래 추가').click());assert.equal(selected,'new-transaction');
  selected='';
  assert.ok(paths.some(path=>path.startsWith('/bookkeeping/unified/table?')));
  assert.ok(document.querySelector('[aria-label="통합 거래표"]'));
  await act(()=>buttonWithText(' 거래 추가').click());assert.equal(selected,'new-transaction');
  assert.equal(writes,0);
 }finally{await act(()=>root.unmount());api.get=get;api.post=post;api.put=put;dom.window.close();}
});

test('the monthly category slice uses the full ledger row and keeps the monthly totals',async()=>{
 const dom=new JSDOM('<div id="root"></div>',{url:'https://test.example/money/bookkeeping'});
 Object.assign(globalThis,{React,self:dom.window,window:dom.window,document:dom.window.document,HTMLElement:dom.window.HTMLElement,HTMLInputElement:dom.window.HTMLInputElement,Element:dom.window.Element,Node:dom.window.Node,IS_REACT_ACT_ENVIRONMENT:true});
 Object.assign(dom.window.HTMLElement.prototype,{attachEvent(){},detachEvent(){}});
 Object.assign(globalThis,{ResizeObserver:class {observe(){} unobserve(){} disconnect(){}},requestAnimationFrame:(fn:()=>void)=>setTimeout(fn,0),cancelAnimationFrame:clearTimeout});
 const {Bookkeeping}=await import('./MoneyBookkeeping'),{createRoot}=await import('react-dom/client'),root=createRoot(document.getElementById('root')!);
 const get=api.get,post=api.post,put=api.put;
 const book={id:'synthetic-income',type:'INCOME',financialType:'INCOME',interpretationStatus:'CONFIRMED',title:'합성 급여 → installment',
  categoryId:null,classificationVersion:0,transactionVersion:1,version:0,projectionVersion:0,amount:100,overrides:{},ruleDefaults:{},sources:[],source:{}};
 const row={id:book.id,book,title:book.title,type:'INCOME',display_type:'INCOME',meaning_state:'CONFIRMED',
  meaningApplied:true,categoryEligible:true,direction:'IN',from_account_id:null,to_account_id:'installment',
  amount:100,currency:'KRW',occurred_at:'2026-11-16T09:15:00Z',counterparty_text:'합성 급여',sourceCount:1};
 const paths:string[]=[];
 api.get=async<T,>(path:string)=>{
  paths.push(path);
  if(path==='/tracking')return {version:1,expense:[],income:['installment']} as T;
  if(path.startsWith('/v4/statistical-balances?'))return {unresolved:[],asOfCutoff:'2026-11-30T14:59:59Z'} as T;
  if(path.startsWith('/v4/summary?'))return {actualIncome:100,provisionalIncome:11,consumption:0,totalExpense:0,
    composition:[{bucket:'I',categoryId:null,amount:100,count:1}]} as T;
  if(path.startsWith('/v4/income-composition?'))return {actualIncome:100,chartIncome:100,composition:[]} as T;
  if(path==='/v4/composition-preference')return {includeFamilySupport:false,version:1} as T;
  if(path.startsWith('/bookkeeping/unified/loan-repayments?'))return {loanRepayment:'0',loanRepaymentBreakdown:{byLoan:[],byPart:{}},unallocatedCount:0} as T;
  if(path.startsWith('/bookkeeping/unified/table?')&&!path.includes('bucket='))return {items:[row],total:1} as T;
  if(path.startsWith('/bookkeeping/unified/table?')&&path.includes('bucket='))return {items:[{...row,contributionAmount:100}],total:1,filteredAmount:100} as T;
  if(path.endsWith('/current/'+row.id))return {stamp:'synthetic',book} as T;
  if(path.startsWith('/bookkeeping?'))return {items:[],total:0,summary:{total:0,count:0},composition:[],trend:[]} as T;
  if(path.includes('category-groups')||path==='/loans')return [] as T;
  return {items:[],recommendations:[],saves:[]} as T;
 };
 const writes:string[]=[];
 api.post=api.put=async path=>{writes.push(path);throw Error('Cancel and filter changes must not write');};
 const settle=()=>act(async()=>{await new Promise(resolve=>setTimeout(resolve,20));});
 const button=(selector:string)=>{const element=document.querySelector<HTMLButtonElement>(selector);assert.ok(element,selector);return element;};
 try{
  await act(()=>root.render(<SearchParamsContext value={new URLSearchParams()}><MoneyDataProvider><Bookkeeping {...props}/></MoneyDataProvider></SearchParamsContext>));
  await settle();
  const before=document.querySelector('.money-unified-table tbody tr')?.textContent;
  const kpis=document.querySelector('.money-month-kpi')?.textContent;
  assert.match(before??'',/합성 급여/);
  await act(()=>button('.money-month-donut .money-month-legend button').click());
  await settle();
  const slice=paths.find(value=>value.startsWith('/bookkeeping/unified/table?')&&value.includes('bucket='));
  assert.ok(slice);
  const params=new URL(slice,dom.window.location.href).searchParams;
  assert.deepEqual([params.get('bucket'),params.get('category')],['I','uncategorized']);
  const filtered=document.querySelector('.money-unified-ledger[data-scope="slice"] tbody tr');
  assert.equal(filtered?.getAttribute('data-transaction-id'),row.id);
  assert.equal(filtered?.textContent,before);
  assert.equal(filtered?.getAttribute('data-direction'),'INCOME');
  assert.doesNotMatch(filtered?.textContent??'',/null →|2026-11-16T/);
  await act(()=>button('button[aria-label$="생활 카테고리"]').click());
  await settle();
  assert.ok(document.querySelector('.money-tree-popover'));
  await act(()=>button('.money-tree-popover button[aria-label="분류 지정 닫기"]').click());
  assert.equal(document.querySelector('.money-tree-popover'),null);
  await act(()=>button('.money-unified-chip button').click());
  assert.ok(document.querySelector('.money-unified-ledger[data-scope="all"]'));
  assert.equal(document.querySelector('.money-month-kpi')?.textContent,kpis);
  assert.deepEqual(writes,[]);
 }finally{await act(()=>root.unmount());api.get=get;api.post=post;api.put=put;dom.window.close();}
});
