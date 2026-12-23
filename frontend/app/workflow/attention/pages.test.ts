import { test } from 'node:test';
import assert from 'node:assert/strict';
import {ApiError} from '@/lib/api/client';
import {collectBoard,readBoard} from './pages';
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