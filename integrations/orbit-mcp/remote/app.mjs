import {implementationHandoff} from '../goal-handoff.mjs';
import express from 'express';
import Provider,{errors} from 'oidc-provider';
import {exportJWK,generateKeyPair,createLocalJWKSet,jwtVerify,importJWK,SignJWT} from 'jose';
import {createHmac,createHash} from 'node:crypto';
import {Server} from '@modelcontextprotocol/sdk/server/index.js';
import {StreamableHTTPServerTransport} from '@modelcontextprotocol/sdk/server/streamableHttp.js';
import {ListToolsRequestSchema,CallToolRequestSchema} from '@modelcontextprotocol/sdk/types.js';
import {tools,call,validate} from '../server.mjs';
import {moneyTools,definition,validateMoney,callMoney,MONEY_READ,MONEY_WRITE} from '../money-tools.mjs';
import {studyTools,studyDefinition,validateStudy,callStudy,isStudyError,studyLearningInstructions,STUDY_READ,STUDY_WRITE,STUDY_LOG_WRITE,STUDY_MAP_READ,STUDY_MAP_PROPOSE} from '../study-tools.mjs';
import {diaryTools,diaryDefinition,validateDiary,callDiary,DIARY_READ,DIARY_WRITE} from '../diary-tools.mjs';
import {queueTools,queueDefinition,validateQueue,callQueue,QUEUE_WRITE} from '../work-queue-tools.mjs';
import {Store} from './store.mjs';
import {Upstream,uuid,opaque,equal} from './upstream.mjs';
import {redirectAllowed,nativeLoopbackRedirect} from './config.mjs';
import {contextDefinition,contextTools,validateContext,searchTeam,sendConsent,READ_CONTEXT,INDEX_CONSENT} from './study-context.mjs';

const escape=s=>String(s??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const html=(title,body)=>'<!doctype html><html lang="ko"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>'+escape(title)+'</title><body><main><h1>'+escape(title)+'</h1>'+body+'</main></body></html>';
export async function createApp(config,{store,upstream,fetcher=fetch}={}){
 store??=new Store(config.storeFile,config.masterKey);
 let jwk=store.get('Key','signing');
 if(!jwk){const {privateKey}=await generateKeyPair('ES256',{extractable:true});jwk={...await exportJWK(privateKey),kid:opaque(),use:'sig',alg:'ES256'};store.put('Key','signing',jwk);}
 const publicKey={...jwk};delete publicKey.d;const verifier=createLocalJWKSet({keys:[publicKey]});
 const signingKey=await importJWK(jwk,'ES256');
 const allTools=[...tools,...moneyTools,...diaryTools,...queueTools,...studyTools],scopes=new Set([MONEY_READ,MONEY_WRITE,DIARY_READ,DIARY_WRITE,QUEUE_WRITE,STUDY_READ,STUDY_WRITE,STUDY_LOG_WRITE,STUDY_MAP_READ,STUDY_MAP_PROPOSE]);
 const mapTools=studyTools.filter(tool=>studyDefinition(tool.name)?.map);
 const mapPath='/mcp/study-map',mapResource=config.issuer+mapPath;
 const mapScopes=new Set([MONEY_READ,STUDY_MAP_READ,STUDY_MAP_PROPOSE]);
 const resources=new Map([[config.resource,scopes],[mapResource,mapScopes]]);
 const metadataPath='/.well-known/oauth-protected-resource/mcp',mapMetadataPath='/.well-known/oauth-protected-resource'+mapPath;
 const contextPath='/mcp/study-context',contextResource=config.issuer+contextPath;
 const consentPath='/mcp/study-index-consent',consentResource=config.issuer+consentPath;
 const contextMetadataPath='/.well-known/oauth-protected-resource'+contextPath;
 const consentMetadataPath='/.well-known/oauth-protected-resource'+consentPath;
 const contextScopes=new Set([MONEY_READ,READ_CONTEXT]);
 const consentScopes=new Set([MONEY_READ,INDEX_CONSENT]);
 const providerScopes=new Set(scopes);
 if(config.studyContext){
  resources.set(contextResource,contextScopes);
  resources.set(consentResource,consentScopes);
  for(const scope of [READ_CONTEXT,INDEX_CONSENT])providerScopes.add(scope);
 }
 const mcpPaths=config.studyContext?['/mcp',mapPath,contextPath,consentPath]:['/mcp',mapPath];
 upstream??=new Upstream(config,store,{fetcher});
 const provider=new Provider(config.issuer,{
  adapter:store.adapter(),jwks:{keys:[jwk]},
  cookies:{keys:[createHmac('sha256',config.masterKey).update('orbit-cookie-v1').digest('base64url')],short:{signed:true,httpOnly:true,sameSite:'lax'},long:{signed:true,httpOnly:true,sameSite:'lax'}},
  responseTypes:['code'],scopes:[...providerScopes],subjectTypes:['public'],pkce:{required:()=>true},
  clientAuthMethods:['none','client_secret_basic','client_secret_post'],
  enabledJWA:{idTokenSigningAlgValues:['ES256']},
  clientDefaults:{grant_types:['authorization_code','refresh_token'],response_types:['code'],token_endpoint_auth_method:'none',id_token_signed_response_alg:'ES256'},
  clientBasedCORS:(_ctx,origin)=>origin==='https://chatgpt.com'||config.allowLoopback&&/^http:\/\/(localhost|127\.0\.0\.1):\d+$/.test(origin),
  interactions:{url:()=>'/interaction'},
  features:{
   devInteractions:{enabled:false},registration:{enabled:true,initialAccessToken:false},registrationManagement:{enabled:false},
   clientIdMetadataDocument:{enabled:false},requestObjects:{enabled:false},
   revocation:{enabled:true},userinfo:{enabled:false},rpInitiatedLogout:{enabled:false},pushedAuthorizationRequests:{enabled:false},
   resourceIndicators:{enabled:true,defaultResource:()=>config.resource,useGrantedResource:()=>true,
    getResourceServerInfo:(_ctx,resource)=>{
     const allowed=resources.get(resource);
     if(!allowed)throw new errors.InvalidTarget();
     return {scope:[...allowed].join(' '),audience:resource,accessTokenTTL:300,accessTokenFormat:'jwt',jwt:{sign:{alg:'ES256'}}};
    }}
  },
  extraClientMetadata:{properties:['orbit_policy'],validator:(_ctx,_key,_value,metadata)=>{
   const value=metadata.redirect_uris;
   if(!Array.isArray(value)||value.length<1||value.length>4||value.some(uri=>!redirectAllowed(uri,config.allowLoopback)))throw new errors.InvalidClientMetadata('Unsupported redirect URI');
   if(!['none','client_secret_post','client_secret_basic'].includes(metadata.token_endpoint_auth_method))throw new errors.InvalidClientMetadata('Unsupported authentication method');
   if(value.some(nativeLoopbackRedirect)&&(metadata.token_endpoint_auth_method!=='none'||!value.every(nativeLoopbackRedirect)))throw new errors.InvalidClientMetadata('Loopback redirects require a public native client');
   if(!metadata.grant_types.includes('authorization_code')||metadata.grant_types.some(v=>!['authorization_code','refresh_token'].includes(v)))throw new errors.InvalidClientMetadata('Unsupported grant');
   if(metadata.scope&&metadata.scope.split(' ').some(v=>!providerScopes.has(v)&&v!=='openid'))throw new errors.InvalidClientMetadata('Unsupported scope');
   for(const key of ['jwks_uri','jwks','sector_identifier_uri','request_uris','initiate_login_uri'])if(metadata[key]!==undefined)throw new errors.InvalidClientMetadata('Unsupported remote metadata');
  }},
  findAccount:async(_ctx,id)=>uuid.test(id)&&store.get('Upstream',id)?{accountId:id,claims:async()=>({sub:id})}:undefined,
  extraTokenClaims:(_ctx,token)=>({orbit_grant:token.grantId}),
  issueRefreshToken:(_ctx,client,source)=>client.grantTypeAllowed('refresh_token')&&source.scopes.has('orbit:read'),
  expiresWithSession:()=>false,rotateRefreshToken:()=>true,
  ttl:{AccessToken:300,IdToken:300,AuthorizationCode:60,RefreshToken:30*86400,Grant:30*86400,Session:8*3600,Interaction:600},
  renderError:async(ctx,out)=>{ctx.type='html';ctx.body=html('ORBIT 연결을 완료하지 못했습니다','<p>요청이 만료되었거나 허용되지 않았습니다. 연결 화면에서 다시 시작하세요.</p>');}
 });
 provider.proxy=true;
 // Keep personal claims, authorization parameters and request bodies out of logs.
 provider.on('server_error',()=>{});
 const app=express();app.disable('x-powered-by');app.set('trust proxy',1);
 const limits=new Map();
 function limited(key,max,seconds){
  const now=Date.now();let item=limits.get(key);
  if(!item||item.until<now){item={until:now+seconds*1000,count:0};limits.set(key,item);}
  if(limits.size>10000)for(const[k,v]of limits)if(v.until<now)limits.delete(k);
  if(limits.size>10000||++item.count>max)return true;return false;
 }
 app.use((req,res,next)=>{
  res.set({'Cache-Control':'private, no-store','Pragma':'no-cache','Referrer-Policy':'no-referrer','X-Content-Type-Options':'nosniff','X-Frame-Options':'DENY','Content-Security-Policy':"default-src 'none'; form-action 'self' https://chatgpt.com https://claude.ai http://localhost:* http://127.0.0.1:*; frame-ancestors 'none'; base-uri 'none'; style-src 'none'","Strict-Transport-Security":'max-age=31536000'});
  if(req.method==='GET'&&req.path==='/health')return res.json({status:'ok',service:'orbit-pos-mcp',tools:allTools.length,legacyReadTools:20,schemaVersion:'orbit-money-v1'});
  if(req.headers.host!==new URL(config.issuer).host)return res.status(400).json({error:'invalid_request'});
  if(!config.allowLoopback&&!req.secure)return res.status(400).json({error:'https_required'});
  if(req.headers['content-length']&&Number(req.headers['content-length'])>65536)return res.status(413).end();
  if(req.path==='/reg'&&(store.count('Client')>=256||limited('reg:'+req.ip,10,3600)))return res.status(429).json({error:'temporarily_unavailable'});
  if(req.path!=='/health'&&limited('all:'+req.ip,180,60))return res.status(429).set('Retry-After','60').json({error:'temporarily_unavailable'});
  next();
 });
 const resourceMetadata={resource:config.resource,authorization_servers:[config.issuer],scopes_supported:[...scopes],bearer_methods_supported:['header'],resource_name:'ORBIT POS private archive and operating console'};
 app.get(['/.well-known/oauth-protected-resource',metadataPath],(_req,res)=>res.set('Access-Control-Allow-Origin','*').json(resourceMetadata));
 app.get(mapMetadataPath,(_req,res)=>res.set('Access-Control-Allow-Origin','*').json({
  ...resourceMetadata,resource:mapResource,scopes_supported:[...mapScopes],resource_name:'ORBIT POS Study Map',
 }));
 if(config.studyContext){
  app.get(contextMetadataPath,(_req,res)=>res.set('Access-Control-Allow-Origin','*').json({
   ...resourceMetadata,resource:contextResource,scopes_supported:[...contextScopes],resource_name:'ORBIT Study Context',
  }));
  app.get(consentMetadataPath,(_req,res)=>res.set('Access-Control-Allow-Origin','*').json({
   ...resourceMetadata,resource:consentResource,scopes_supported:[...consentScopes],resource_name:'ORBIT Study Index Consent',
  }));
 }
 // Owner decision 2026-11-21: new connections request baseline read plus private diary read.
 // Clients without a scope picker (Claude web) take this challenge scope; the consent screen
 // still lists the diary warning and every write scope still needs its own fresh consent.
 const authChallenge=(res,status,resource,error)=>{
  const map=resource===mapResource;
  const context=resource===contextResource;
  const consent=resource===consentResource;
  return res.status(status).set('WWW-Authenticate','Bearer resource_metadata="'+config.issuer+(consent?consentMetadataPath:context?contextMetadataPath:map?mapMetadataPath:metadataPath)+'", scope="'+MONEY_READ+' '+(consent?INDEX_CONSENT:context?READ_CONTEXT:map?STUDY_MAP_READ:DIARY_READ)+'"'+(error?', error="'+error+'"':'')).json({error:error||'unauthorized'});
 };
 async function authenticate(req,res,next){
  const resource=req.path===consentPath?consentResource:req.path===contextPath?contextResource:req.path.startsWith(mapPath)?mapResource:config.resource;
  const challenge=(status,error)=>authChallenge(res,status,resource,error);
  try{
   if(req.headers.origin&&req.headers.origin!==config.issuer&&req.headers.origin!=='https://chatgpt.com')return challenge(403,'invalid_request');
   const match=/^Bearer ([A-Za-z0-9._-]+)$/.exec(req.headers.authorization||'');if(!match)return challenge(401);
   const {payload}=await jwtVerify(match[1],verifier,{issuer:config.issuer,audience:resource,algorithms:['ES256'],typ:'at+jwt',requiredClaims:['sub','exp','iat','client_id','orbit_grant'],clockTolerance:0});
   if(!uuid.test(payload.sub))return challenge(401,'invalid_token');
   if([contextResource,consentResource].includes(resource)&&payload.sub!==config.studyContext?.owner)return challenge(403,'insufficient_scope');
   const granted=new Set(typeof payload.scope==='string'?payload.scope.split(' '):[]);
   if(!granted.has(MONEY_READ)||[...granted].some(s=>!resources.get(resource).has(s)))return challenge(403,'insufficient_scope');
   const grant=await provider.Grant.find(payload.orbit_grant);
   if(!grant||grant.accountId!==payload.sub||grant.clientId!==payload.client_id||[...granted].some(s=>!grant.getResourceScope(resource).split(' ').includes(s)))return challenge(401,'invalid_token');
   if(limited('user:'+payload.sub,60,60))return res.status(429).set('Retry-After','60').json({error:'rate_limited'});
   req.orbitUser=payload.sub;req.orbitScopes=granted;req.orbitClaims=payload;req.orbitResource=resource;next();
  }catch{return challenge(401,'invalid_token');}
 }
 app.post(mcpPaths,authenticate,express.json({limit:'64kb',strict:true}),async(req,res)=>{
  const mapOnly=req.orbitResource===mapResource;
  const contextOnly=[contextResource,consentResource].includes(req.orbitResource);
  const contextScope=req.orbitResource===consentResource?INDEX_CONSENT:READ_CONTEXT;
  const visibleTools=config.queuePhaseOne?allTools.filter(tool=>!queueDefinition(tool.name)||['work_queue_observe','work_queue_get_operation'].includes(tool.name)):allTools;
  const server=new Server({name:'orbit-pos-context-v1',version:'1.0.0'},
   {capabilities:{tools:{}},...(mapOnly?{}:{instructions:contextOnly
    ?'For study resumption use study_resume_learning_context. Ask for explicit session and revision consent separately. Do not substitute the ledger for vector search.'
    :studyLearningInstructions})});
  server.setRequestHandler(ListToolsRequestSchema,async()=>({tools:(contextOnly
   ?contextTools.filter(entry=>entry.scope===contextScope&&req.orbitScopes.has(entry.scope)).map(entry=>entry.tool)
   :mapOnly?mapTools:visibleTools).map(tool=>({...tool,securitySchemes:tool.securitySchemes??[{type:'oauth2',scopes:[MONEY_READ]}],_meta:tool._meta??{securitySchemes:[{type:'oauth2',scopes:[MONEY_READ]}]}}))}));
  server.setRequestHandler(CallToolRequestSchema,async({params})=>{
   try{
    const study=studyDefinition(params.name),queue=queueDefinition(params.name),diary=diaryDefinition(params.name),money=definition(params.name),permission=study??queue??diary??money,args={...params.arguments};
    if(contextOnly){
     const action=contextDefinition(params.name);
     if(!action||action.scope!==contextScope)throw Error('FORBIDDEN');
     if(!req.orbitScopes.has(action.scope))return {isError:true,content:[{type:'text',text:'Study consent required: '+action.scope}],_meta:{'mcp/www_authenticate':['Bearer resource_metadata="'+config.issuer+(contextScope===INDEX_CONSENT?consentMetadataPath:contextMetadataPath)+'", error="insufficient_scope", scope="'+MONEY_READ+' '+action.scope+'"']}};
     validateContext(action,args);
     const verifyGrant=async()=>{
      const grant=await provider.Grant.find(req.orbitClaims.orbit_grant);
      if(!grant||grant.accountId!==req.orbitUser||grant.clientId!==req.orbitClaims.client_id||
       !grant.getResourceScope(req.orbitResource).split(' ').includes(action.scope)||
       req.orbitClaims.exp<=Math.floor(Date.now()/1000))throw Error('FORBIDDEN');
     };
     await verifyGrant();
     let result;
     if(action.scope===READ_CONTEXT){
      result=await searchTeam(config.studyContext,req.orbitUser,args.query,fetcher);
     }else{
      const token=await upstream.token(req.orbitUser);
      const digest=value=>createHash('sha256').update(value).digest('hex');
      const proof=async({method,path,body})=>{
       await verifyGrant();
       return new SignJWT({purpose:'orbit-study-index-consent-v1',scope:INDEX_CONSENT,
        upstream_client:config.upstreamClient,upstream_hash:digest(token),
        request_hash:digest(method+'\n'+path+'\n'+body),orbit_grant:req.orbitClaims.orbit_grant,
        client_id:req.orbitClaims.client_id}).setProtectedHeader({alg:'ES256',kid:jwk.kid,typ:'JWT'})
        .setIssuer(config.issuer).setAudience(config.api).setSubject(req.orbitUser)
        .setIssuedAt().setExpirationTime('30s').setJti(opaque()).sign(signingKey);
      };
      result=await sendConsent(config,args,token,proof,fetcher);
     }
     await verifyGrant();
     return {content:[{type:'text',text:JSON.stringify(result)}]};
    }
    if(mapOnly&&!study?.map)throw Error('FORBIDDEN');
    if (config.queuePhaseOne && queue && !visibleTools.some(tool=>tool.name===params.name)) throw Error('FORBIDDEN');
    if(params.name==='work_queue_observe' && config.queuePhaseOne) {
     delete args.conversationId;
     delete args.sourceKey;
     const session=params._meta?.['openai/session'];
     if(typeof session==='string' && session.length>0 && session.length<=512)
       args.sourceKey='chatgpt_'+createHash('sha256').update(session).digest('hex');
     if (['START','LINK'].includes(args.phase) && args.explicitRegistration!==true) throw Error('EXPLICIT_REGISTRATION_REQUIRED');
   }
   if(params.name==='work_queue_observe' && !config.queuePhaseOne && !args.conversationId){
     // This identifier is anonymized. It is neither an authority nor a deep link.
     const session=params._meta?.['openai/session'];
     if(typeof session==='string' && session.length>0 && session.length<=512){
      args.conversationId='anon_'+createHash('sha256').update(session).digest('hex');
     }
    }
    const handoffMode=params.name==='work_queue_observe'?args.handoffMode:undefined;
    if(study)validateStudy(params.name,args);else if(queue)validateQueue(params.name,args);else if(diary)validateDiary(params.name,args);else if(money)validateMoney(params.name,args);else validate(params.name,args);
    if(study&&!req.orbitScopes.has(study.scope))return {isError:true,content:[{type:'text',text:'STUDY consent required: '+study.scope}],_meta:{'mcp/www_authenticate':['Bearer resource_metadata="'+config.issuer+(mapOnly?mapMetadataPath:metadataPath)+'", error="insufficient_scope", scope="'+study.scope+'"']}};
    if(queue&&!req.orbitScopes.has(queue.scope))return {isError:true,content:[{type:'text',text:'FORBIDDEN: Fresh explicit orbit:write:work-queue consent required. Existing grants cannot manage the queue.'}],_meta:{'mcp/www_authenticate':['Bearer resource_metadata="'+config.issuer+'/.well-known/oauth-protected-resource/mcp", error="insufficient_scope", scope="orbit:write:work-queue"']}};
    if(diary&&!req.orbitScopes.has(diary.scope))return {isError:true,content:[{type:'text',text:'FORBIDDEN: Fresh explicit '+diary.scope+' consent required. Existing grants do not include private diary access.'}],_meta:{'mcp/www_authenticate':['Bearer resource_metadata="'+config.issuer+'/.well-known/oauth-protected-resource/mcp", error="insufficient_scope", scope="'+diary.scope+'"']}};
    if(money&&!req.orbitScopes.has(money.scope))return {isError:true,content:[{type:'text',text:'FORBIDDEN: Fresh explicit orbit:write:money consent required. Existing read grants cannot write.'}],_meta:{'mcp/www_authenticate':['Bearer resource_metadata="'+config.issuer+'/.well-known/oauth-protected-resource/mcp", error="insufficient_scope", scope="orbit:write:money"']}};
    const token=await upstream.token(req.orbitUser);
    const proof=async({method,path,body})=>{
     // Grant revocation is checked again immediately before issuing a request-bound entitlement.
     const grant=await provider.Grant.find(req.orbitClaims.orbit_grant);
     if(!grant||grant.accountId!==req.orbitUser||grant.clientId!==req.orbitClaims.client_id||!grant.getResourceScope(req.orbitResource).split(' ').includes(permission.scope))throw Error('FORBIDDEN');
     const hash=v=>createHash('sha256').update(v).digest('hex');
     const audience=queue && config.queueOrigin ? config.queueOrigin : config.api;
     return new SignJWT({purpose:study?.map?'orbit-study-map-v1':study?'orbit-study-v1':queue?'orbit-work-queue-v1':diary?'orbit-diary-v1':'orbit-money-v1',scope:permission.scope,upstream_client:config.upstreamClient,upstream_hash:hash(token),request_hash:hash(method+'\n'+path+'\n'+body),orbit_grant:req.orbitClaims.orbit_grant,client_id:req.orbitClaims.client_id}).setProtectedHeader({alg:'ES256',kid:jwk.kid,typ:'JWT'}).setIssuer(config.issuer).setAudience(audience).setSubject(req.orbitUser).setIssuedAt().setExpirationTime('30s').setJti(opaque()).sign(signingKey);
    };
    if(handoffMode) {
      if (!args.fact?.trim() || /WQ-GOAL/i.test(args.fact)) throw Error('VALIDATION');
      delete args.handoffMode;
    }
    const data=study?await callStudy(params.name,args,{origin:config.api,token,proof,fetcher}):queue?await callQueue(params.name,args,{origin:config.queueOrigin??config.api,configuredQueueOrigin:config.queueOrigin,token,proof,fetcher}):diary?await callDiary(params.name,args,{origin:config.api,token,proof,fetcher}):money?await callMoney(params.name,args,{origin:config.api,token,proof,fetcher}):await call(params.name,args,{origin:config.api,token,fetcher});
    if(handoffMode){
     const {prompt,resource}=implementationHandoff(data.data,handoffMode,args.fact);
     data.data.implementationPrompt=prompt;
     return {content:[{type:'text',text:JSON.stringify(data)},...(resource?[{type:'resource',resource}]:[])]};
    }
    if(params.name==='work_queue_get_summary'&&data.data)data.data.oauthScopes=[...req.orbitScopes];
    if(params.name==='money_get_console_capabilities'&&data.data)data.data.oauthScopes=[...req.orbitScopes];
    return {content:[{type:'text',text:JSON.stringify(data)}]};
   }catch(e){
    if(e.message==='HANDOFF_GOAL_REQUIRED')
     return {isError:true,content:[{type:'text',text:'HANDOFF_GOAL_REQUIRED: No card was changed. Use PROGRESS with the existing goalId. If no verified goalId is available, provide the draft without opening a replacement goal.'}]};
    if(contextOnly){
     const code=['VALIDATION','FORBIDDEN','NOT_FOUND','CONFLICT'].includes(e.message)?e.message:'OUTCOME_UNKNOWN';
     return {isError:true,content:[{type:'text',text:code+': Study context request unavailable.'}]};
    }
    if(params.name?.startsWith('study_')){
     const code=isStudyError(e.message)||['VALIDATION','FORBIDDEN','CONFLICT','RATE_LIMIT'].includes(e.message)?e.message:'OUTCOME_UNKNOWN';
     const recovery=studyDefinition(params.name)?.map
      ?' Check the draft by sourceSessionId (or known draftId) with study_get_map_context. If a proposal must be replayed, keep the original operationKey and body. Do not repeat learning finish.'
      :' Check the original operationKey with study_get_current_learning_session before replay.';
     const hint=code==='OUTCOME_UNKNOWN'?recovery:'';
     return {isError:true,content:[{type:'text',text:code+': STUDY operation unavailable.'+hint}]};
    }
    const category=['VALIDATION','FORBIDDEN','CONFLICT','RATE_LIMIT','OUTCOME_UNKNOWN'].includes(e.message)?e.message:'OUTCOME_UNKNOWN';return {isError:true,content:[{type:'text',text:e.queueResult?JSON.stringify({error:category,result:e.queueResult}):category+': POS operation unavailable. Recover unknown queue writes with work_queue_get_operation and the original requestId; diary uses naver_diary_get_operation; MONEY uses money_get_operation_outcome.'}]};
   }
  });
  const transport=new StreamableHTTPServerTransport({sessionIdGenerator:undefined,enableJsonResponse:true});
  res.on('close',()=>{transport.close().catch(()=>{});server.close().catch(()=>{});});
  try{await server.connect(transport);await transport.handleRequest(req,res,req.body);}
  catch{if(!res.headersSent)res.status(500).json({jsonrpc:'2.0',id:null,error:{code:-32603,message:'MCP request unavailable'}});}
 });
 app.all(mcpPaths,authenticate,(_req,res)=>res.status(405).set('Allow','POST').json({error:'method_not_allowed'}));
 const form=express.urlencoded({extended:false,limit:'8kb',parameterLimit:8});
 app.get('/interaction',async(req,res,next)=>{
  try{
   const d=await provider.interactionDetails(req,res);
   if(d.prompt.name==='login')return res.redirect(303,upstream.authorize(d.uid));
   if(d.prompt.name!=='consent')throw Error('INTERACTION_INVALID');
   const client=await provider.Client.find(d.params.client_id);
   const indicators=[d.params.resource].flat().filter(Boolean);
   const mapOnly=indicators.length===1&&indicators[0]===mapResource;
   const contextOnly=indicators.length===1&&[contextResource,consentResource].includes(indicators[0]);
   if(contextOnly&&d.session.accountId!==config.studyContext?.owner)throw Error('CONSENT_INVALID');
   const requested=new Set(String(d.params.scope??'').split(' ').filter(scope=>
    contextOnly?resources.get(indicators[0])?.has(scope):!mapOnly||mapScopes.has(scope)));
   const csrf=opaque(),write=requested.has(MONEY_WRITE),diaryRead=requested.has(DIARY_READ),diaryWrite=requested.has(DIARY_WRITE),queueWrite=requested.has(QUEUE_WRITE),studyRead=requested.has(STUDY_READ),studyWrite=requested.has(STUDY_WRITE),studyLogWrite=requested.has(STUDY_LOG_WRITE),mapRead=requested.has(STUDY_MAP_READ),mapPropose=requested.has(STUDY_MAP_PROPOSE);
   store.put('Csrf',d.uid,{csrf,requested:[...requested],subject:d.session.accountId,clientId:client.clientId},600);
   // no-referrer can make Chromium navigation POSTs carry Origin:null. Keep
   // strict Origin/CSRF checks and expose referrers only within this origin.
   res.set('Referrer-Policy','same-origin');
   if(contextOnly){
    const rights=(requested.has(READ_CONTEXT)?'<p>승인한 POS 학습 맥락을 TEAM 기기 벡터 색인에서 읽습니다.</p>':'')+
     (requested.has(INDEX_CONSENT)?'<p>별도로 확인한 완료 세션의 색인 동의를 기록하거나 철회할 수 있습니다. 학습 원장과 LOG를 변경하지 않습니다.</p>':'');
    return res.type('html').send(html('ORBIT 학습 맥락 연결 승인','<p>연결 앱: '+escape(client.clientName||'이름 없는 앱')+
     '</p><p>반환 주소: '+escape(d.params.redirect_uri)+'</p>'+rights+
     '<form method="post" action="/interaction/confirm"><input type="hidden" name="csrf" value="'+escape(csrf)+
     '"><button name="decision" value="allow">요청한 권한으로 연결 허용</button><button name="decision" value="deny">거절</button></form>'));
   }
   res.type('html').send(html(diaryRead||diaryWrite?'ORBIT 개인 일기 권한 별도 승인':queueWrite?'ORBIT WORK QUEUE 관리 권한 승인':write?'ORBIT MONEY 쓰기 권한 별도 승인':mapRead||mapPropose?'ORBIT 스터디맵 권한 승인':studyLogWrite?'ORBIT STUDY LOG 쓰기 권한 승인':'ORBIT POS 읽기 연결 승인','<p>연결 앱: '+escape(client.clientName||'이름 없는 앱')+'</p><p>반환 주소: '+escape(d.params.redirect_uri)+'</p>'+(nativeLoopbackRedirect(d.params.redirect_uri)?'<p>이 기기에서 실행 중인 로컬 앱(예: Claude Code)으로 반환됩니다. 직접 시작한 연결이 아니면 거절하세요.</p>':'')+'<p>클라이언트: '+escape(client.clientId)+'</p><p>orbit:read — 기존 개인 맥락과 MONEY 읽기.</p>'+(write?'<p>orbit:write:money — MONEY의 명시적 수정 및 승인한 금융 변경.</p>':'<p>MONEY 쓰기 권한 없음.</p>')+(diaryRead?'<p>orbit:read:diary — 비공개 일기 원문 전체·메타데이터·가져오기 이력 읽기. 민감한 개인 내용이 연결 앱으로 전달됩니다.</p>':'')+(diaryWrite?'<p>orbit:write:diary — 직접 제공한 일기 생성·수정·보관·복원, 백업 미리보기 및 정확한 manifest 승인 후 가져오기. 네이버 수집·공개·영구 삭제 권한은 없습니다. 실제 일기 가져오기는 별도 승인이 필요합니다.</p>':'')+(studyRead?'<p>대화 학습 기록·요약·체크포인트 읽기</p>':'')+(studyWrite?'<p>대화 학습 시작·완료·수정·삭제 및 복원</p>':'')+(studyLogWrite?'<p>orbit:write:study-log — 명시적인 요청에 한해 대화 학습 종료와 지정된 STUDY 프로필의 LOG 게시를 함께 저장합니다.</p>':'')+(mapRead?'<p>orbit:read:study-map — 지정한 지도 노드·자료·초안·활성 학습 프롬프트 읽기.</p>':'')+(mapPropose?'<p>orbit:propose:study-map — 지정한 학습 맥락을 초안으로 제안하고 갱신합니다. 적용은 스터디맵 웹에서 확인합니다.</p>':'')+(queueWrite?'<p>orbit:write:work-queue — 작업 큐 항목 생성·명시적 수정·그룹 이동·완료/복원·되돌릴 수 있는 숨김·정확한 미리보기 일괄 처리와 지정 연결 해제/검증된 키 복구. 영구 삭제·원본 작업 변경·키 발급 권한은 없습니다.</p>':'')+'<p>요청된 권한만 허용합니다. 기존 연결에 새 쓰기 권한이 자동 추가되지 않습니다.</p><form method="post" action="/interaction/confirm"><input type="hidden" name="csrf" value="'+escape(csrf)+'"><button name="decision" value="allow">요청한 권한으로 연결 허용</button> <button name="decision" value="deny">거절</button></form>'));
  }catch(e){next(e);}
 });
 app.get('/interaction/upstream',async(req,res,next)=>{
  try{
   const d=await provider.interactionDetails(req,res);
   if(d.prompt.name!=='login'||req.query.error)throw Error('POS_LOGIN_REQUIRED');
   const sub=await upstream.callback(d.uid,req.query.state,req.query.code);
   await provider.interactionFinished(req,res,{login:{accountId:sub}},{mergeWithLastSubmission:false});
  }catch(e){next(e);}
 });
 app.post('/interaction/confirm',form,async(req,res,next)=>{
  try{
   const d=await provider.interactionDetails(req,res),saved=store.take('Csrf',d.uid);
   if(req.headers.origin!==config.issuer||!saved||!equal(saved.csrf,req.body.csrf)||d.prompt.name!=='consent'||saved.subject!==d.session.accountId||saved.clientId!==d.params.client_id)throw Error('CONSENT_INVALID');
   if(req.body.decision==='deny')return await provider.interactionFinished(req,res,{error:'access_denied',error_description:'User declined access'},{mergeWithLastSubmission:false});
   if(req.body.decision!=='allow')throw Error('CONSENT_INVALID');
   const grant=d.grantId?await provider.Grant.find(d.grantId):new provider.Grant({accountId:d.session.accountId,clientId:d.params.client_id});
   const details=d.prompt.details;
   if(details.missingOIDCScope)grant.addOIDCScope(details.missingOIDCScope.join(' '));
   if(details.missingOIDCClaims)grant.addOIDCClaims(details.missingOIDCClaims);
   for(const[indicator,scopes]of Object.entries(details.missingResourceScopes??{})){
    const allowed=resources.get(indicator);
    if(!allowed||scopes.some(scope=>!allowed.has(scope)||!saved.requested.includes(scope)))throw Error('CONSENT_INVALID');
    grant.addResourceScope(indicator,scopes.join(' '));
   }
   const grantId=await grant.save();
   await provider.interactionFinished(req,res,{consent:{grantId}},{mergeWithLastSubmission:true});
  }catch(e){next(e);}
 });
 app.use(provider.callback());
 app.use((_error,_req,res,_next)=>{if(!res.headersSent)res.status(400).type('html').send(html('ORBIT 연결 요청을 확인하세요','<p>요청이 만료되었거나 인증할 수 없습니다. 연결 화면에서 다시 시작하세요.</p>'));});
 return {app,provider,store,upstream,publicKey};
}
