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
