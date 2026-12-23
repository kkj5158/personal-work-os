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
