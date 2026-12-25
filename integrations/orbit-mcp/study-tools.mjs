import {check} from './money-tools.mjs';

export const STUDY_READ='orbit:read:study', STUDY_WRITE='orbit:write:study';
export const STUDY_LOG_WRITE='orbit:write:study-log';
export const STUDY_MAP_READ='orbit:read:study-map', STUDY_MAP_PROPOSE='orbit:propose:study-map';
const text=maxLength=>({type:'string',maxLength});
const integer=(minimum,maximum)=>({type:'integer',minimum,maximum});
const object=(properties,required=[])=>({type:'object',properties,required,additionalProperties:false});
const array=(items,maxItems,minItems=0)=>({type:'array',items,minItems,maxItems});
const uuid={...text(36),pattern:'^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$'};
const date={...text(10),pattern:'^[0-9]{4}-[0-9]{2}-[0-9]{2}$'};
const topics=array(text(500),30);
const summary=object({title:text(200),topics,summary:text(8000),keyTakeaways:topics,userInsights:topics,
    openQuestions:topics,nextStudyPoint:{anyOf:[text(2000),{type:'null'}]},
    summaryCoverage:{type:'string',enum:['AVAILABLE_CONTEXT','PARTIAL_CONTEXT']}},
    ['title','topics','summary','keyTakeaways','userInsights','openQuestions','summaryCoverage']);
const allocations=array(object({date,effectiveSeconds:integer(0,86400)},['date','effectiveSeconds']),93,1);
const span={effectiveStart:text(40),effectiveEnd:text(40),allocations};
const cmd={operationKey:uuid}, target={sessionId:uuid,...cmd,expectedRevision:integer(1,Number.MAX_SAFE_INTEGER)};
const reason=text(500), base='learning-sessions', item=base+'/:id';
const definitions=[];
function add(name,method,path,props,required,description,destructive=false){
    const read=method==='GET', map=path.startsWith('map/');
    const scope=map?(read?STUDY_MAP_READ:STUDY_MAP_PROPOSE):(read?STUDY_READ:path.endsWith('/finish')?STUDY_LOG_WRITE:STUDY_WRITE);
    const securitySchemes=[{type:'oauth2',scopes:['orbit:read',scope]}];
    definitions.push({name:'study_'+name,method,path,scope,map,inputSchema:object(props,required),description:description+
        (read?'':map?' After an uncertain write, re-read a known draft and replay only the same operationKey and request when needed. Report the returned web path for owner review.':' Require explicit intent. Preserve operationKey and exact body. After unknown outcome, look up the original operationKey via get_current_learning_session before replay.'),
        annotations:{readOnlyHint:read,destructiveHint:destructive,idempotentHint:true,openWorldHint:false},securitySchemes,_meta:{securitySchemes}});
}
add('start_learning_session','POST',base,{...cmd,title:text(200),topics,timeMode:{type:'string',enum:['CHAT_TIMER','OBSERVATION']}},['operationKey'],'Start learning. Check current first. Use CHAT_TIMER for server elapsed time minus explicit pauses. Omitted timeMode retains observation behavior. EXISTING_OPEN does not start a new timer.');
add('get_current_learning_session','GET',base+'/current',{operationKey:uuid},[],'Get current session, checkpoint and provisional evidence. Supply operationKey to retrieve its durable receipt after an uncertain write.');
function transition(name,suffix,extra={},required=[],description='',destructive=false){
    add(name,'POST',item+'/'+suffix,{...target,...extra},[...Object.keys(target),...required],description,destructive);
}
transition('pause_learning_session','pause',{},[],'Manually pause collection accounting.');
transition('resume_learning_session','resume',{},[],'Resume eligible collection after a manual pause.');
transition('complete_learning_session','complete',{summary},['summary'],'Summarize visible dialogue and saved checkpoint. Attribute only actual user insights, mark partial context. Report success and coverage only from the frozen receipt.');
transition('finish_learning','finish',{summary,logText:{...text(8000),minLength:1}},['summary','logText'],
    'On explicit request, atomically complete one learning session and publish one plain text post in the owner-configured STUDY LOG. Requires separate STUDY LOG consent. Review both IDs and effective time in the receipt.');
transition('cancel_learning_session','cancel',{reason},['reason'],'Cancel one open session on explicit request.',true);
transition('save_learning_checkpoint','checkpoints',{summary,lastQuestion:text(2000)},['summary'],'Save a partial summary at a meaningful transition or on request.');
add('get_learning_context','GET','learning-context',{recentLimit:integer(0,10),topic:text(200)},[],'Read latest checkpoint and bounded recent summaries in a new chat. Unsaved dialogue is unavailable. Confirm which open session to continue in this chat.');
add('list_learning_sessions','GET',base,{from:date,to:date,cursor:text(80),limit:integer(1,50),includeDeleted:{type:'boolean'}},['from','to'],'Page effective records intersecting a half-open KST date range up to 93 days.');
add('get_learning_session','GET',item,{sessionId:uuid},['sessionId'],'Read one exact session with original and effective time, summary, coverage and revisions.');
add('get_learning_statistics','GET','statistics',{month:text(7),from:date,to:date},[],'Read daily and aggregate completed effective time. Supply a month or half-open KST range.');
add('update_learning_session','PATCH',item,{...target,summary,...span,reason},[...Object.keys(target),'reason'],'Correct the exact approved summary or explicit bounded daily allocations and preserve originals.',true);
add('create_manual_session','POST',base+'/manual',{...cmd,...span,reason,summary},['operationKey',...Object.keys(span),'reason','summary'],'Create one explicitly requested historical manual record, with UTC instants and KST allocations.');
add('delete_learning_session','DELETE',item,{...target,reason},[...Object.keys(target),'reason'],'Soft-delete one exact completed record on explicit instruction.',true);
transition('restore_learning_session','restore',{reason},['reason'],'Restore one explicitly identified deleted record after overlap checks.');

const change=object({id:uuid,kind:{type:'string',enum:['ADD','UPDATE','MOVE','ARCHIVE','KEEP']},
    baseVersion:integer(0,2147483646),title:text(200),body:text(18000),summary:text(1000),parentId:{anyOf:[uuid,{type:'null'}]}},
    ['id','kind','baseVersion']);
add('get_map_context','GET','map/context',{mapId:uuid,nodeId:uuid,draftId:uuid,coach:{type:'boolean'}},['mapId'],
    'Read an explicitly selected map node or draft by ID, or request coach:true to read only the active coaching prompt. Read only in the study context selected by the user.');
add('propose_map_changes','POST','map/proposals',
    {mapId:uuid,draftId:uuid,operationKey:uuid,expectedDraftRevision:integer(0,2147483646),changes:array(change,40,1)},
    ['mapId','operationKey','expectedDraftRevision','changes'],
    'Create or revise a web review draft using only the learning content the user explicitly selected. Use stable UUIDs for new nodes and the current draft revision for continuation. This tool creates proposals only. The owner confirms a specific revision in the web app.');
export const studyDefinition=name=>definitions.find(d=>d.name===name);
export const studyTools=definitions.map(({method,path,scope,map,...tool})=>tool);
export function validateStudy(name,args){
    const d=studyDefinition(name);if(!d)throw Error('VALIDATION');
    check(d.inputSchema,args);
    if(name==='study_finish_learning'&&!args.logText.trim())throw Error('VALIDATION');
    if(name==='study_get_map_context'&&!args.nodeId&&!args.draftId&&args.coach!==true)throw Error('VALIDATION');
    if(name==='study_propose_map_changes'&&(!args.draftId)!==(args.expectedDraftRevision===0))throw Error('VALIDATION');
    if(Buffer.byteLength(JSON.stringify(args))>32768)throw Error('VALIDATION');
    return d;
}
const safeStatus = new Map([
    ['REVISION_CONFLICT',409],['OVERLAP',409],['CHAT_TIMER_STALE',409],['NO_EFFECTIVE_TIME',409],
    ['STUDY_LOG_PROFILE_REQUIRED',409],['NOT_FOUND',404],['INVALID_STUDY_DATA',400],['PAYLOAD_LIMIT',413]
]);
export const isStudyError=code=>safeStatus.has(code);

export async function callStudy(name,args,{origin,token,proof,fetcher=fetch}){
    const d=validateStudy(name,args);
    if(!token||!['https://workflow-api-development-development.up.railway.app','https://personal-work-os-prod-production.up.railway.app'].includes(origin))throw Error('FORBIDDEN');
    const {sessionId,...values}=args;
    const lookup=name==='study_get_current_learning_session'&&values.operationKey;
    const path=lookup?'learning-operations/'+values.operationKey:d.path.replace(':id',sessionId??'');
    const url=new URL('/api/study/'+path,origin);
    const body=d.method==='GET'?'':JSON.stringify(values);
    if(!body&&!lookup)for(const [k,v] of Object.entries(values))url.searchParams.set(k,String(v));
    const signed=await proof({method:d.method,path:url.pathname+url.search,body});
    const response=await fetcher(url,{method:d.method,headers:{Authorization:'Bearer '+token,[d.map?'X-Orbit-Study-Map-Proof':'X-Orbit-Study-Proof']:signed,
        Accept:'application/json',...(body?{'Content-Type':'application/json'}:{})},...(body?{body}:{}),
        redirect:'error',cache:'no-store',signal:AbortSignal.timeout(20000)});
    const chunks=[];let size=0;
    for await(const chunk of response.body){size+=chunk.length;if(size>524288)throw Error('OUTCOME_UNKNOWN');chunks.push(chunk);}
    const raw=Buffer.concat(chunks).toString('utf8');
    if(!response.ok){
        let code;
        try { code=JSON.parse(raw)?.code; } catch {}
        if(!d.map && safeStatus.get(code)===response.status)throw Error(code);
        throw Error([401,403].includes(response.status)?'FORBIDDEN':response.status===409?'CONFLICT':response.status===429?'RATE_LIMIT':response.status>=500?'OUTCOME_UNKNOWN':'VALIDATION');
    }
    const data=JSON.parse(raw);
    if(d.map){
        const review=name==='study_propose_map_changes'?data:data.draft;
        if(review&&typeof review.id==='string'&&new RegExp(uuid.pattern).test(review.id)){
            const web=origin.startsWith('https://workflow-api-development-')?'https://workflow-web-development-development.up.railway.app':'https://kafka-sys.life';
            review.reviewUrl=web+'/study/map?draft='+review.id;
        }
    }
    return data;
}
