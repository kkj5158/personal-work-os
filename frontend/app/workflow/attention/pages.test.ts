import { test } from 'node:test';
import assert from 'node:assert/strict';
import {ApiError} from '@/lib/api/client';
import {collectBoard,readBoard,boardPolling,onBoardHint,expandBoard} from './pages';
import type {AttentionFeed} from '@/lib/api/attention';

function page(start:number,size:number,nextCursor:string|null){
 return {ownerScope:'A',queueRevision:5,nextCursor,items:Array.from({length:size},(_,n)=>({id:String(start+n),projectLabel:start?'second':'first'}))} as AttentionFeed;
}
test('complete board preserves late results and discards superseded requests',async()=>{
 const first=page(0,100,'next'),last=page(100,10,null);
 const all=await collectBoard(first,async()=>last,()=>false);
 assert.equal(all?.items.length,110);
 assert.equal(all?.items[109].projectLabel,'second');
 let stale=false;
 assert.equal(await collectBoard(first,async()=>{stale=true;return last;},()=>stale),null);
 for(const bad of [{...last,ownerScope:'B'},{...last,queueRevision:6},first,page(100,1,'next')]){
  await assert.rejects(collectBoard(first,async()=>bad,()=>false));
 }
});

test('temporary contention retries only a fresh board read, never permission denial',async()=>{
 for(const status of [409,503,403]){
  let calls=0;
  const result=readBoard(async retry=>{calls++;if(!retry)throw new ApiError(status,'test');return 42;},()=>false);
  if(status===403){await assert.rejects(result);assert.equal(calls,1);}
  else {assert.equal(await result,42);assert.equal(calls,2);}
 }
});

test('a slow board read catches up without overlap, idle traffic or hidden reads',async()=>{
 let time=0,shown=true,calls=0,wait=-1;
 let finish!:()=>void,next!:()=>void;
 const polling=boardPolling(
  ()=>new Promise<void>(resolve=>{calls++;finish=resolve;}),
  ()=>shown,()=>time,
  (fn,ms)=>{next=()=>{wait=-1;fn();};wait=ms;return ()=>{wait=-1;};},
 );
 polling.wake();assert.equal(calls,1);
 time=2310;finish();await Promise.resolve();
 assert.equal(wait,250);
 time+=wait;next();assert.equal(calls,2);
 time+=300;finish();await Promise.resolve();assert.equal(wait,1700);
 shown=false;polling.wake();assert.equal(wait,-1);
 assert.equal(calls,2);shown=true;polling.wake();assert.equal(calls,3);
 polling.wake();polling.wake();assert.equal(calls,3);
 finish();await Promise.resolve();assert.equal(wait,0);
 next();assert.equal(calls,4);
 shown=false;polling.wake();finish();await Promise.resolve();assert.equal(wait,-1);
 shown=true;polling.wake();assert.equal(calls,5);
 polling.stop();finish();await Promise.resolve();assert.equal(wait,-1);
 polling.wake();assert.equal(calls,5);
});

test('only visible same-window receipt hints can wake the board and only once per second',()=>{
 const origin='https://dev.example',data='orbit:work-queue:refresh:v1';
 const target=Object.assign(new EventTarget(),{location:{origin},document:{hidden:false}});
 let t=0,count=0;
 const detach=onBoardHint(target as unknown as Window,()=>count++,()=>t);
 function emit(change:object={}){
   target.dispatchEvent(Object.assign(new Event('message'),{source:target,origin,data},change));
 }
 emit({origin:'https://other.example'});emit({source:{}});emit({data:{data}});
 target.document.hidden=true;emit();target.document.hidden=false;
 assert.equal(count,0);
 emit();t=999;emit();assert.equal(count,1);
 t=1000;emit();assert.equal(count,2);
 detach();t=5000;emit();assert.equal(count,2);
});

test('incremental board reuses the exact server base and applies deletion, inserts and edits atomically',async()=>{
 const base={etag:'old',feed:page(0,210,null)};
 const data={...page(210,1,null),queueRevision:6,totals:{ACTIVE:210,DEFERRED:0,COMPLETED:0}};
 data.items.push({...base.feed.items[5],projectLabel:'renamed'});
 const order=['210',...base.feed.items.slice(1).map(row=>row.id)].map((id,n)=>({id,stackOrder:210-n,laneOrder:n}));
 base.feed.items[6].stackOrder=204;base.feed.items[6].laneOrder=6;
 const delta={data,baseTag:'old',order};
 const board=expandBoard(delta,base);
 assert.deepEqual(board?.items.map(row=>row.id),order.map(row=>row.id));
 assert.equal(board?.items[5].projectLabel,'renamed');
 assert.equal(board?.items[6],base.feed.items[6]);
 assert.equal(board?.items[4].stackOrder,206);
 assert.equal(board?.items[4].laneOrder,4);
 assert.equal(base.feed.items[4].stackOrder,undefined);
 assert.equal(base.feed.items[5].projectLabel,'first');
 for(const broken of [{...delta,baseTag:'wrong'},{...delta,data:{...data,ownerScope:'B'}},
  {...delta,order:[order[0],order[0],...order.slice(2)]},{...delta,order:order.slice(1)},
  {...delta,order:[...order.slice(0,-1),{...order[0],id:'missing'}]},{...delta,data:{...data,queueRevision:3}},
  {...delta,data:{...data,nextCursor:'mixed'}},{...delta,data:{...data,items:[...data.items,...data.items]}}]){
  assert.throws(()=>expandBoard(broken,base),ApiError);
 }
 assert.throws(()=>expandBoard(delta),ApiError);
 assert.equal(expandBoard({data:null},base),null);
 assert.equal(await readBoard(async retry=>retry?expandBoard({data}):expandBoard(delta),()=>false),data);
});
