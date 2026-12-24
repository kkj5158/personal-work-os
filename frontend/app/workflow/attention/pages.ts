import {ApiError} from '@/lib/api/client';
import type { AttentionFeed } from '@/lib/api/attention';

// Publish the complete revision atomically. Never mix pages across owners or revisions.
export async function collectBoard(head:AttentionFeed, load:(cursor:string)=>Promise<AttentionFeed|null>, stale:()=>boolean) {
  const cursors = new Set<string>();
  const seen = new Set(head.items.map(i=>i.id));
  const items = [...head.items];
  let cursor = head.nextCursor;
  while (cursor) {
    if (stale()) return null;
    if (cursors.has(cursor)) throw new Error('Repeated board cursor');
    cursors.add(cursor);
    const page = await load(cursor);
    if (stale()) return null;
    if (!page || page.ownerScope !== head.ownerScope || page.queueRevision !== head.queueRevision) throw new Error('Board changed');
    for(const row of page.items){
      if(seen.has(row.id))throw new Error('Repeated board item');
      seen.add(row.id);
      items.push(row);
    }
    cursor=page.nextCursor;
  }
  return {...head, items, nextCursor:null};
}

// Retry a read once, from page one. A stale cursor cannot be replayed in isolation.
// Mutation requests are never passed through this path.
export async function readBoard<T>(load:(retry:boolean)=>Promise<T>,stale:()=>boolean) {
  try { return await load(false); }
  catch(error) {
    if (stale() || !(error instanceof ApiError) || ![409,503].includes(error.status)) throw error;
    await new Promise(resolve=>setTimeout(resolve,250));
    if(stale())throw error;
    return load(true);
  }
}


// Measure the normal interval from request start. Slow reads used to miss an
// entire interval after a timer tick collided with a paginated response.
export function boardPolling(
  refresh:()=>Promise<void>,
  visible:()=>boolean,
  now:()=>number=()=>performance.now(),
  schedule:(run:()=>void,ms:number)=>()=>void=(run,ms)=>{
    const handle=setTimeout(run,ms);
    return ()=>clearTimeout(handle);
  },
){
  let disposed=false,running=false,wakePending=false;
  let cancel:(()=>void)|undefined;
  async function poll(){
    if(disposed||!visible())return;
    if(running){wakePending=true;return;}
    running=true;
    const start=now();
    try{await refresh();}
    finally{
      running=false;
      const wake=wakePending;
      wakePending=false;
      if(!disposed&&visible()){
        const delay=wake?0:Math.max(250,2000-(now()-start));
        cancel=schedule(()=>{cancel=undefined;void poll();},delay);
      }
    }
  }
  function wake(){
    cancel?.();cancel=undefined;
    if(!visible()){wakePending=false;return;}
    void poll();
  }
  return {wake,stop(){disposed=true;cancel?.();cancel=undefined;}};
}

// No card contents travel over this channel. The authenticated board is still
// authoritative, including its normal stale-read and edit protections.
export function onBoardHint(self:Window,wake:()=>void,now=()=>performance.now()){
  let next=0;
  function receive(event:MessageEvent){
    if(event.source!==self||event.origin!==self.location.origin||
       event.data!=='orbit:work-queue:refresh:v1'||self.document.hidden)return;
    const time=now();
    if(time<next)return;
    next=time+1000;
    wake();
  }
  self.addEventListener('message',receive);
  return ()=>self.removeEventListener('message',receive);
}
