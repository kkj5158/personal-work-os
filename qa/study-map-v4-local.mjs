import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';

const root = 'http://127.0.0.1:3876/api/study';
const owner = 'ea1ea3b6-4a97-4828-b5cc-27edccdd8d25';
const foreign = 'c161a35b-513e-4e03-ab9f-512447166116';
const label = '격리 QA ' + randomUUID().slice(0, 8);
const keys = () => ({ operationKey: randomUUID() });
const id = () => randomUUID();
async function call(path, body, status = 200) {
  const response = await fetch(root + path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: { 'content-type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const value = await response.json();
  assert.equal(response.status, status, path + ' ' + JSON.stringify(value));
  return value;
}
const map = () => call('/map');
const command = (action, data, status) => call('/map/commands/' + action, { ...keys(), ...data }, status);
const save = (id, title, expectedVersion = 0, parentId = null, body = '') => command('node', { id, title, body, parentId, summary: '', expectedVersion });
const review = (draft, action, input, status) => call('/map/drafts/' + draft.id + '/' + action, { ...keys(), expectedDraftRevision: draft.revision, ...input }, status);
const get = id => call('/map/drafts/' + id);
const proposal = (changes, draft, expected = 200, extras = {}) => call('/map/proposals', {
  mapId: owner, ...keys(), draftId: draft?.id, expectedDraftRevision: draft?.revision ?? 0, changes, ...extras,
}, expected);
const add = (id, title, parentId, body = '') => ({ id, kind: 'ADD', baseVersion: 0, title, body, parentId });

const before = await map();
assert.equal(before.ownerId, owner, 'isolated runtime identity');
const ids = { network: id(), external: id(), old: id(), dns: id(), dhcp: id(), child: id() };
await call('/map/context?mapId=' + foreign + '&nodeId=' + ids.network, undefined, 404);
await call('/map/context?mapId=' + owner, undefined, 400);
const n = await save(ids.network, label);
const external = await save(ids.external, '외부 접근', 0, n.id);
const previous = await save(ids.old, '기존 외부 접속 질문', 0, n.id, '원래 질문 원문');
const pos = await command('position', { id: n.id, x: 12, y: 42, collapsed: false, expectedVersion: 0 });
assert.equal(pos.version, 1);
assert.equal((await map()).nodes[n.id].version, n.version);
await command('position', { id: n.id, x: 20, y: 50, collapsed: true, expectedVersion: 0 }, 409);
await command('reference', { title: '차단 확인', memo: '', url: 'javascript:example' }, 400);
const reference = await command('reference', { title: '기존 자료 참조', memo: '합성 참고 링크', url: 'https://example.invalid/topic' });
let node = await command('link', { id: n.id, referenceId: reference.id, linked: true, expectedVersion: n.version });
const externalLinked = await command('link', { id: external.id, referenceId: reference.id, linked: true, expectedVersion: external.version });
node = await command('link', { id: n.id, referenceId: reference.id, linked: false, expectedVersion: node.version });
assert.equal(node.referenceIds.length, 0);
assert.deepEqual((await map()).nodes[external.id].referenceIds, [reference.id]);
assert.ok((await map()).references[reference.id]);
const coachStart = (await map()).coach.length;
const promptV1 = await command('coach', { expectedVersion: coachStart, prompt: '합성 설명법 첫 버전' });
const promptV2 = await command('coach', { expectedVersion: promptV1.version, prompt: '합성 설명법 두 번째 버전' });
const coachRestored = await command('coach', { expectedVersion: promptV2.version, restoreVersion: promptV1.version });
assert.equal(coachRestored.prompt, promptV1.prompt);
const scopedNode=await call('/map/context?mapId=' + owner + '&nodeId=' + n.id);
assert.equal(scopedNode.node.id,n.id);
assert.equal(scopedNode.coach,undefined);
assert.equal(scopedNode.coachPrompt,undefined);
const scopedCoach=await call('/map/context?mapId=' + owner + '&coach=true');
assert.equal(scopedCoach.coach.prompt,promptV1.prompt);
assert.equal(scopedCoach.node,undefined);
await proposal([add(ids.dns, 'DNS', n.id)], null, 400, { apply: true });
const original = (await map()).nodes;
const proposalRequest={...keys(),mapId:owner,expectedDraftRevision:0,
  changes:[add(ids.dns,'DNS',n.id),{id:previous.id,kind:'ARCHIVE',baseVersion:previous.version}]};
const d1=await call('/map/proposals',proposalRequest);
assert.deepEqual(await call('/map/proposals',proposalRequest),d1,'lost proposal response reuses draft and revision');
const d2 = await proposal([{ id: ids.dns, kind: 'MOVE', baseVersion: 0, parentId: externalLinked.id }], d1);
const d3 = await proposal([{ id: previous.id, kind: 'KEEP', baseVersion: previous.version }], d2);
const d4 = await proposal([add(ids.dhcp, 'DHCP 탐구 질문', n.id, '계속 알아볼 내용')], d3);
assert.equal(d4.revision, 4);
assert.equal((await get(d4.id)).history.length, 4);
assert.deepEqual((await map()).nodes, original);
assert.equal(d4.changes.find(change => change.id === ids.dns).parentId, ids.external);
const d5 = await proposal([{ id: ids.dns, kind: 'UPDATE', baseVersion: 0, body: '사용자가 직접 쓴 한글' }], d4);
const d6 = await proposal([{ id: ids.dhcp, kind: 'UPDATE', baseVersion: 0, summary: '별개의 추가 제안' }], d5);
assert.equal(d6.changes.find(change => change.id === ids.dns).body, '사용자가 직접 쓴 한글');
const noted = await review(d6, 'note', { note: '소유자 전용 QA 메모', previousNote: '' });
assert.equal(noted.note, '소유자 전용 QA 메모');
const context = await call('/map/context?mapId=' + owner + '&draftId=' + d6.id);
assert.equal(context.draft.note, undefined);
assert.equal(context.draft.history, undefined);
assert.equal(context.coach, undefined);
assert.equal(context.coachPrompt, undefined);
const held = await review(noted, 'hold');
assert.equal((await get(d6.id)).state, 'HELD');
await review(held, 'apply', { confirmed: true }, 400);
await review(held, 'resume');
await review(d5, 'apply', { confirmed: true }, 409);
assert.equal((await map()).nodes[ids.dns], undefined);
const restore = await review(d6, 'restore', { revision: d5.revision });
assert.equal(restore.revision, 7);
assert.equal(restore.changes.find(change => change.id === ids.dns).body, '사용자가 직접 쓴 한글');
const apply = { ...keys(), expectedDraftRevision: restore.revision, confirmed: true };
const path = '/map/drafts/' + d6.id + '/apply';
const results = await Promise.all([call(path, apply), call(path, apply)]);
assert.deepEqual(results[0], results[1], 'concurrent retries commit once');
assert.equal(results[0].count, 2);
assert.equal((await map()).nodes[ids.dns].body, '사용자가 직접 쓴 한글');
const details = await call('/map/applications/' + results[0].applicationId);
assert.equal(details.previousNodes[ids.dns], null);
await call('/map/applications/' + results[0].applicationId + '/undo', { ...keys(), confirmed: true });
assert.equal((await map()).nodes[ids.dns], undefined);
const reopened = await get(d6.id);
assert.equal(reopened.state, 'OPEN');
const reapplied = await review(reopened, 'apply', { confirmed: true });
await save(ids.child, '후속 편집', 0, ids.dns);
await call('/map/applications/' + reapplied.applicationId + '/undo', { ...keys(), confirmed: true }, 409);
const c0 = await save(id(), '보관 영향 확인');
const archive = await proposal([{ id: c0.id, kind: 'ARCHIVE', baseVersion: c0.version }, { id: n.id, kind: 'UPDATE', baseVersion: node.version, title: '이 제목이 부분 반영되면 실패' }]);
await review(archive, 'hold');
await save(id(), '보류 중 추가된 자식', 0, c0.id);
await review(archive, 'resume');
await review(archive, 'apply', { confirmed: true }, 409);
assert.equal((await map()).nodes[n.id].title, label);
const orphan = await proposal([add(id(), '고아 연결', id())]);
await review(orphan, 'apply', { confirmed: true }, 409);
await command('node', { id: n.id, parentId: externalLinked.id, expectedVersion: node.version, title: label, body: '', summary: '' }, 409);
const summary={
  title:'Synthetic learning record',summary:'Isolated fixture',topics:[],keyTakeaways:[],
  userInsights:[],openQuestions:[],summaryCoverage:'AVAILABLE_CONTEXT'
};
const active=await call('/learning-sessions',{...keys(),title:'Synthetic open'});
const sessionLink=(sessionId,linked,expectedVersion,expectedStatus)=>command('link',
  {id:n.id,sessionId,linked,expectedVersion},expectedStatus);
await sessionLink(active.sessionId,true,node.version,404);
await call('/learning-sessions/'+active.sessionId+'/cancel',{...keys(),expectedRevision:active.revision,reason:'Isolated QA'});
await sessionLink(active.sessionId,true,node.version,404);
const ticks=await call('/learning-sessions/manual',{...keys(),reason:'Isolated QA',summary,
  effectiveStart:'2026-12-01T00:00:00Z',effectiveEnd:'2026-12-01T00:01:00Z',
  allocations:[{date:'2026-12-01',effectiveSeconds:60}]});
const beforeLink=await call('/statistics?month=2026-12');
const linked=await sessionLink(ticks.sessionId,true,node.version);
assert.ok(linked.sessionIds.includes(ticks.sessionId));
const unlinked=await sessionLink(ticks.sessionId,false,linked.version);
assert.deepEqual(unlinked.sessionIds,[]);
assert.deepEqual(await call('/statistics?month=2026-12'),beforeLink);
assert.equal((await call('/learning-sessions/'+ticks.sessionId)).effectiveSeconds,60);
const afterDelete=await fetch(root+'/learning-sessions/'+ticks.sessionId,{method:'DELETE',
  headers:{'content-type':'application/json'},
  body:JSON.stringify({...keys(),expectedRevision:ticks.revision,reason:'Isolated QA'})});
assert.equal(afterDelete.status,200);
await sessionLink(ticks.sessionId,true,unlinked.version,404);
assert.ok((await map()).references[reference.id]);
await sessionLink(foreign,true,unlinked.version,404);
await call('/engine/plan', {}, 410);
await call('/commands', { action: 'workbook.import' }, 410);
await call('/workbooks/fixture/1/publish', {}, 410);
assert.equal((await call('/identity')).ownerId, owner);
assert.equal((await call('/statistics?month=2026-12')).daily.length, 31);
const history = await call('/map/nodes/' + n.id + '/history');
assert.ok(history.items.some(item => item.version === n.version && item.document.title === label));
console.log(JSON.stringify({ result: 'PASS', mapRevision: (await map()).revision, checks: [
  'scope and input validation', 'position/document separation', 'many-to-many resources', 'coach restore',
  'four proposal revisions and private memo', 'hold and revision conflict', 'concurrent apply and replay',
  'undo and subsequent edit fence', 'completed learning link and unlink leave ledger unchanged', 'archive conflict and atomicity', 'orphan and cycle rejection', 'workbook retirement and learning API',
] }, null, 2));
