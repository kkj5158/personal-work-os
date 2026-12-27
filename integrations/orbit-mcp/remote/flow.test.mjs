import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {randomBytes} from 'node:crypto';
import {SignJWT,generateKeyPair,exportJWK,createLocalJWKSet,jwtVerify} from 'jose';
import {Client} from '@modelcontextprotocol/sdk/client/index.js';
import {StreamableHTTPClientTransport} from '@modelcontextprotocol/sdk/client/streamableHttp.js';
import {createApp} from './app.mjs';
import {Upstream,opaque,challenge} from './upstream.mjs';
import {Store} from './store.mjs';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {fileURLToPath} from 'node:url';
import {moneyTools} from '../money-tools.mjs';
import {studyTools} from '../study-tools.mjs';
import {diaryTools} from '../diary-tools.mjs';
import {queueTools} from '../work-queue-tools.mjs';

const A='00000000-0000-0000-0000-000000000001',B='00000000-0000-0000-0000-000000000002';
async function listen(server){await new Promise(r=>server.listen(0,'127.0.0.1',r));return 'http://127.0.0.1:'+server.address().port;}
async function close(server){server.closeAllConnections();await new Promise(r=>server.close(r));}
function jar(user,authOrigin){
 const cookies=new Map();
 return async function request(url,init={}){
  const origin=new URL(url).origin,headers=new Headers(init.headers);
  if(cookies.has(origin))headers.set('Cookie',[...cookies.get(origin)].map(([k,v])=>k+'='+v).join('; '));
  if(origin===authOrigin)headers.set('X-QA-Identity',user);
  const r=await fetch(url,{...init,headers,redirect:'manual'});
  const saved=cookies.get(origin)??new Map();
  for(const c of r.headers.getSetCookie()){const [pair]=c.split(';'),i=pair.indexOf('=');saved.set(pair.slice(0,i),pair.slice(i+1));}
  cookies.set(origin,saved);return r;
 };
}
async function setup(liveQueueOrigin,queuePhaseOne=false,studyFixture){
 const pair=await generateKeyPair('ES256'),publicJwk={...await exportJWK(pair.publicKey),kid:'pos-qa',alg:'ES256'};
 const codes=new Map(),refreshes=new Map();let refreshCount=0;
 const authServer=createServer(async(req,res)=>{
  const u=new URL(req.url,'http://local');
  const send=(status,obj)=>{res.writeHead(status,{'Content-Type':'application/json'});res.end(JSON.stringify(obj));};
  if(u.pathname==='/.well-known/jwks.json')return send(200,{keys:[publicJwk]});
  if(u.pathname==='/oauth/authorize'){
   const code=opaque();codes.set(code,{sub:req.headers['x-qa-identity'],challenge:u.searchParams.get('code_challenge'),redirect:u.searchParams.get('redirect_uri'),nonce:u.searchParams.get('nonce')});
   const redirect=new URL(u.searchParams.get('redirect_uri'));redirect.searchParams.set('code',code);redirect.searchParams.set('state',u.searchParams.get('state'));res.writeHead(303,{Location:redirect.toString()});return res.end();
  }
  if(u.pathname==='/oauth/token'){
   let raw='';for await(const part of req)raw+=part;const f=new URLSearchParams(raw);let saved;
   if(f.get('grant_type')==='authorization_code'){
    saved=codes.get(f.get('code'));
    if(!saved||saved.redirect!==f.get('redirect_uri')||saved.challenge!==challenge(f.get('code_verifier')||''))return send(400,{error:'invalid_grant'});
    codes.delete(f.get('code'));
   }else{saved=refreshes.get(f.get('refresh_token'));refreshes.delete(f.get('refresh_token'));refreshCount++;}
   if(!saved||![A,B].includes(saved.sub))return send(400,{error:'invalid_grant'});
   const access=await new SignJWT({sub:saved.sub,role:'authenticated',client_id:'upstream-client'}).setIssuer(authOrigin).setAudience('authenticated').setIssuedAt().setExpirationTime('5m').setProtectedHeader({alg:'ES256',kid:'pos-qa'}).sign(pair.privateKey);
   const identity=await new SignJWT({sub:saved.sub,nonce:saved.nonce}).setIssuer(authOrigin).setAudience('upstream-client').setIssuedAt().setExpirationTime('5m').setProtectedHeader({alg:'ES256',kid:'pos-qa'}).sign(pair.privateKey);
   const refresh=opaque();refreshes.set(refresh,saved);return send(200,{access_token:access,id_token:identity,refresh_token:refresh,token_type:'Bearer',expires_in:300});
  }
  send(404,{error:'not_found'});
 });
 const authOrigin=await listen(authServer),server=createServer(),issuer=await listen(server);
 const config={queuePhaseOne,queueOrigin:queuePhaseOne?'https://pos.fixture.test':undefined,
  studyContext:studyFixture?.config,issuer,resource:issuer+'/mcp',allowLoopback:true,storeFile:':memory:',masterKey:randomBytes(32),auth:authOrigin,authIssuer:authOrigin,upstreamClient:'upstream-client',publishableKey:'synthetic-public',api:'https://personal-work-os-prod-production.up.railway.app'};
 const store=new Store(':memory:',config.masterKey),upstream=new Upstream(config,store,{jwks:createLocalJWKSet({keys:[publicJwk]})});
 let reads=0,writes=0;
 const fetcher=async(url,options)=>{
  const u=new URL(url);
  if(studyFixture&&(u.origin===studyFixture.config.teamOrigin||u.pathname.endsWith('/index-consent'))){
   return studyFixture.fetch(u,options,{issuer,api:config.api,jwk:runtime.publicKey});
  }
  if(u.origin!==config.api&&u.origin!==config.queueOrigin)throw Error('Unexpected test network');
  const token=options.headers.Authorization.slice(7);
  const body=JSON.parse(Buffer.from(token.split('.')[1],'base64url').toString());
  if(u.pathname.endsWith('/finish')){
   const verified=await jwtVerify(options.headers['X-Orbit-Study-Proof'],createLocalJWKSet({keys:[runtime.publicKey]}),{issuer,audience:config.api,algorithms:['ES256']});
   const {createHash}=await import('node:crypto');
   assert.equal(verified.payload.purpose,'orbit-study-v1');
   assert.equal(verified.payload.scope,'orbit:write:study-log');
   assert.equal(verified.payload.sub,body.sub);
   assert.equal(verified.payload.request_hash,createHash('sha256').update(options.method+'\n'+u.pathname+'\n'+options.body).digest('hex'));
   assert.equal(u.pathname,'/api/study/learning-sessions/'+A+'/finish');
   assert.equal(JSON.parse(options.body).logText,'Synthetic LOG');
   writes++;
   return Response.json({sessionId:A,logPostId:B,status:'COMPLETED',effectiveSeconds:180});
  }
  if(u.pathname.startsWith('/api/study/map/')){
   const verified=await jwtVerify(options.headers['X-Orbit-Study-Map-Proof'],createLocalJWKSet({keys:[runtime.publicKey]}),{issuer,audience:config.api,algorithms:['ES256']});
   const {createHash}=await import('node:crypto'),hash=v=>createHash('sha256').update(v).digest('hex');
   assert.equal(verified.payload.purpose,'orbit-study-map-v1');
   assert.equal(verified.payload.scope,options.method==='GET'?'orbit:read:study-map':'orbit:propose:study-map');
   assert.equal(verified.payload.sub,body.sub);
   assert.equal(verified.payload.request_hash,hash(options.method+'\n'+u.pathname+u.search+'\n'+(options.body??'')));
   if(options.method==='GET') {
    reads++;
    if(u.pathname==='/api/study/map/search'){
     assert.equal(u.searchParams.get('query'),'Synthetic topic');
     return Response.json({items:[],exactTitleCount:0,truncated:false});
    }
    assert.equal(u.pathname,'/api/study/map/context');
    return new Response(JSON.stringify({mapId:body.sub}));
   }
   writes++;
   assert.equal(u.pathname,'/api/study/map/proposals');
   assert.equal(JSON.parse(options.body).mapId,body.sub);
   return new Response(JSON.stringify({id:body.sub,revision:1}));
  }
  if(u.pathname.startsWith('/api/orbit/work-queue/v1/')){
   const verified=await jwtVerify(options.headers['X-Orbit-Work-Queue-Proof'],createLocalJWKSet({keys:[runtime.publicKey]}),{issuer,audience:config.queueOrigin??config.api,algorithms:['ES256']});
   const {createHash}=await import('node:crypto'),hash=v=>createHash('sha256').update(v).digest('hex');
   assert.equal(verified.payload.purpose,'orbit-work-queue-v1');assert.equal(verified.payload.sub,body.sub);assert.equal(verified.payload.scope,options.method==='GET'?'orbit:read':'orbit:write:work-queue');
   assert.equal(verified.payload.upstream_hash,hash(token));assert.equal(verified.payload.request_hash,hash(options.method+'\n'+u.pathname+u.search+'\n'+(options.body??'')));
   if(queuePhaseOne && options.method==='POST'){
    const input=JSON.parse(options.body);
    assert.equal(input.explicitRegistration,true);
    assert.equal(input.conversationId,undefined);
    assert.equal(input.sourceKey,'chatgpt_'+hash('temporary-host-session'));
   }
   if(liveQueueOrigin){
    assert.equal(options.method,'GET');
    return fetch(liveQueueOrigin+u.pathname+u.search,{redirect:'error'});
   }
   if(options.method==='POST')writes++;
  }
  if(u.pathname.startsWith('/api/naver-archive/')){
   const verified=await jwtVerify(options.headers['X-Orbit-Diary-Proof'],createLocalJWKSet({keys:[runtime.publicKey]}),{issuer,audience:config.api,algorithms:['ES256']});
   const {createHash}=await import('node:crypto'),hash=v=>createHash('sha256').update(v).digest('hex');
   assert.equal(verified.payload.purpose,'orbit-diary-v1');assert.equal(verified.payload.sub,body.sub);
   assert.equal(verified.payload.scope,options.method==='GET'||u.pathname.endsWith('/duplicate-check')?'orbit:read:diary':'orbit:write:diary');
   assert.equal(verified.payload.upstream_hash,hash(token));assert.equal(verified.payload.request_hash,hash(options.method+'\n'+u.pathname+u.search+'\n'+(options.body??'')));
   if(options.method!=='GET')writes++;
  }
  if(u.pathname.startsWith('/api/orbit/money/v1/')){
   const verified=await jwtVerify(options.headers['X-Orbit-Money-Proof'],createLocalJWKSet({keys:[runtime.publicKey]}),{issuer,audience:config.api,algorithms:['ES256']});
   assert.equal(verified.payload.sub,body.sub);assert.equal(verified.payload.upstream_client,config.upstreamClient);
   assert.equal(verified.payload.scope,options.method==='POST'?'orbit:write:money':'orbit:read');
   const {createHash}=await import('node:crypto'),hash=v=>createHash('sha256').update(v).digest('hex');
   assert.equal(verified.payload.upstream_hash,hash(token));assert.equal(verified.payload.request_hash,hash(options.method+'\n'+u.pathname+u.search+'\n'+(options.body??'')));
   if(options.method==='POST')writes++;
  }
  reads++;return new Response(JSON.stringify({schemaVersion:1,data:[{syntheticOwner:body.sub}]}),{headers:{'Content-Type':'application/json'}});
 };
 const runtime=await createApp(config,{store,upstream,fetcher});server.on('request',runtime.app);
 async function register(redirect='http://127.0.0.1:14999/callback',scope='orbit:read'){
  const r=await fetch(issuer+'/reg',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({client_name:'Synthetic MCP client',redirect_uris:[redirect],grant_types:['authorization_code','refresh_token'],response_types:['code'],token_endpoint_auth_method:'none',scope})});
  return {status:r.status,body:await r.json()};
 }
 async function flow(client,user=A,{decision='allow',verifier=opaque(),scope='orbit:read',resource=config.resource,method='S256',tamperCsrf=false,origin=issuer}={}){
  const request=jar(user,authOrigin),url=new URL(issuer+'/auth');
  for(const[k,v]of Object.entries({client_id:client.client_id,redirect_uri:client.redirect_uris[0],response_type:'code',scope,resource,state:'qa-state',code_challenge:challenge(verifier),code_challenge_method:method}))url.searchParams.set(k,v);
  let current=url.toString(),r,body;
  for(let i=0;i<20;i++){
   r=await request(current);
   if(r.status>=300&&r.status<400){
    const next=new URL(r.headers.get('location'),current).toString();
    if(next.startsWith(client.redirect_uris[0]))return {callback:new URL(next),verifier,request};
    current=next;continue;
   }
   body=await r.text();
   const csrf=/name="csrf" value="([^"]+)"/.exec(body)?.[1];
   if(!csrf)return {response:r,body,verifier,request};
   assert.ok(r.headers.get('referrer-policy')==='same-origin','Consent navigation preserves same-origin Origin without cross-site referrer leakage');
   r=await request(issuer+'/interaction/confirm',{method:'POST',headers:{Origin:origin,'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({csrf:tamperCsrf?'wrong':csrf,decision})});
   if(r.status<300||r.status>=400)return {response:r,body:await r.text(),verifier,request};
   current=new URL(r.headers.get('location'),current).toString();
  }
  throw Error('Synthetic flow exceeded redirect bound');
 }
 async function token(client,code,verifier,extra={}){
  const r=await fetch(issuer+'/token',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({grant_type:'authorization_code',client_id:client.client_id,redirect_uri:client.redirect_uris[0],code,code_verifier:verifier,resource:config.resource,...extra})});return {status:r.status,body:await r.json()};
 }
 const mcp=(token,method='tools/list',params={},resource=config.resource)=>fetch(resource,{method:'POST',headers:{Authorization:'Bearer '+token,'Content-Type':'application/json',Accept:'application/json, text/event-stream','MCP-Protocol-Version':'2025-11-25'},body:JSON.stringify({jsonrpc:'2.0',id:1,method,params})});
 return {...runtime,config,issuer,register,flow,token,mcp,get reads(){return reads;},get writes(){return writes;},get refreshCount(){return refreshCount;},cleanup:async()=>{await close(server);await close(authServer);store.close();}};
}

test('study context and index consent use separate audiences, check owner and live grant',async()=>{
 const readScope='orbit:read:study-context',consentScope='orbit:write:study-index-consent';
 const relayToken='q'.repeat(48);
 const query='합성 기억';
 const valid={engine:'team-kafka/pgvector',status:'ok',vectorExecuted:true,fallbackUsed:false,requestId:A,
  hits:[],previous:[{id:B,source:'pos'}],decisions:[],questions:[],proposals:[],experiences:[],
  originalQuestions:[],nextSteps:[],sources:[B],candidateIds:[B],links:[],backlinks:[]};
 let searches=0,decisions=0,relayResult=valid,revokedGrant;
 const s=await setup(undefined,false,{config:{owner:A,relayToken,teamOrigin:'https://team.fixture.test'},
  fetch:async(u,options,{issuer,api,jwk})=>{
   assert.equal(options.redirect,'error');
   if(u.origin==='https://team.fixture.test'){
    assert.equal(u.pathname,'/api/study-relay/v1/search');
    assert.equal(options.headers.Authorization,'Bearer '+relayToken);
    assert.deepEqual(JSON.parse(options.body),{owner:A,query});
    searches++;
    if(revokedGrant)await (await s.provider.Grant.find(revokedGrant)).destroy();
    return Response.json(relayResult);
   }
   assert.equal(u.pathname,'/api/study/learning-sessions/'+A+'/index-consent');
   const proof=await jwtVerify(options.headers['X-Orbit-Study-Proof'],createLocalJWKSet({keys:[jwk]}),{issuer,audience:api});
   assert.equal(proof.payload.scope,consentScope);
   assert.equal(proof.payload.purpose,'orbit-study-index-consent-v1');
   assert.equal(proof.payload.sub,A);
   const {createHash}=await import('node:crypto');
   assert.equal(proof.payload.request_hash,createHash('sha256').update('POST\n'+u.pathname+'\n'+options.body).digest('hex'));
   decisions++;
   return Response.json({sessionId:A,revision:2,indexConsent:true,consentRevision:1,effectiveSeconds:42});
  }});
 try{
  const read=s.issuer+'/mcp/study-context',write=s.issuer+'/mcp/study-index-consent';
  async function access(resource,scope){
   const scopes='orbit:read '+scope;
   const {body:client}=await s.register(undefined,scopes);
   const flow=await s.flow(client,A,{resource,scope:scopes});
   assert.ok(flow.callback?.searchParams.has('code'),flow.body);
   const token=await s.token(client,flow.callback.searchParams.get('code'),flow.verifier,{resource});
   assert.equal(token.status,200);
   return token.body.access_token;
  }
  const readToken=await access(read,readScope),writeToken=await access(write,consentScope);
  const listed=async(token,url)=>(await (await s.mcp(token,'tools/list',{},url)).json()).result.tools.map(t=>t.name);
  assert.deepEqual(await listed(readToken,read),['study_resume_learning_context']);
  assert.deepEqual(await listed(writeToken,write),['study_set_index_consent']);
  assert.equal((await s.mcp(readToken,'tools/list',{},write)).status,401);
  assert.equal((await s.mcp(readToken,'tools/list',{},s.config.resource)).status,401);
  const {body:other}=await s.register(undefined,'orbit:read '+readScope);
  const rejected=await s.flow(other,B,{resource:read,scope:'orbit:read '+readScope});
  assert.ok(!rejected.callback?.searchParams.has('code'));
  const search={name:'study_resume_learning_context',arguments:{query}};
  const attempt=async(token,args,url)=>(await (await s.mcp(token,'tools/call',args,url)).json()).result;
  assert.equal((await attempt(readToken,{...search,arguments:{query,owner:B}},read)).isError,true);
  assert.equal(searches,0);
  assert.deepEqual(JSON.parse((await attempt(readToken,search,read)).content[0].text),valid);
  const consent={name:'study_set_index_consent',arguments:{sessionId:A,expectedRevision:2,approved:true}};
  assert.equal((await attempt(readToken,consent,read)).isError,true);
  assert.equal(decisions,0);
  assert.equal(JSON.parse((await attempt(writeToken,consent,write)).content[0].text).approved,true);
  assert.equal(decisions,1);
  relayResult={...valid,candidateIds:[]};
  assert.equal(JSON.parse((await attempt(readToken,search,read)).content[0].text).status,'unavailable');
  relayResult=valid;
  revokedGrant=JSON.parse(Buffer.from(readToken.split('.')[1],'base64url')).orbit_grant;
  assert.equal((await attempt(readToken,search,read)).isError,true);
  assert.equal((await s.mcp(readToken,'tools/list',{},read)).status,401);
 }finally{await s.cleanup();}
});

test('integrated finish is listed but requires independent consent and calls the API once',async()=>{
 const s=await setup();
 try{
  const scope='orbit:read orbit:read:study orbit:write:study orbit:write:study-log';
  const {body:client}=await s.register(undefined,scope);
  const finish={name:'study_finish_learning',arguments:{sessionId:A,operationKey:B,expectedRevision:1,
   summary:{title:'Synthetic',summary:'',topics:[],keyTakeaways:[],userInsights:[],openQuestions:[],
    summaryCoverage:'PARTIAL_CONTEXT'},logText:'Synthetic LOG'}};
  const access=async scope=>{
   const flow=await s.flow(client,A,{scope});
   const {status,body}=await s.token(client,flow.callback.searchParams.get('code'),flow.verifier);
   assert.equal(status,200);
   return body.access_token;
  };
  const read=await access('orbit:read orbit:read:study');
  const list=(await (await s.mcp(read)).json()).result.tools;
  assert.ok(list.some(t=>t.name===finish.name&&t.securitySchemes[0].scopes.includes('orbit:write:study-log')));
  const call=async(token,params=finish)=>(await (await s.mcp(token,'tools/call',params)).json()).result;
  assert.match((await call(read)).content[0].text,/STUDY consent required: orbit:write:study-log/);
  const old=await access('orbit:read orbit:read:study orbit:write:study');
  assert.equal((await call(old)).isError,true);
  const granted=await access(scope);
  assert.equal((await call(granted,{...finish,arguments:{...finish.arguments,profileId:A}})).isError,true);
  assert.equal(s.writes,0);
  const result=await call(granted);
  assert.equal(result.isError,undefined);
  assert.equal(JSON.parse(result.content[0].text).logPostId,B);
  assert.equal(s.writes,1);
  const clientSdk=new Client({name:'Synthetic study workflow QA',version:'1'});
  try{
   await clientSdk.connect(new StreamableHTTPClientTransport(new URL(s.config.resource),
    {requestInit:{headers:{Authorization:'Bearer '+granted}}}));
   assert.match(clientSdk.getInstructions(),/sourceSessionId/);
   assert.match(clientSdk.getInstructions(),/Never start or finish again/);
   assert.ok((await clientSdk.listTools()).tools.some(tool=>tool.name==='study_search_map_nodes'));
   assert.equal(s.writes,1,'Connection initialization and tool discovery have no write side effects');
  }finally{await clientSdk.close();}
 }finally{await s.cleanup();}
});

test('study map requires independent scopes and the signed broker can only propose',async()=>{
 const s=await setup();try{
  const read={name:'study_get_map_context',arguments:{mapId:A,coach:true}};
  const propose={name:'study_propose_map_changes',arguments:{mapId:A,operationKey:A,expectedDraftRevision:0,changes:[{id:B,kind:'ADD',baseVersion:0,title:'Synthetic topic'}]}};
  const obtain=async scope=>{
   const {body:client,status}=await s.register(undefined,scope);assert.equal(status,201);
   const flow=await s.flow(client,A,{scope});
   const t=await s.token(client,flow.callback.searchParams.get('code'),flow.verifier);
   assert.equal(t.status,200);return t.body.access_token;
  };
  const invoke=async(token,operation)=>(await (await s.mcp(token,'tools/call',operation)).json()).result;
  const old=await obtain('orbit:read orbit:read:study orbit:write:study');
  assert.equal((await invoke(old,read)).isError,true);
  assert.equal((await invoke(old,propose)).isError,true);
  const readOnly=await obtain('orbit:read orbit:read:study-map');
  assert.ok(!(await invoke(readOnly,read)).isError);
  const search={name:'study_search_map_nodes',arguments:{query:'Synthetic topic'}};
  assert.equal((await invoke(old,search)).isError,true);
  assert.deepEqual(JSON.parse((await invoke(readOnly,search)).content[0].text).items,[]);
  assert.equal((await invoke(readOnly,propose)).isError,true);
  const both=await obtain('orbit:read orbit:read:study-map orbit:propose:study-map');
  const result=await invoke(both,propose);
  assert.ok(!result.isError);
  assert.equal(JSON.parse(result.content[0].text).reviewUrl,'https://kafka-sys.life/study/map?draft='+A);
  assert.equal((await invoke(both,{name:'study_apply_map_draft',arguments:{draftId:A}})).isError,true);
  assert.equal(s.writes,1);
 }finally{await s.cleanup();}
});

test('study map resource advertises only map tools and binds consent to its own audience',async()=>{
 const s=await setup();try{
  const resource=s.config.resource+'/study-map';
  const protectedMetadata=await (await fetch(s.issuer+'/.well-known/oauth-protected-resource/mcp/study-map')).json();
  assert.equal(protectedMetadata.resource,resource);
  assert.deepEqual(protectedMetadata.scopes_supported,['orbit:read','orbit:read:study-map','orbit:propose:study-map']);
  const anon=await fetch(resource,{method:'POST'});
  assert.equal(anon.status,401);
  assert.match(anon.headers.get('www-authenticate'),/oauth-protected-resource\/mcp\/study-map", scope="orbit:read orbit:read:study-map"$/);
  const scope='orbit:read orbit:read:study-map orbit:propose:study-map';
  const {body:client,status}=await s.register(undefined,scope);assert.equal(status,201);
  const flow=await s.flow(client,A,{scope,resource});
  const t=await s.token(client,flow.callback.searchParams.get('code'),flow.verifier,{resource});assert.equal(t.status,200);
  const token=t.body.access_token;
  assert.equal((await s.mcp(token)).status,401,'An isolated map grant cannot use the main POS MCP route');
  const listed=(await (await s.mcp(token,'tools/list',{},resource)).json()).result.tools;
  assert.deepEqual(listed.map(t=>t.name),['study_get_map_context','study_search_map_nodes','study_propose_map_changes']);
  const invalid=(await (await s.mcp(token,'tools/call',{name:'get_diet_context',arguments:{}},resource)).json()).result;
  assert.equal(invalid.isError,true);
  const context=(await (await s.mcp(token,'tools/call',{name:'study_get_map_context',arguments:{mapId:A,coach:true}},resource)).json()).result;
  assert.ok(!context.isError);
  const foreign=(await (await s.mcp(token,'tools/call',{name:'study_apply_map_draft',arguments:{draftId:A}},resource)).json()).result;
  assert.equal(foreign.isError,true);
  assert.equal(s.reads,1);
  assert.equal(s.writes,0);
 }finally{await s.cleanup();}
});

test('separate diary scopes require fresh explicit consent and signed request entitlement',async()=>{
 const s=await setup();try{
  const {body:oldClient}=await s.register();const oldFlow=await s.flow(oldClient,A);const old=await s.token(oldClient,oldFlow.callback.searchParams.get('code'),oldFlow.verifier);
  for(const name of ['naver_diary_archive_summary','naver_diary_create_post']){const args=name.endsWith('create_post')?{requestId:A,title:'SYNTHETIC',bodyText:'synthetic only',fidelityStatus:'COMPLETE_OWNER_SUPPLIED'}:{};const denied=await s.mcp(old.body.access_token,'tools/call',{name,arguments:args});assert.equal((await denied.json()).result.isError,true);}
  assert.equal(s.reads,0);assert.equal(s.writes,0);
  const scope='orbit:read orbit:read:diary orbit:write:diary';const {body:client,status}=await s.register(undefined,scope);assert.equal(status,201);
  const flow=await s.flow(client,A,{scope});const session=await s.token(client,flow.callback.searchParams.get('code'),flow.verifier);assert.equal(session.status,200);
  const clientSdk=new Client({name:'Synthetic diary scope QA',version:'1'});
  try{await clientSdk.connect(new StreamableHTTPClientTransport(new URL(s.config.resource),{requestInit:{headers:{Authorization:'Bearer '+session.body.access_token}}}));
   const read=await clientSdk.callTool({name:'naver_diary_archive_summary',arguments:{}});assert.ok(!read.isError);
   const created=await clientSdk.callTool({name:'naver_diary_create_post',arguments:{requestId:A,title:'SYNTHETIC',bodyText:'full\r\nsynthetic only',fidelityStatus:'COMPLETE_OWNER_SUPPLIED'}});assert.ok(!created.isError);assert.equal(s.writes,1);
   const money=await clientSdk.callTool({name:'money_set_category_color',arguments:{requestId:A,id:A,expectedVersion:1,color:'#112233'}});assert.equal(money.isError,true);
  }finally{await clientSdk.close();}
 }finally{await s.cleanup();}
});

test('OAuth discovery, exact redirects, PKCE and consent errors fail closed',async()=>{
 const s=await setup();try{
  const resource=await fetch(s.config.resource,{method:'POST'});assert.ok(resource.status===401&&resource.headers.get('www-authenticate')?.includes('resource_metadata'));
  assert.match(resource.headers.get('www-authenticate'),/, scope="orbit:read orbit:read:diary"$/,'Challenge requests baseline read plus diary read only, never write scopes');
  {const scope='orbit:read orbit:read:diary',{body:web}=await s.register('https://claude.ai/api/mcp/auth_callback',scope);
   const page=await s.flow(web,A,{scope,decision:'deny'});assert.equal(page.callback?.searchParams.get('error'),'access_denied','Owner can decline the diary-inclusive request');
   const ok=await s.flow(web,A,{scope});const t=await s.token(web,ok.callback.searchParams.get('code'),ok.verifier);assert.equal(t.status,200);
   const summary=await (await s.mcp(t.body.access_token,'tools/call',{name:'naver_diary_archive_summary',arguments:{}})).json();assert.ok(!summary.result.isError,'Challenge-scope grant reads the diary');
   const write=await (await s.mcp(t.body.access_token,'tools/call',{name:'naver_diary_create_post',arguments:{requestId:A,title:'SYNTHETIC',bodyText:'synthetic only',fidelityStatus:'COMPLETE_OWNER_SUPPLIED'}})).json();assert.equal(write.result.isError,true,'Diary write still needs its own consent');}
  const rm=await (await fetch(s.issuer+'/.well-known/oauth-protected-resource/mcp')).json();assert.ok(rm.resource===s.config.resource&&rm.scopes_supported[0]==='orbit:read');
  const discovery=await (await fetch(s.issuer+'/.well-known/oauth-authorization-server')).json();assert.ok(discovery.issuer===s.issuer&&discovery.code_challenge_methods_supported.includes('S256')&&discovery.registration_endpoint);
  const bad=await s.register('https://evil.example/callback');assert.ok(bad.status===400);
  const {body:client,status}=await s.register();assert.ok(status===201);
  const plain=await s.flow(client,A,{method:'plain'});assert.ok(plain.callback?.searchParams.get('error'));
  const denied=await s.flow(client,A,{decision:'deny'});assert.ok(denied.callback?.searchParams.get('error')==='access_denied');
  const csrf=await s.flow(client,A,{tamperCsrf:true});assert.ok(csrf.response?.status===400);
  const origin=await s.flow(client,A,{origin:'https://evil.example'});assert.ok(origin.response?.status===400);
  const wrongResource=await s.flow(client,A,{resource:'https://wrong.example/mcp'});assert.ok(wrongResource.callback?.searchParams.get('error'));
  const scope=await s.flow(client,A,{scope:'orbit:write'});assert.ok(scope.callback?.searchParams.get('error'));
  const ok=await s.flow(client);assert.ok(ok.callback?.searchParams.get('code'));
  const wrong=await s.token(client,ok.callback.searchParams.get('code'),opaque());assert.ok(wrong.status===400);
 }finally{await s.cleanup();}
});

test('Claude web hosted callback and Claude Code native loopback register exactly and complete OAuth',async()=>{
 const s=await setup();try{
  const raw=body=>fetch(s.issuer+'/reg',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({client_name:'Synthetic Claude',grant_types:['authorization_code','refresh_token'],response_types:['code'],token_endpoint_auth_method:'none',...body})});
  const csp=(await fetch(s.issuer+'/.well-known/oauth-protected-resource/mcp')).headers.get('content-security-policy');
  assert.match(csp,/form-action 'self' https:\/\/chatgpt\.com https:\/\/claude\.ai http:\/\/localhost:\* http:\/\/127\.0\.0\.1:\*;/);
  assert.equal((await raw({redirect_uris:['http://localhost:33418/callback'],token_endpoint_auth_method:'client_secret_post'})).status,400,'Confidential loopback client rejected');
  assert.equal((await raw({redirect_uris:['http://localhost:33418/callback','https://claude.ai/api/mcp/auth_callback']})).status,400,'Loopback cannot be mixed with hosted callbacks');
  assert.equal((await raw({redirect_uris:['https://claude.ai/api/mcp/auth_callback/']})).status,400);
  assert.equal((await raw({redirect_uris:['https://claude.ai.evil.example/api/mcp/auth_callback']})).status,400);
  const total=21+moneyTools.length+diaryTools.length+queueTools.length+studyTools.length;
  for(const redirect of ['https://claude.ai/api/mcp/auth_callback','http://localhost:33418/callback']){
   const {body:client,status}=await s.register(redirect);assert.equal(status,201,redirect);
   const other=await s.flow({...client,redirect_uris:[redirect.replace('33418','33419').replace('auth_callback','auth_callbackx')]});assert.ok(!other.callback?.searchParams.get('code'),'Unregistered redirect never receives a code');
   const flow=await s.flow(client,A);const code=flow.callback?.searchParams.get('code');assert.ok(code,redirect);
   const session=await s.token(client,code,flow.verifier);assert.equal(session.status,200);assert.ok(session.body.refresh_token);
   const list=await (await s.mcp(session.body.access_token)).json();assert.equal(list.result.tools.length,total);
   const denied=await (await s.mcp(session.body.access_token,'tools/call',{name:'naver_diary_archive_summary',arguments:{}})).json();assert.equal(denied.result.isError,true);
   const refresh=await fetch(s.issuer+'/token',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({grant_type:'refresh_token',client_id:client.client_id,refresh_token:session.body.refresh_token,resource:s.config.resource})});
   const rotated=await refresh.json();assert.equal(refresh.status,200);assert.notEqual(rotated.refresh_token,session.body.refresh_token);
   const revoke=await fetch(s.issuer+'/token/revocation',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({client_id:client.client_id,token:rotated.refresh_token,token_type_hint:'refresh_token'})});assert.equal(revoke.status,200);
   assert.equal((await s.mcp(rotated.access_token)).status,401,'Revoked grant rejects its access token');
  }
 }finally{await s.cleanup();}
});

test('real OAuth code exchange and SDK Streamable HTTP isolate all 21 tools and rotate refresh',async()=>{
 const s=await setup();try{
  const {body:client}=await s.register();
  const a=await s.flow(client,A),b=await s.flow(client,B);
  const ta=await s.token(client,a.callback.searchParams.get('code'),a.verifier),tb=await s.token(client,b.callback.searchParams.get('code'),b.verifier);
  assert.ok(ta.status===200&&tb.status===200&&ta.body.refresh_token&&tb.body.refresh_token);
  const verified=await jwtVerify(ta.body.access_token,createLocalJWKSet({keys:[s.publicKey]}),{issuer:s.issuer,audience:s.config.resource,algorithms:['ES256'],typ:'at+jwt',requiredClaims:['sub','exp','iat','client_id','orbit_grant']});
  const grant=await s.provider.Grant.find(verified.payload.orbit_grant);
  assert.ok(grant&&grant.accountId===A&&grant.clientId===client.client_id,'Synthetic grant is present and bound');
  for(const tool of ['', 'get_diet_context']){
   const env={...process.env,ORBIT_QA_MCP_URL:s.config.resource,ORBIT_QA_MCP_TOKEN:ta.body.access_token,ORBIT_QA_TOOL:tool};
   const run=await promisify(execFile)(process.execPath,[fileURLToPath(new URL('../../../qa/orbit-mcp-inspector.mjs',import.meta.url))],{env,timeout:30000,windowsHide:true});
   const inspected=JSON.parse(run.stdout);assert.ok(inspected.status==='PASS'&&(tool?inspected.toolResponseJson:inspected.toolCount===21+moneyTools.length+diaryTools.length+queueTools.length+studyTools.length),'MCP Inspector verified synthetic streamable HTTP: '+JSON.stringify(inspected));
  }
  for(const [session,owner]of [[ta,A],[tb,B]]){
   const client=new Client({name:'ORBIT synthetic integration',version:'1.0.0'});
   await client.connect(new StreamableHTTPClientTransport(new URL(s.config.resource),{requestInit:{headers:{Authorization:'Bearer '+session.body.access_token}}}));
   const list=await client.listTools();assert.equal(list.tools.length,21+moneyTools.length+diaryTools.length+queueTools.length+studyTools.length);
   for(const tool of list.tools.filter(t=>t.name.startsWith('get_'))){const result=await client.callTool({name:tool.name,arguments:{}});assert.ok(!result.isError&&JSON.parse(result.content[0].text).data[0].syntheticOwner===owner);}
   const before=s.reads;const bad=await client.callTool({name:'get_diet_context',arguments:{userId:B}});assert.ok(bad.isError&&s.reads===before);
   await client.close();
  }
  const current=s.store.get('Upstream',A);current.expires=0;s.store.put('Upstream',A,current,300);
  await Promise.all([s.upstream.token(A),s.upstream.token(A)]);assert.ok(s.refreshCount===1);
  const rotate=await fetch(s.issuer+'/token',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({grant_type:'refresh_token',client_id:client.client_id,refresh_token:ta.body.refresh_token,resource:s.config.resource})});
  const rt=await rotate.json();assert.ok(rotate.status===200&&rt.refresh_token!==ta.body.refresh_token);
  const reuse=await fetch(s.issuer+'/token',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({grant_type:'refresh_token',client_id:client.client_id,refresh_token:ta.body.refresh_token,resource:s.config.resource})});
  assert.ok(reuse.status===400);
  const rejected=await s.mcp(rt.access_token);assert.ok(rejected.status===401);
  const other=await s.mcp(tb.body.access_token);assert.ok(other.status===200);
  const wrongClient=await s.register();
  const crossClient=await fetch(s.issuer+'/token',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({grant_type:'refresh_token',client_id:wrongClient.body.client_id,refresh_token:tb.body.refresh_token,resource:s.config.resource})});
  assert.ok(crossClient.status===400);
  const replay=await s.token(client,b.callback.searchParams.get('code'),b.verifier);assert.ok(replay.status===400);
  assert.ok((await s.mcp(tb.body.access_token)).status===401);
 }finally{await s.cleanup();}
});

test('MCP rejects foreign issuer audience expired tokens scope and revoked grants',async()=>{
 const s=await setup();try{
  const {body:client}=await s.register(),f=await s.flow(client,A),t=await s.token(client,f.callback.searchParams.get('code'),f.verifier);
  assert.ok((await s.mcp(t.body.access_token)).status===200);
  const claims=JSON.parse(Buffer.from(t.body.access_token.split('.')[1],'base64url').toString()),jwk=s.store.get('Key','signing');
  const {importJWK}=await import('jose'),key=await importJWK(jwk,'ES256');
  for(const edit of [{iss:'https://foreign.example'},{aud:'https://foreign.example/mcp'},{exp:1},{sub:B},{scope:'orbit:write'},{orbit_grant:'unknown'}]){
   const token=await new SignJWT({...claims,...edit}).setProtectedHeader({alg:'ES256',kid:jwk.kid,typ:'at+jwt'}).sign(key);
   const r=await s.mcp(token);assert.ok(r.status===401||r.status===403);
  }
  const method=await fetch(s.config.resource,{method:'DELETE',headers:{Authorization:'Bearer '+t.body.access_token}});assert.ok(method.status===405);
  const origin=await fetch(s.config.resource,{method:'POST',headers:{Origin:'https://evil.example',Authorization:'Bearer '+t.body.access_token}});assert.ok(origin.status===403);
 }finally{await s.cleanup();}
});

test('OpenAI OIDC defaults interoperate without broadening the resource scope',async()=>{
 const s=await setup();try{
  const {body:client,status}=await s.register(undefined,'orbit:read openid');assert.ok(status===201);
  const f=await s.flow(client,A,{scope:'openid orbit:read'}),t=await s.token(client,f.callback.searchParams.get('code'),f.verifier);
  assert.ok(t.status===200&&t.body.id_token&&t.body.refresh_token);
  const keys=createLocalJWKSet({keys:[s.publicKey]});
  const id=await jwtVerify(t.body.id_token,keys,{issuer:s.issuer,audience:client.client_id,algorithms:['ES256']});
  const access=await jwtVerify(t.body.access_token,keys,{issuer:s.issuer,audience:s.config.resource,algorithms:['ES256'],typ:'at+jwt'});
  assert.ok(id.payload.sub===A&&access.payload.scope==='orbit:read');
  assert.ok((await s.mcp(t.body.access_token)).status===200);
  assert.ok((await s.mcp(t.body.id_token)).status===401);
 }finally{await s.cleanup();}
});

test('WORK QUEUE real OAuth and MCP transport require fresh scope, owner binding and preserve MONEY',async()=>{
 const s=await setup();try{
  const {body:readClient}=await s.register(),readFlow=await s.flow(readClient),read=await s.token(readClient,readFlow.callback.searchParams.get('code'),readFlow.verifier);
  const before=s.writes,args={requestId:A,title:'Synthetic queue entry'};
  const denied=await(await s.mcp(read.body.access_token,'tools/call',{name:'work_queue_create_item',arguments:args})).json();assert.equal(denied.result.isError,true);assert.ok(denied.result._meta['mcp/www_authenticate'][0].includes('orbit:write:work-queue'));assert.equal(s.writes,before);
  const scope='orbit:read orbit:write:work-queue',{body:client}=await s.register(undefined,scope);
  for(const owner of [A,B]){
   const f=await s.flow(client,owner,{scope}),session=await s.token(client,f.callback.searchParams.get('code'),f.verifier);assert.equal(session.status,200);
   const sdk=new Client({name:'Queue synthetic transport QA',version:'1'});try{
    await sdk.connect(new StreamableHTTPClientTransport(new URL(s.config.resource),{requestInit:{headers:{Authorization:'Bearer '+session.body.access_token}}}));
    const list=await sdk.listTools();assert.equal(list.tools.filter(t=>t.name.startsWith('work_queue_')).length,15);assert.ok(list.tools.some(t=>t.name==='money_set_category_color'));
    const stage=await sdk.callTool({name:'work_queue_observe',arguments:{requestId:B,title:'Reading',fact:'Plan filters',phase:'START'},_meta:{'openai/session':'private-synthetic-room'}});
    assert.ok(!stage.isError);assert.equal(JSON.parse(stage.content[0].text).data[0].syntheticOwner,owner);
    assert.ok(!JSON.stringify(stage).includes('private-synthetic-room'));
    const stagedWrites=s.writes;
    const orphan=await sdk.callTool({name:'work_queue_observe',arguments:{requestId:A,title:'Handoff',fact:'Pack filters',phase:'START',handoffMode:'ZIP'}});
    assert.equal(orphan.isError,true);
    assert.match(orphan.content[0].text,/^HANDOFF_GOAL_REQUIRED:/);
    assert.equal(s.writes,stagedWrites);
    const summary=await sdk.callTool({name:'work_queue_get_summary',arguments:{}});assert.equal(JSON.parse(summary.content[0].text).data[0].syntheticOwner,owner);
    const written=await sdk.callTool({name:'work_queue_create_item',arguments:args});assert.ok(!written.isError);assert.equal(JSON.parse(written.content[0].text).data[0].syntheticOwner,owner);
    const invalid=await sdk.callTool({name:'work_queue_create_item',arguments:{...args,ownerId:A}});assert.equal(invalid.isError,true);
   }finally{await sdk.close();}
  }
  assert.equal(s.writes,before+4); // two owners, one observation and one manual write each
  const escalation=await fetch(s.issuer+'/token',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({grant_type:'refresh_token',client_id:readClient.client_id,refresh_token:read.body.refresh_token,resource:s.config.resource,scope})});assert.notEqual(escalation.status,200);
 }finally{await s.cleanup();}
});

test('separate MONEY consent, signed request binding, read-grant denial, rotation and revocation',async()=>{
 const s=await setup();try{
  const {body:readClient}=await s.register(),readFlow=await s.flow(readClient),read=await s.token(readClient,readFlow.callback.searchParams.get('code'),readFlow.verifier);
  const args={requestId:A,categoryId:B,color:'#123456',expectedColor:'#ffffff',expectedVersion:0};
  const denied=await s.mcp(read.body.access_token,'tools/call',{name:'money_set_category_color',arguments:args});
  assert.equal((await denied.json()).result.isError,true);assert.equal(s.writes,0);
  const {body:writeClient,status}=await s.register(undefined,'orbit:read orbit:write:money');assert.equal(status,201);
  const writeFlow=await s.flow(writeClient,A,{scope:'orbit:read orbit:write:money'}),write=await s.token(writeClient,writeFlow.callback.searchParams.get('code'),writeFlow.verifier);assert.equal(write.status,200);
  const claims=await jwtVerify(write.body.access_token,createLocalJWKSet({keys:[s.publicKey]}),{issuer:s.issuer,audience:s.config.resource});assert.ok(claims.payload.scope.split(' ').includes('orbit:write:money'));
  const client=new Client({name:'MONEY explicit-consent synthetic',version:'1'});try{
   await client.connect(new StreamableHTTPClientTransport(new URL(s.config.resource),{requestInit:{headers:{Authorization:'Bearer '+write.body.access_token}}}));
   const tools=await client.listTools();const color=tools.tools.find(t=>t.name==='money_set_category_color');assert.equal(color.annotations.readOnlyHint,false);assert.deepEqual(color._meta.securitySchemes[0].scopes,['orbit:read','orbit:write:money']);
   const result=await client.callTool({name:'money_set_category_color',arguments:args});assert.ok(!result.isError);assert.equal(s.writes,1);
   const invalid=await client.callTool({name:'money_set_category_color',arguments:{...args,ownerId:B}});assert.equal(invalid.isError,true);assert.equal(s.writes,1);
  }finally{await client.close();}
  const refreshed=await fetch(s.issuer+'/token',{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams({grant_type:'refresh_token',client_id:readClient.client_id,refresh_token:read.body.refresh_token,resource:s.config.resource,scope:'orbit:read orbit:write:money'})});assert.notEqual(refreshed.status,200);
  await (await s.provider.Grant.find(claims.payload.orbit_grant)).destroy();assert.equal((await s.mcp(write.body.access_token)).status,401);
 }finally{await s.cleanup();}
});


test('WORK QUEUE V4 SDK projects the real isolated Spring/PostgreSQL card', {
 skip: !process.env.WQ_V4_E2E_ITEM,
}, async()=>{
 const origin=process.env.WQ_V4_E2E_API;
 assert.match(origin,/^http:\/\/127\.0\.0\.1:14391$/);
 const id=process.env.WQ_V4_E2E_ITEM;
 assert.match(id,/^[a-f0-9-]{36}$/);
 const s=await setup(origin);
 try{
  const {body:registration}=await s.register();
  const flow=await s.flow(registration,A);
  const session=await s.token(registration,flow.callback.searchParams.get('code'),flow.verifier);
  assert.equal(session.status,200);
  const client=new Client({name:'V4 loopback PostgreSQL acceptance',version:'1'});
  try{
   await client.connect(new StreamableHTTPClientTransport(new URL(s.config.resource),{
    requestInit:{headers:{Authorization:'Bearer '+session.body.access_token}},
   }));
   const names=(await client.listTools()).tools.map(t=>t.name);
   assert.ok(names.includes('work_queue_get_item')&&names.includes('work_queue_list'));
   const item=await client.callTool({name:'work_queue_get_item',arguments:{id}});
   assert.ok(!item.isError,item.content?.[0]?.text);
   const detail=JSON.parse(item.content[0].text).data;
   const rest=await(await fetch(origin+'/api/workflow/attention/items/'+id)).json();
   assert.equal(detail.createdAt,rest.createdAt);
   assert.deepEqual(detail.content,rest.content);
   const list=await client.callTool({name:'work_queue_list',arguments:{q:'날짜 검증기'}});
   assert.ok(!list.isError,list.content?.[0]?.text);
   const cards=JSON.parse(list.content[0].text).data.items.filter(row=>row.id===id);
   assert.equal(cards.length,1);
   assert.equal(cards[0].content.contentRevision,detail.content.contentRevision);
   assert.equal(detail.content.quality,'REPORTED');
   console.log(JSON.stringify({mcpItem:detail,listPreview:cards[0].content}));
  } finally{await client.close();}
 } finally{await s.cleanup();}
});
test('work queue phase one exposes only explicit registration and receipt on the configured origin',async()=>{
 const s=await setup(undefined,true);
 try {
  const scope='orbit:read orbit:write:work-queue';
  const {body:client}=await s.register(undefined,scope);
  const flow=await s.flow(client,A,{scope});
  const session=await s.token(client,flow.callback.searchParams.get('code'),flow.verifier);
  const sdk=new Client({name:'Work queue phase one QA',version:'1'});
  try {
   await sdk.connect(new StreamableHTTPClientTransport(new URL(s.config.resource),{requestInit:{headers:{Authorization:'Bearer '+session.body.access_token}}}));
   const list=await sdk.listTools();
   assert.deepEqual(list.tools.filter(tool=>tool.name.startsWith('work_queue_')).map(tool=>tool.name).sort(),
     ['work_queue_get_operation','work_queue_observe']);
   const before=s.writes,input={requestId:B,phase:'START',title:'Synthetic',fact:'Fixture report'};
   const denied=await sdk.callTool({name:'work_queue_observe',arguments:input});
   assert.equal(denied.isError,true);
   assert.equal(s.writes,before);
   const accepted=await sdk.callTool({name:'work_queue_observe',arguments:{...input,explicitRegistration:true},
     _meta:{'openai/session':'temporary-host-session'}});
   assert.equal(accepted.isError,undefined);
   assert.equal(s.writes,before+1);
  } finally { await sdk.close(); }
 } finally { await s.cleanup(); }
});
