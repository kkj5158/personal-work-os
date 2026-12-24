import {test} from 'node:test';
import assert from 'node:assert/strict';
import {queueTools,validateQueue,callQueue} from './work-queue-tools.mjs';
const id='00000000-0000-0000-0000-000000000001';
test('bounded queue schemas distinguish reads, reversible writes, secrets and field masks',()=>{
 assert.equal(queueTools.length,15);assert.equal(new Set(queueTools.map(t=>t.name)).size,15);
 assert.ok(queueTools.filter(t=>!t.annotations.readOnlyHint).every(t=>t.securitySchemes[0].scopes.includes('orbit:write:work-queue')));
 assert.throws(()=>validateQueue('work_queue_list',{ownerId:id}));assert.throws(()=>validateQueue('work_queue_create_item',{requestId:id,title:'x',token:'secret'}));assert.throws(()=>validateQueue('work_queue_execute_bulk_change',{requestId:id,previewId:id,fingerprint:'0'.repeat(64),confirmed:false}));
 assert.throws(()=>validateQueue('work_queue_preview_bulk_change',{requestId:id,action:'DELETE'}));assert.throws(()=>validateQueue('work_queue_list',{limit:101}));
 validateQueue('work_queue_edit_item',{requestId:id,id,fields:['memo'],memo:null,expectedRevision:2,expectedMemoRevision:1});
 assert.ok(!queueTools.some(t=>/issue|sql|proxy/.test(t.name)));
});
test('queue calls bind exact fixed origin, query and JSON body to the signed entitlement',async()=>{
 let seen;const args={requestId:id,title:'synthetic'};
 const result=await callQueue('work_queue_create_item',args,{origin:'https://personal-work-os-prod-production.up.railway.app',token:'memory-only',proof:async request=>{assert.equal(request.method,'POST');assert.equal(request.path,'/api/orbit/work-queue/v1/create');assert.deepEqual(JSON.parse(request.body),args);return 'signed';},fetcher:async(url,options)=>{seen=url;assert.equal(options.headers['X-Orbit-Work-Queue-Proof'],'signed');assert.equal(options.redirect,'error');return new Response('{"data":{"status":"APPLIED"}}',{headers:{'Content-Type':'application/json'}});}});
 assert.equal(result.data.status,'APPLIED');assert.equal(seen.origin,'https://personal-work-os-prod-production.up.railway.app');await assert.rejects(callQueue('work_queue_get_summary',{}, {origin:'https://evil.invalid',token:'x'}),/FORBIDDEN/);
});
test('conflicts retain actionable canonical codes and do not become a success or automatic retry',async()=>{
 let requests=0;
 await assert.rejects(callQueue('work_queue_execute_bulk_change',{requestId:id,previewId:id,fingerprint:'0'.repeat(64),confirmed:true},{origin:'https://personal-work-os-prod-production.up.railway.app',token:'memory',proof:async()=>'proof',fetcher:async()=>{requests++;return new Response('{"code":"BULK_REVISION_CONFLICT"}',{status:409,headers:{'Content-Type':'application/json'}});}}),e=>e.message==='CONFLICT'&&e.queueResult.code==='BULK_REVISION_CONFLICT');assert.equal(requests,1);
});

test('minimal stage can use host session metadata without manual user identifiers',()=>{
 const stage={requestId:id,phase:'START',title:'독서 기록',fact:'검색 설계',changes:[{name:'날짜 필터',state:'OPEN'}]};
 assert.equal(validateQueue('work_queue_observe',stage).route,'observe');
 assert.throws(()=>validateQueue('work_queue_observe',{...stage,transcript:'private'}));
 assert.throws(()=>validateQueue('work_queue_observe',{...stage,phase:'APPROVE'}));
 for(const handoffMode of ['ZIP','PROMPT']){
   assert.throws(()=>validateQueue('work_queue_observe',{...stage,handoffMode}),/HANDOFF_GOAL_REQUIRED/);
   assert.throws(()=>validateQueue('work_queue_observe',{...stage,handoffMode,phase:'PROGRESS'}),/HANDOFF_GOAL_REQUIRED/);
   assert.equal(validateQueue('work_queue_observe',{...stage,handoffMode,phase:'PROGRESS',goalId:id}).route,'observe');
 }
});

import {implementationHandoff} from './goal-handoff.mjs';
test('both delivery formats use only the returned marker and reject substitutions',()=>{
 const receipt={goalId:id,handoff:'WQ-GOAL='+id};
 const {prompt}=implementationHandoff(receipt,'PROMPT','검색과 날짜 필터 구현');
 assert.equal(prompt,receipt.handoff+'\n검색과 날짜 필터 구현');
 const zip=implementationHandoff(receipt,'ZIP','검색과 날짜 필터 구현');
 assert.equal(zip.prompt,prompt);
 const bytes=Buffer.from(zip.resource.blob,'base64');
 assert.ok(bytes.includes(Buffer.from('WQ-GOAL.txt'+receipt.handoff+'\n')));
 assert.ok(bytes.includes(Buffer.from('IMPLEMENTATION.txt'+prompt+'\n')));
 assert.throws(()=>implementationHandoff({...receipt,handoff:'other'},'ZIP','test'));
 assert.throws(()=>implementationHandoff(receipt,'PROMPT','WQ-GOAL=x'));
});
