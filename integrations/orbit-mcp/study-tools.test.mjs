import test from 'node:test';
import assert from 'node:assert/strict';
import {studyTools,callStudy,validateStudy} from './study-tools.mjs';
const id='f0a10000-0000-4000-8000-000000000001';
const cmd={sessionId:id,expectedRevision:1,operationKey:id};
const summary={title:'fixture',summary:'',topics:[],keyTakeaways:[],openQuestions:[],userInsights:[],summaryCoverage:'PARTIAL_CONTEXT'};
const span={effectiveStart:'2026-11-01T00:00:00Z',effectiveEnd:'2026-11-01T00:00:00Z',allocations:[{date:'2026-11-01',effectiveSeconds:0}]};
const fixtures={
    start_learning_session:{operationKey:id,timeMode:'CHAT_TIMER'},get_current_learning_session:{},pause_learning_session:cmd,resume_learning_session:cmd,
    complete_learning_session:{...cmd,summary},finish_learning:{...cmd,summary,logText:'Synthetic LOG'},cancel_learning_session:{...cmd,reason:'fixture'},
    save_learning_checkpoint:{...cmd,summary,lastQuestion:'fixture'},get_learning_context:{recentLimit:1},
    list_learning_sessions:{from:'2026-11-01',to:'2026-11-02'},get_learning_session:{sessionId:id},
    get_learning_statistics:{month:'2026-11'},update_learning_session:{...cmd,reason:'fixture',summary},
    create_manual_session:{operationKey:id,...span,reason:'fixture',summary},delete_learning_session:{...cmd,reason:'fixture'},
    restore_learning_session:{...cmd,reason:'fixture'}
};
test('learning catalog has exactly the supported tools',()=>{
    assert.deepEqual(studyTools.filter(tool=>!tool.name.includes('_map_')).map(tool=>tool.name).sort(),
        Object.keys(fixtures).map(name=>'study_'+name).sort());
});

for(const [key,args] of Object.entries(fixtures))test('STUDY contract '+key,async()=>{
    const name='study_'+key, d=validateStudy(name,args);
    assert.equal(d.scope,key==='finish_learning'?'orbit:write:study-log':d.method==='GET'?'orbit:read:study':'orbit:write:study');
    assert.throws(()=>validateStudy(name,{...args,ownerId:id}));
    let signed;
    const result=await callStudy(name,args,{origin:'https://workflow-api-development-development.up.railway.app',
        token:'fixture',proof:async request=>{signed=request;return 'fixture';},
        fetcher:async(url,init)=>{
            assert.equal(init.method,d.method);assert.equal(signed.path,url.pathname+url.search);
            assert.equal(init.headers['X-Orbit-Study-Proof'],'fixture');
            if(init.body)assert.equal(JSON.parse(init.body).sessionId,undefined);
            if(key==='finish_learning'){
                assert.equal(url.pathname,'/api/study/learning-sessions/'+id+'/finish');
                assert.deepEqual(JSON.parse(signed.body),{operationKey:id,expectedRevision:1,summary,logText:'Synthetic LOG'});
            }
            assert.ok(!url.pathname.includes('/activity/'));return new Response('{"verified":true}');
        }});
    assert.equal(result.verified,true);
});

test('스터디맵 위임은 지정한 맥락 읽기와 초안 제안만 허용한다',async()=>{
    const args={mapId:id,operationKey:id,expectedDraftRevision:0,changes:[{id,kind:'ADD',baseVersion:0,title:'격리 검증'}]};
    assert.deepEqual(studyTools.filter(t=>t.name.includes("_map_")).map(t=>t.name),['study_get_map_context','study_propose_map_changes']);
    assert.throws(()=>validateStudy('study_get_map_context',{mapId:id}));
    assert.throws(()=>validateStudy('study_propose_map_changes',{...args,apply:true}));
    assert.throws(()=>validateStudy('study_propose_map_changes',{...args,draftId:id}));
    assert.throws(()=>validateStudy('study_apply_map_draft',args));
    let signed;
    await callStudy('study_propose_map_changes',args,{origin:'https://workflow-api-development-development.up.railway.app',
        token:'fixture',proof:async request=>{signed=request;return 'map-proof';},
        fetcher:async(url,init)=>{
            assert.equal(url.pathname,'/api/study/map/proposals');
            assert.equal(signed.body,init.body);
            assert.equal(init.headers['X-Orbit-Study-Map-Proof'],'map-proof');
            assert.equal(init.headers['X-Orbit-Study-Proof'],undefined);
            return new Response('{"verified":true}');
        }});
});

test('finish rejects routing parameters and only forwards allowlisted error codes',async()=>{
    const name='study_finish_learning', args=fixtures.finish_learning;
    for(const key of ['profileId','audience','externalPublish'])assert.throws(()=>validateStudy(name,{...args,[key]:id}));
    for(const [code,expected] of [['STUDY_LOG_PROFILE_REQUIRED','STUDY_LOG_PROFILE_REQUIRED'],['OVERLAP','OVERLAP'],['private text','CONFLICT']]){
        await assert.rejects(callStudy(name,args,{origin:'https://workflow-api-development-development.up.railway.app',
            token:'fixture',proof:async()=> 'fixture',
            fetcher:async()=>Response.json({code,message:'private upstream detail'},{status:409})}),{message:expected});
    }
});
