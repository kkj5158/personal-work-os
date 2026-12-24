package com.kafka.backend.workflow.attention;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;
import java.nio.file.*;
import java.util.*;
import java.sql.Timestamp;
import java.time.Instant;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import static com.kafka.backend.workflow.attention.AttentionTypes.*;
import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="QA_ATTENTION_PG_URL",matches="jdbc:postgresql://127\\.0\\.0\\.1:55443/postgres")
class AttentionManagementPostgresTest {
 UUID owner=UUID.randomUUID(),other=UUID.randomUUID();String schema;JdbcTemplate db,admin;AttentionService service;AttentionCredentials credentials;AttentionManagement console,foreign;
 <T>T proxy(T value){var f=new ProxyFactory(value);f.setProxyTargetClass(true);f.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(db.getDataSource()),new AnnotationTransactionAttributeSource()));return (T)f.getProxy();}
 @BeforeEach void setup()throws Exception{
  SecurityContextHolder.clearContext();String url=System.getenv("QA_ATTENTION_PG_URL");admin=new JdbcTemplate(new DriverManagerDataSource(url,"attention_snapshot_synthetic","synthetic-loopback-only"));
  assertThat(admin.queryForObject("select shobj_description(oid,'pg_database') from pg_database where datname=current_database()",String.class)).isEqualTo("owned-work-queue-snapshot-qa");assertThat(admin.queryForObject("select inet_server_port()",Integer.class)).isEqualTo(55443);
  schema="qa_attention_management_"+UUID.randomUUID().toString().replace("-","");admin.execute("create schema "+schema);admin.update("insert into auth.users(id) values(?),(?)",owner,other);
  var pool=new com.zaxxer.hikari.HikariDataSource();
  pool.setJdbcUrl(url+"?currentSchema="+schema+",public");pool.setUsername("attention_snapshot_synthetic");
  pool.setPassword("synthetic-loopback-only");pool.setMinimumIdle(0);pool.setMaximumPoolSize(5);
  db=new JdbcTemplate(pool);
  db.execute("create table projects(id uuid primary key,user_id uuid,name varchar,status varchar default 'ACTIVE',revision bigint default 0)");db.execute("create table work_tasks(id uuid primary key,user_id uuid,project_id uuid,status varchar default 'WAITING',revision bigint default 0)");
  for(String file:List.of("V72__workflow_attention_queue.sql","V82__workflow_attention_memo.sql","V111__attention_unified_groups.sql","V115__attention_persistent_credentials.sql","V117__attention_management.sql","V122__attention_managed_content.sql","V124__attention_source_attestation.sql","V126__attention_desktop_capture.sql","V130__attention_browser_scopes.sql","V147__attention_goal_events.sql","V148__attention_generation_guard.sql"))db.execute(Files.readString(Path.of("src/main/resources/db/migration",file)));
  var json=JsonMapper.builder().build();service=proxy(new AttentionService(db,()->owner,json));credentials=proxy(new AttentionCredentials(db,()->owner));console=proxy(new AttentionManagement(service,credentials,db,json));
  var foreignService=proxy(new AttentionService(db,()->other,json));foreign=proxy(new AttentionManagement(foreignService,proxy(new AttentionCredentials(db,()->other)),db,json));
 }
 @AfterEach void clean(){SecurityContextHolder.clearContext();if(db!=null)((com.zaxxer.hikari.HikariDataSource)db.getDataSource()).close();admin.execute("drop schema "+schema+" cascade");}
 Map<String,Object> data(Map<String,Object> envelope){return (Map<String,Object>)envelope.get("data");}
 Map<String,Object> command(String route,Map<String,Object> input){var in=new LinkedHashMap<>(input);in.putIfAbsent("requestId",UUID.randomUUID().toString());return data(console.command(route,in));}
 Item create(String title){var response=command("create",Map.of("title",title));return service.item(UUID.fromString(((Map<?,?>)response.get("item")).get("id").toString()));}
 Map<String,Object> version(Item i){return Map.of("id",i.id().toString(),"expectedRevision",i.revision(),"expectedGeneration",i.source().generation());}
 Map<String,Object> preview(Map<String,Object> filter){var in=new LinkedHashMap<>(filter);in.put("requestId",UUID.randomUUID().toString());return data(console.preview(in));}
 Map<String,Object> execute(Map<String,Object> preview,String request){return data(console.execute(Map.of("requestId",request,"previewId",preview.get("previewId").toString(),"fingerprint",preview.get("fingerprint"),"confirmed",true)));}
 @Test void browserContentIsDeviceBoundImmutableAndCompletedUndoIsExact(){
  UUID device=UUID.randomUUID();
  db.update("insert into attention_credentials(id,user_id,kind,device_name,namespace,token_hash,expires_at) values(?,?,'DEVICE','fixture','fixture',?,now()+interval '1 day')",device,owner,"1".repeat(64));
  UUID scope=service.allowBrowser(device).scopeId();
  String answer="result-begin "+"sample ".repeat(240)+"result-end";
  var capture=new BrowserCapture(scope,"user-1","response-1",new Excerpt("request-A",9,false,"LOCAL_EXTRACTIVE"),new Excerpt(answer,answer.length(),false,"AGENT_REPORTED"));
  var source=new Source("CHATGPT","/c/room","https://chatgpt.com/c/room","MANUAL","RESPONSE_COMPLETED","response-1","ACK_ONLY",Instant.now(),null,null,null,capture);
  var input=new Create(UUID.randomUUID(),UUID.randomUUID(),"request-A",null,"QA",null,source,null);
  assertThatThrownBy(()->service.create(input)).hasMessage("BROWSER_DEVICE_REQUIRED");
  SecurityContextHolder.getContext().setAuthentication(new AttentionAuthentication(owner,UUID.randomUUID(),"foreign-device","DEVICE"));
  assertThatThrownBy(()->service.create(input)).hasMessage("BROWSER_CONSENT_REQUIRED");
  SecurityContextHolder.getContext().setAuthentication(new AttentionAuthentication(owner,device,"paired","DEVICE"));
  var item=service.create(input).item();
  assertThat(item.id()).isEqualTo(input.id());assertThat(item.source().capture()).isEqualTo(capture);
  SecurityContextHolder.clearContext();
  assertThat(service.item(item.id()).source().capture().response().text()).isEqualTo(answer);
  assertThat(((Source)data(console.item(item.id())).get("source")).capture()).isEqualTo(capture);
  var memo=service.memo(item.id(),new Memo(UUID.randomUUID(),0L,"keep")).item();
  service.group(item.id(),new Group(UUID.randomUUID(),memo.revision(),source.generation(),"COMPLETED"));
  // Legacy cards inherit their group from the lane. Undo must preserve that inheritance.
  db.update("update attention_items set active_group=null where id=?",item.id());
  var ui=new CompletedCardController(console);
  var plan=data(ui.preview(new CompletedCardController.Preview(UUID.randomUUID(),List.of(item.id()),null)));
  var hidden=execute(plan,UUID.randomUUID().toString());
  assertThat(hidden.get("appliedCount")).isEqualTo(1);
  SecurityContextHolder.getContext().setAuthentication(new AttentionAuthentication(owner,device,"paired","DEVICE"));
  service.create(input);
  SecurityContextHolder.clearContext();
  assertThat(service.item(item.id()).status()).isEqualTo("DISMISSED");
  var restore=data(ui.preview(new CompletedCardController.Preview(UUID.randomUUID(),null,UUID.fromString(plan.get("previewId").toString()))));
  execute(restore,UUID.randomUUID().toString());
  assertThat(service.item(item.id()).status()).isEqualTo("COMPLETED");assertThat(service.item(item.id()).memo()).isEqualTo("keep");
  command("hide",version(service.item(item.id())));
  assertThat(data(ui.preview(new CompletedCardController.Preview(UUID.randomUUID(),null,UUID.fromString(plan.get("previewId").toString())))).get("candidateCount")).isEqualTo(0);
  service.revokeBrowser(scope);
  SecurityContextHolder.getContext().setAuthentication(new AttentionAuthentication(owner,device,"paired","DEVICE"));
  assertThatThrownBy(()->service.create(input)).hasMessage("BROWSER_CONSENT_REQUIRED");
  assertThat(db.queryForObject("select active_group is null from attention_items where id=?",Boolean.class,item.id())).isTrue();
 }
 @Test void completedHideRestoresOriginalLifecycleAndDoesNotMutateSurvivingOrders(){
  Item a=create("completed"),b=create("survives");a=service.group(a.id(),new Group(UUID.randomUUID(),a.revision(),a.source().generation(),"COMPLETED")).item();var completed=a.completedAt();String before=db.queryForObject("select row_to_json(a)::text from attention_items a where id=?",String.class,b.id());
  command("hide",version(a));var hidden=service.item(a.id());assertThat(hidden.status()).isEqualTo("DISMISSED");command("restore",version(hidden));var restored=service.item(a.id());assertThat(restored.status()).isEqualTo("COMPLETED");assertThat(restored.completedAt()).isEqualTo(completed);assertThat(restored.createdAt()).isEqualTo(a.createdAt());assertThat(restored.sourceKey()).isEqualTo(a.sourceKey());assertThat(db.queryForObject("select row_to_json(a)::text from attention_items a where id=?",String.class,b.id())).isEqualTo(before);
 }
 @Test void fixedDateSnapshotExcludesPostCutoffHiddenAndBackdatedConcurrentInsertAndReplaysExactly(){
  Item a=create("old"),b=create("reference day"),next=create("next day"),hidden=create("already hidden");
  db.update("update attention_items set created_at=? where id=?",Timestamp.from(Instant.parse("2026-01-01T00:00:00Z")),a.id());db.update("update attention_items set created_at=? where id=?",Timestamp.from(Instant.parse("2026-11-17T14:59:59Z")),b.id());db.update("update attention_items set created_at=? where id=?",Timestamp.from(Instant.parse("2026-11-17T15:00:00Z")),next.id());command("hide",version(hidden));
  var plan=preview(Map.of("action","HIDE","createdBefore","2026-11-17T15:00:00Z"));assertThat(plan.get("candidateCount")).isEqualTo(2);
  Item late=create("backdated arrival");db.update("update attention_items set created_at=? where id=?",Timestamp.from(Instant.parse("2026-01-01T00:00:00Z")),late.id());String request=UUID.randomUUID().toString();var result=execute(plan,request);assertThat(result.get("appliedCount")).isEqualTo(2);assertThat(service.item(late.id()).status()).isEqualTo("OPEN");assertThat(service.item(next.id()).status()).isEqualTo("OPEN");assertThat(execute(plan,request).get("appliedCount").toString()).isEqualTo("2");assertThat(data(console.outcome(UUID.fromString(request),0,1)).get("nextOffset")).isEqualTo(1);
  var restore=preview(Map.of("action","RESTORE","batchId",plan.get("previewId").toString()));assertThat(restore.get("candidateCount")).isEqualTo(2);execute(restore,UUID.randomUUID().toString());assertThat(service.item(a.id()).status()).isEqualTo("OPEN");assertThat(service.item(hidden.id()).status()).isEqualTo("DISMISSED");
 }
 @Test void snapshotAndReceiptsPreserveAllTargetsAcrossReadAndOutcomePages(){
  var expected=new HashSet<UUID>();for(int i=0;i<57;i++){Item item=create("paged "+i);expected.add(item.id());if(i%3==0)service.group(item.id(),new Group(UUID.randomUUID(),item.revision(),item.source().generation(),"COMPLETED"));}
  var seen=new HashSet<UUID>();String cursor=null;do{var filter=new HashMap<String,Object>();filter.put("limit",13);if(cursor!=null)filter.put("cursor",cursor);var page=data(console.list(filter,false));for(var item:(List<Map<String,Object>>)page.get("items"))seen.add(UUID.fromString(item.get("id").toString()));cursor=(String)page.get("nextCursor");}while(cursor!=null);assertThat(seen).isEqualTo(expected);
  var plan=preview(Map.of("action","HIDE"));assertThat(plan.get("candidateCount")).isEqualTo(57);String request=UUID.randomUUID().toString();var first=execute(plan,request);assertThat(first.get("outcomeCount")).isEqualTo(57);assertThat(first.get("nextOffset")).isEqualTo(50);var second=data(console.outcome(UUID.fromString(request),50,50));assertThat((List<?>)second.get("outcomes")).hasSize(7);assertThat(second.get("complete")).isEqualTo(true);
  var hidden=data(console.list(Map.of("view","HIDDEN","group","COMPLETED"),true));assertThat(((Map<?,?>)hidden.get("filteredTotals")).get("COMPLETED")).isEqualTo(19L);assertThat(data(console.list(Map.of(),false)).get("items")).asList().isEmpty();
 }
 @Test void staleTargetRejectsWholeBatchAndStoresARecoverableConflict(){
  Item a=create("first"),b=create("second");var plan=preview(Map.of("action","HIDE"));service.memo(a.id(),new Memo(UUID.randomUUID(),0L,"changed"));String request=UUID.randomUUID().toString();var result=execute(plan,request);assertThat(result.get("status")).isEqualTo("CONFLICT");assertThat(result.get("appliedCount")).isEqualTo(0);assertThat(service.item(b.id()).status()).isEqualTo("OPEN");assertThat(data(console.outcome(UUID.fromString(request),0,50)).get("status")).isEqualTo("CONFLICT");
 }
 @Test void fingerprintExpiryForeignOwnerAndDuplicatePreviewExecutionFailClosed(){
  create("one");var plan=preview(Map.of("action","HIDE"));String request=UUID.randomUUID().toString();assertThatThrownBy(()->foreign.execute(Map.of("requestId",request,"previewId",plan.get("previewId").toString(),"fingerprint",plan.get("fingerprint"),"confirmed",true))).isInstanceOf(AttentionException.class);
  var tampered=new LinkedHashMap<>(plan);tampered.put("fingerprint","0".repeat(64));assertThatThrownBy(()->execute(tampered,request)).hasMessage("FINGERPRINT_MISMATCH");db.update("update attention_management_previews set expires_at=current_timestamp-interval '1 second' where id=?",plan.get("previewId"));assertThatThrownBy(()->execute(plan,request)).hasMessage("PREVIEW_EXPIRED");
  var fresh=preview(Map.of("action","HIDE"));execute(fresh,UUID.randomUUID().toString());assertThatThrownBy(()->execute(fresh,UUID.randomUUID().toString())).hasMessage("PREVIEW_ALREADY_EXECUTED");
 }
 @Test void explicitMasksMemoVersionsAndIdempotencyPreserveCreationTime(){
  Item a=create("title");var args=new LinkedHashMap<String,Object>();args.put("id",a.id().toString());args.put("fields",List.of("memo"));args.put("memo",null);args.put("expectedRevision",a.revision());args.put("expectedMemoRevision",0);command("edit",args);assertThat(service.item(a.id()).action()).isEqualTo("title");args.put("expectedMemoRevision",99);assertThatThrownBy(()->command("edit",args)).hasMessage("MEMO_REVISION_CONFLICT");args.put("fields",List.of("title"));assertThatThrownBy(()->command("edit",args)).hasMessage("FIELD_MASK_MISMATCH");
  String request=UUID.randomUUID().toString();command("create",Map.of("requestId",request,"title","retry"));command("create",Map.of("requestId",request,"title","retry"));assertThatThrownBy(()->command("create",Map.of("requestId",request,"title","different"))).hasMessage("IDEMPOTENCY_MISMATCH");assertThat(service.item(a.id()).createdAt()).isEqualTo(a.createdAt());
 }
 @Test void keyRestoreRequiresCryptographicLocalPossessionAndRevocationAlwaysWins()throws Exception{
  var key=credentials.producer(new AttentionCredentials.Producer("Synthetic producer","synthetic-queue"));db.update("update attention_credentials set expires_at=current_timestamp-interval '1 day' where id=?",key.credentialId());
  var challenge=data(console.possession(key.credentialId(),Map.of()));var mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(HexFormat.of().parseHex(AttentionCredentials.hash(key.token())),"HmacSHA256"));String answer=HexFormat.of().formatHex(mac.doFinal(challenge.get("message").toString().getBytes(StandardCharsets.UTF_8)));
  var verified=data(console.possession(key.credentialId(),Map.of("challengeId",challenge.get("challengeId").toString(),"response",answer)));command("restore-connection",Map.of("id",key.credentialId().toString(),"expectedName","Synthetic producer","possessionProofId",verified.get("possessionProofId").toString()));assertThat(credentials.authenticate(key.token())).isNotNull();command("revoke-connection",Map.of("id",key.credentialId().toString(),"expectedName","Synthetic producer"));assertThatThrownBy(()->credentials.authenticate(key.token())).isInstanceOf(RuntimeException.class);assertThatThrownBy(()->console.possession(key.credentialId(),Map.of())).hasMessage("CONNECTION_NOT_FOUND");assertThat(console.connections().toString()).doesNotContain(key.token()).doesNotContain(AttentionCredentials.hash(key.token()));
 }
 @Test void pageTotalsCursorScopeAndProducerDeviceBoundariesAreTruthful(){
  Item a=create("one");create("two");var first=data(console.list(Map.of("limit",1),false));assertThat(((Map<?,?>)first.get("filteredTotals")).get("ACTIVE")).isEqualTo(2L);String cursor=first.get("nextCursor").toString();assertThat(((List<?>)data(console.list(Map.of("limit",1,"cursor",cursor),false)).get("items"))).hasSize(1);assertThatThrownBy(()->foreign.list(Map.of("cursor",cursor),false)).hasMessage("INVALID_CURSOR");service.memo(a.id(),new Memo(UUID.randomUUID(),0L,"new"));assertThatThrownBy(()->console.list(Map.of("cursor",cursor),false)).hasMessage("FEED_CHANGED");
  for(String kind:List.of("PRODUCER","DEVICE")){SecurityContextHolder.getContext().setAuthentication(new AttentionAuthentication(owner,UUID.randomUUID(),"test",kind));assertThatThrownBy(()->console.list(Map.of(),true)).hasMessage("OWNER_AUTH_REQUIRED");}SecurityContextHolder.clearContext();assertThat(data(console.outcome(UUID.randomUUID(),0,50)).get("status")).isEqualTo("UNKNOWN");
 }
 @Test void managedReportsUseExactTargetSignatureCasAndAppendOnlyHistory() throws Exception {
  var mapper=JsonMapper.builder().build();
  var producer=proxy(new AttentionContent(db,service,mapper,"DEV",true,true));
  var signing=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
  String publicKey=Base64.getUrlEncoder().withoutPadding().encodeToString(signing.getPublic().getEncoded());
  var proposal=new AttentionContentTypes.Proposal("work-content.v1",UUID.randomUUID(),UUID.randomUUID(),
      "DEV","실제 요청 제목","승인한 요청",null,publicKey,"read-only");
  byte[] input=mapper.writeValueAsBytes(proposal);
  var grant=producer.reserve(input);
  assertThat(producer.reserve(input)).isEqualTo(grant);
  assertThat(grant.proposalHash()).isEqualTo(AttentionContent.digest(input));
  var startId=UUID.randomUUID();
  var startBytes=mapper.writeValueAsBytes(new AttentionContentTypes.Start(startId,grant.proposalHash()));
  var startSig=sign(signing,String.join("\n","work-content.v1","POST",AttentionContentController.startPath(grant.itemId()),
      "DEV",grant.createReceipt().toString(),Long.toString(grant.expiresAt().toEpochMilli()),
      startId.toString(),AttentionContent.digest(startBytes)));
  assertThat(producer.checkGrant(grant.itemId(),startSig,startBytes)).isEqualTo(grant);
  var foreignQueue=proxy(new AttentionService(db,()->other,mapper));
  var foreignProducer=proxy(new AttentionContent(db,foreignQueue,mapper,"DEV",true,true));
  assertThatThrownBy(()->foreignProducer.revoke(grant.itemId())).isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.status()).isEqualTo(404));
  var out=Map.of("sourceTitle","제목","request","요청","performed",List.of("시험 실행"),
      "outcome",Map.of("state","FAILED","fact","2건 실행, 1건 실패"),
      "evidence",List.of(Map.of("id","T1","kind","TEST","label","한 건 실패","reference","dates-v1")),
      "remaining",List.of(Map.of("id","F1","kind","NEXT_ACTION","state","OPEN","fact","실패 입력 \"2024/02-29\" · 혼합 구분자를 허용했습니다.")),
      "limitations",List.of());
  var body=new LinkedHashMap<String,Object>();
  body.put("schemaVersion","work-content.v1");
  body.put("operationId",UUID.randomUUID().toString());
  body.put("reportId",UUID.randomUUID().toString());
  body.put("reportRevision",1);
  body.put("expectedContentRevision",0);
  body.put("logicalTaskId",grant.logicalTaskId());
  body.put("runId",grant.runId());
  body.put("sourceKey",grant.sourceKey());
  body.put("generation",grant.generation());
  body.put("createReceipt",grant.createReceipt());
  body.put("sessionId",UUID.randomUUID());
  body.put("turnId","exec:"+grant.runId()+":1");
  body.put("eventId","turn.completed");
  body.put("producedAt",Instant.now().toString());
  body.put("report",out);
  java.util.function.Function<byte[],String> signed=bytes->sign(signing,
      String.join("\n","work-content.v1","POST",AttentionContentController.reportPath(grant.itemId()),
          "DEV",grant.createReceipt().toString(),Long.toString(grant.expiresAt().toEpochMilli()),
          body.get("operationId").toString(),AttentionContent.digest(bytes)));
  var original=service.item(grant.itemId());
  var edited=service.edit(grant.itemId(),Map.of("operationId",UUID.randomUUID().toString(),
      "expectedRevision",original.revision(),"action","내가 지정한 제목")).item();
  service.memo(grant.itemId(),new Memo(UUID.randomUUID(),0L,"사용자 메모"));
  var rowBefore=db.queryForObject("select row_to_json(a)::text from attention_items a where id=?",String.class,grant.itemId());

  byte[] first=mapper.writeValueAsBytes(body);
  String auth=signed.apply(first);
  assertThatThrownBy(()->producer.submit(grant.itemId(),"x".repeat(86),first))
      .isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.code()).isEqualTo("INVALID_REPORT_SIGNATURE"));
  var receipt=producer.submit(grant.itemId(),auth,first);
  assertThat(receipt.contentRevision()).isEqualTo(1);
  assertThat(producer.submit(grant.itemId(),auth,first)).isEqualTo(receipt);
  assertThat(db.queryForObject("select row_to_json(a)::text from attention_items a where id=?",String.class,grant.itemId())).isEqualTo(rowBefore);
  assertThat(service.item(grant.itemId()).action()).isEqualTo(edited.action());
  assertThatThrownBy(()->foreignQueue.item(grant.itemId()))
      .isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.status()).isEqualTo(404));

  var verifier=java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
  org.springframework.test.util.ReflectionTestUtils.setField(producer,"verifierKey",
      Base64.getUrlEncoder().withoutPadding().encodeToString(verifier.getPublic().getEncoded()));
  var proofId=UUID.randomUUID();
  var proof=mapper.writeValueAsBytes(new AttentionContentTypes.Verification("work-content.v1",proofId,
      "DEV",grant.sourceKey(),receipt.reportId(),1,receipt.bodyHash(),"T1","dates-v1","FAILED",
      Instant.now().plusSeconds(120),new AttentionContentTypes.TestAttestation("git-checked-test","a".repeat(40),
        "b".repeat(64),"tools/date-test.mjs",List.of("mixed"),Instant.now().minusSeconds(1),Instant.now(),1,2,1,
        List.of(new AttentionContentTypes.TestFailure("2024/02-29","혼합 구분자를 허용했습니다.")))));
  String message=String.join("\n","work-content.v1","POST",AttentionContentController.verifyPath(grant.itemId()),
      "DEV",proofId.toString(),AttentionContent.digest(proof));
  var prodVerifier=new AttentionContent(db,service,mapper,"PROD",true,true);
  org.springframework.test.util.ReflectionTestUtils.setField(prodVerifier,"verifierKey",
      Base64.getUrlEncoder().withoutPadding().encodeToString(verifier.getPublic().getEncoded()));
  assertThatThrownBy(()->prodVerifier.verifyEvidence(grant.itemId(),sign(verifier,message),proof))
      .isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.code()).isEqualTo("VERIFIER_DISABLED"));
  assertThatThrownBy(()->producer.verifyEvidence(grant.itemId(),sign(signing,message),proof))
      .isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.code()).isEqualTo("INVALID_VERIFIER_SIGNATURE"));
  var attestation=producer.verifyEvidence(grant.itemId(),sign(verifier,message),proof);
  assertThat(producer.verifyEvidence(grant.itemId(),sign(verifier,message),proof)).isEqualTo(attestation);
  org.springframework.test.util.ReflectionTestUtils.setField(service,"contentRender",true);
  var projected=(List<Map<String,Object>>)service.item(grant.itemId()).content().get("evidence");
  assertThat(projected.getFirst()).containsEntry("verification","SOURCE_VERIFIED").containsEntry("verifiedResult","FAILED");
  assertThat(db.queryForObject("select relrowsecurity from pg_class where oid='attention_content_verifications'::regclass",Boolean.class)).isTrue();

  body.put("producedAt",Instant.now().minusSeconds(1).toString());
  byte[] changed=mapper.writeValueAsBytes(body);
  assertThatThrownBy(()->producer.submit(grant.itemId(),auth,changed))
      .isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.code()).isEqualTo("INVALID_REPORT_SIGNATURE"));
  assertThatThrownBy(()->producer.submit(grant.itemId(),signed.apply(changed),changed))
      .isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.code()).isEqualTo("IDEMPOTENCY_MISMATCH"));
  body.put("operationId",UUID.randomUUID().toString());
  byte[] stale=mapper.writeValueAsBytes(body);
  assertThatThrownBy(()->producer.submit(grant.itemId(),signed.apply(stale),stale))
      .isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.code()).isEqualTo("CONTENT_REVISION_CONFLICT"));

  body.put("expectedContentRevision",1);
  body.put("reportRevision",2);
  var wrong=new LinkedHashMap<>(body);
  wrong.put("sessionId",UUID.randomUUID());
  byte[] unbound=mapper.writeValueAsBytes(wrong);
  assertThatThrownBy(()->producer.submit(grant.itemId(),signed.apply(unbound),unbound))
      .isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.code()).isEqualTo("REPORT_UNBOUND"));
  wrong=new LinkedHashMap<>(body);
  wrong.put("upstreamTurnId",UUID.randomUUID());
  byte[] wrongTurn=mapper.writeValueAsBytes(wrong);
  assertThatThrownBy(()->producer.submit(grant.itemId(),signed.apply(wrongTurn),wrongTurn))
      .isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.code()).isEqualTo("REPORT_UNBOUND"));
  var annotated=new LinkedHashMap<>(out);
  annotated.put("evidence",List.of(Map.of("id","fabricated","kind","TEST","label","unverified",
      "reference","synthetic","verification","SOURCE_VERIFIED")));
  var forged=new LinkedHashMap<>(body);
  forged.put("report",annotated);
  byte[] alleged=mapper.writeValueAsBytes(forged);
  assertThatThrownBy(()->producer.submit(grant.itemId(),signed.apply(alleged),alleged))
      .isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.code()).isEqualTo("INVALID_REPORT"));

  byte[] second=mapper.writeValueAsBytes(body);
  assertThat(producer.submit(grant.itemId(),signed.apply(second),second).contentRevision()).isEqualTo(2);
  assertThat(db.queryForObject("select count(*) from attention_content_reports where item_id=?",Integer.class,grant.itemId())).isEqualTo(2);
  Item latest=service.item(grant.itemId());
  command("hide",version(latest));
  assertThatThrownBy(()->producer.submit(grant.itemId(),signed.apply(second),second))
      .isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.code()).isEqualTo("TARGET_HIDDEN"));
  producer.revoke(grant.itemId());
  assertThatThrownBy(()->producer.submit(grant.itemId(),signed.apply(second),second))
      .isInstanceOfSatisfying(AttentionException.class,e->assertThat(e.code()).isEqualTo("REPORT_GRANT_REVOKED"));
 }

 private UUID desktopDevice(UUID user) {
  UUID credential=UUID.randomUUID();
  db.update("""
      insert into attention_credentials(id,user_id,install_id,kind,device_name,namespace,token_hash)
      values(?,?,?,'DEVICE','Synthetic Windows','human',?)
      """,credential,user,UUID.randomUUID(),AttentionCredentials.hash(credential.toString()));
  return credential;
 }
 private void device(UUID user,UUID credential) {
  SecurityContextHolder.getContext().setAuthentication(new AttentionAuthentication(user,credential,"human","DEVICE"));
 }
 private AttentionContent desktopContent() {
  var target=new AttentionContent(db,service,JsonMapper.builder().build(),"DEV",true,true);
  org.springframework.test.util.ReflectionTestUtils.setField(target,"desktopCapture",true);
  org.springframework.test.util.ReflectionTestUtils.setField(service,"contentRender",true);
  return proxy(target);
 }
 private byte[] desktopBody(UUID scope,UUID session,String turn,UUID operation,int revision,String observation,boolean captured) {
  String state=observation.equals("WAIT")?"BLOCKED":captured?"PARTIAL":"UNKNOWN";
  var remaining=List.of(Map.of("id","R1","kind",state.equals("BLOCKED")?"APPROVAL":"NEXT_ACTION","state",observation.equals("ANSWERED")?"RESOLVED":"OPEN","fact","남은 확인"));
  var report=Map.of("sourceTitle","요청 발췌 제목","request","요청 내용","performed",captured?List.of("샘플 결과 비교"):List.of(),
      "outcome",Map.of("state",state,"fact",captured?"한 항목 확인":"결과 미확인"),"remaining",remaining,"limitations",List.of(),
      "evidence",captured?List.of(Map.of("id","E1","kind","OTHER","label","Codex가 비교를 보고함")):List.of());
  return JsonMapper.builder().build().writeValueAsBytes(Map.ofEntries(Map.entry("schemaVersion","work-content.v1"),
      Map.entry("scopeId",scope),Map.entry("operationId",operation),Map.entry("sessionId",session),Map.entry("turnId",turn),
      Map.entry("observation",observation),Map.entry("expectedContentRevision",revision),Map.entry("producedAt",Instant.now().toString()),
      Map.entry("requestCaptured",true),Map.entry("answerCaptured",captured),Map.entry("report",report)));
 }

 @Test void desktopUpgradesTheExactLegacyCardAndReplaysItsReceipt() {
  var content=desktopContent();
  UUID session=UUID.randomUUID(),scope=UUID.randomUUID(),credential=desktopDevice(owner);
  String turn="desktop-turn-one";
  String generation=AttentionContent.digest(("CODEX:"+session+":"+turn+":COMPLETED:"+turn).getBytes(StandardCharsets.US_ASCII));
  var item=service.create(new Create(UUID.randomUUID(),UUID.randomUUID(),"소유자가 유지할 제목",null,"Work",null,
      new Source("CODEX_DESKTOP",session.toString(),null,"MANUAL","COMPLETED",generation,"ACK_ONLY",null),null)).item();
  service.memo(item.id(),new Memo(UUID.randomUUID(),0L,"보존할 메모"));
  var hidden=create("Old hidden card");command("hide",version(hidden));
  String before=db.queryForObject("select row_to_json(a)::text from attention_items a where id=?",String.class,item.id());
  String journal=db.queryForObject("select row_to_json(h)::text from attention_hidden_states h where item_id=?",String.class,hidden.id());
  content.authorizeDesktop(new AttentionContentTypes.DesktopConsent(scope,credential));
  device(owner,credential);
  UUID operation=UUID.randomUUID();
  var bytes=desktopBody(scope,session,turn,operation,0,"STOP",true);
  var receipt=content.submitDesktop(bytes);
  assertThat(receipt.itemId()).isEqualTo(item.id());
  assertThat(receipt.bodyHash()).isEqualTo(AttentionContent.digest(bytes));
  assertThat(content.submitDesktop(bytes)).isEqualTo(receipt);
  assertThatThrownBy(()->content.submitDesktop(desktopBody(scope,session,turn,operation,0,"STOP",false))).hasMessage("IDEMPOTENCY_MISMATCH");
  assertThatThrownBy(()->content.checkGrant(item.id(),"invalid",JsonMapper.builder().build().writeValueAsBytes(
      new AttentionContentTypes.Start(UUID.randomUUID(),"irrelevant")))).hasMessage("REPORT_UNBOUND");
  SecurityContextHolder.clearContext();
  assertThat(db.queryForObject("select row_to_json(a)::text from attention_items a where id=?",String.class,item.id())).isEqualTo(before);
  assertThat(db.queryForObject("select row_to_json(h)::text from attention_hidden_states h where item_id=?",String.class,hidden.id())).isEqualTo(journal);
  var projection=(Map<?,?>)data(console.item(item.id())).get("content");
  assertThat(projection).isNotNull();
  assertThat(projection.get("requestProvenance")).isEqualTo("LOCAL_EXTRACTIVE");
  assertThat(projection.get("reportId").toString()).isEqualTo(receipt.reportId().toString());
  assertThat(projection.toString()).contains("AGENT_REPORTED","샘플 결과 비교","남은 확인").doesNotContain("SOURCE_VERIFIED");
  assertThat(db.queryForObject("select count(*) from attention_content_reports where item_id=?",Integer.class,item.id())).isEqualTo(1);
  assertThat(db.queryForObject("select count(*) from attention_items",Integer.class)).isEqualTo(2);
  var preview=(Map<?,?>)((Map<?,?>)((List<?>)data(console.list(Map.of(),false)).get("items")).getFirst()).get("content");
  assertThat(preview).isNotNull();
  assertThat(preview.get("requestProvenance")).isEqualTo("LOCAL_EXTRACTIVE");
 }

 @Test void desktopQuestionResolutionAdvancesOnlyTheWaitingCard() {
  var content=desktopContent();
  UUID scope=UUID.randomUUID(),session=UUID.randomUUID(),credential=desktopDevice(owner);
  content.authorizeDesktop(new AttentionContentTypes.DesktopConsent(scope,credential));
  device(owner,credential);
  assertThatThrownBy(()->content.submitDesktop(desktopBody(scope,session,"parent",UUID.randomUUID(),0,"ANSWERED",false)))
      .hasMessage("DESKTOP_OBSERVATION_CONFLICT");
  var waiting=content.submitDesktop(desktopBody(scope,session,"parent",UUID.randomUUID(),0,"WAIT",false));
  var reply=desktopBody(scope,session,"parent",UUID.randomUUID(),1,"ANSWERED",false);
  var resolved=content.submitDesktop(reply);
  assertThat(resolved.itemId()).isEqualTo(waiting.itemId());
  assertThat(content.submitDesktop(reply)).isEqualTo(resolved);
  assertThat(resolved.contentRevision()).isEqualTo(2);
  var followup=content.submitDesktop(desktopBody(scope,session,"child",UUID.randomUUID(),0,"STOP",true));
  assertThat(followup.itemId()).isNotEqualTo(resolved.itemId());
  assertThat(db.queryForObject("select event_id from attention_content_reports where item_id=? and content_revision=2",
      String.class,waiting.itemId())).isEqualTo("desktop.answered");
 }

 @Test void desktopConsentSeparatesOwnersDevicesAndTurnRevisions() {
  var content=desktopContent();
  UUID scope=UUID.randomUUID(),session=UUID.randomUUID(),credential=desktopDevice(owner),foreignDevice=desktopDevice(other);
  assertThatThrownBy(()->content.authorizeDesktop(new AttentionContentTypes.DesktopConsent(scope,foreignDevice))).hasMessage("DEVICE_NOT_FOUND");
  byte[] first=desktopBody(scope,session,"one",UUID.randomUUID(),0,"WAIT",false);
  device(owner,credential);
  assertThatThrownBy(()->content.submitDesktop(first)).hasMessage("DESKTOP_CONSENT_REQUIRED");
  assertThatThrownBy(()->content.authorizeDesktop(new AttentionContentTypes.DesktopConsent(scope,credential))).hasMessage("OWNER_AUTH_REQUIRED");
  SecurityContextHolder.clearContext();
  content.authorizeDesktop(new AttentionContentTypes.DesktopConsent(scope,credential));
  device(other,foreignDevice);
  assertThatThrownBy(()->content.submitDesktop(first)).hasMessage("DESKTOP_CONSENT_REQUIRED");
  device(owner,credential);
  var waiting=content.submitDesktop(first);
  var complete=content.submitDesktop(desktopBody(scope,session,"one",UUID.randomUUID(),1,"STOP",true));
  assertThat(complete.itemId()).isEqualTo(waiting.itemId());
  assertThat(complete.reportId()).isEqualTo(waiting.reportId());
  assertThat(complete.contentRevision()).isEqualTo(2);
  assertThatThrownBy(()->content.submitDesktop(desktopBody(scope,session,"one",UUID.randomUUID(),0,"STOP",true))).isInstanceOf(AttentionException.class);
  assertThat(content.submitDesktop(desktopBody(scope,session,"two",UUID.randomUUID(),0,"INTERRUPT",false)).itemId()).isNotEqualTo(waiting.itemId());
  assertThat(content.submitDesktop(desktopBody(scope,UUID.randomUUID(),"one",UUID.randomUUID(),0,"STOP",false)).itemId()).isNotEqualTo(waiting.itemId());
  SecurityContextHolder.clearContext();
  content.revokeDesktop(scope);
  assertThat(content.desktopScopes()).isEmpty();
  device(owner,credential);
  assertThatThrownBy(()->content.submitDesktop(first)).hasMessage("DESKTOP_CONSENT_REQUIRED");
 }

 private static String sign(java.security.KeyPair key,String message){
  try {
   var signature=java.security.Signature.getInstance("Ed25519");
   signature.initSign(key.getPrivate());
   signature.update(message.getBytes(StandardCharsets.US_ASCII));
   return Base64.getUrlEncoder().withoutPadding().encodeToString(signature.sign());
  }catch(java.security.GeneralSecurityException e){throw new AssertionError(e);}
 }

 @Test void approvedBrowserUsesCanonicalSourceAndReplaysOneRequest() {
  UUID device=UUID.randomUUID();
  db.update("insert into attention_credentials(id,user_id,kind,device_name,namespace,token_hash,expires_at) values(?,?,'DEVICE','fixture','fixture',?,now()+interval '1 day')",device,owner,"1".repeat(64));
  UUID scope=service.allowBrowser(device).scopeId();
  var ref=UUID.randomUUID().toString();
  var step=List.of("필터","필터","예약");
  var event=new AttentionGoals.BrowserEvent(UUID.randomUUID(),null,ref,Instant.now(),"공간 예약",step,"START");
  var req=new AttentionGoals.BrowserReport(scope,event);
  assertThatThrownBy(()->service.browserGoal(req)).hasMessage("BROWSER_DEVICE_REQUIRED");
  device(owner,device);
  assertThatThrownBy(()->service.browserGoal(req)).hasMessage("GOAL_CONSENT_REQUIRED");
  SecurityContextHolder.clearContext();
  service.chatConsent(true);
  device(owner,UUID.randomUUID());
  assertThatThrownBy(()->service.browserGoal(req)).hasMessage("BROWSER_CONSENT_REQUIRED");
  device(owner,device);
  var receipt=service.browserGoal(req);
  assertThat(service.browserGoal(req)).isEqualTo(receipt);
  var id=(UUID)receipt.get("goalId");
  assertThat(service.item(id).source().url()).isEqualTo("https://chatgpt.com/c/"+ref);
  for(String bad:List.of("anon_abcdef","https://chatgpt.com/c/"+ref,ref+"/..")){
   var invalid=new AttentionGoals.BrowserEvent(UUID.randomUUID(),null,bad,Instant.now(),"예약",step,"START");
   assertThatThrownBy(()->service.browserGoal(new AttentionGoals.BrowserReport(scope,invalid))).hasMessage("INVALID_BROWSER_GOAL");
  }
  var other=new AttentionGoals.BrowserEvent(UUID.randomUUID(),id,UUID.randomUUID().toString(),Instant.now(),"예약",step,"PROGRESS");
  assertThatThrownBy(()->service.browserGoal(new AttentionGoals.BrowserReport(scope,other))).hasMessage("GOAL_CHANGED");
  var follow=new AttentionGoals.BrowserReport(scope,new AttentionGoals.BrowserEvent(UUID.randomUUID(),id,ref,Instant.now(),"추가 요청",List.of("필터","날짜"),"PROGRESS"));
  assertThat(service.browserGoal(follow).get("goalId")).isEqualTo(id);
  assertThat(service.browserGoal(follow).get("goalId")).isEqualTo(id);
  SecurityContextHolder.clearContext();
  var view=service.board(null,null,null,null,false,null).goals().get(id);
  assertThat(view.activityCount).isEqualTo(2);
  assertThat(view.steps.size()).isEqualTo(3);
  var mcp=Map.<String,Object>of("requestId",event.requestId().toString(),"phase","START",
      "conversationId",ref,"fact","예약하고 조회하기","title","일정 계획");
  assertThat(command("observe",mcp).get("goalId").toString()).isEqualTo(id.toString());
  var changed=new HashMap<>(mcp);
  changed.put("conversationId",UUID.randomUUID().toString());
  assertThatThrownBy(()->command("observe",changed)).hasMessage("IDEMPOTENCY_MISMATCH");
  var second=UUID.randomUUID();
  changed.put("conversationId",ref);
  changed.put("requestId",second.toString());
  var otherId=command("observe",changed).get("goalId");
  assertThat(otherId.toString()).isNotEqualTo(id.toString());
  device(owner,device);
  var fromBrowser=new AttentionGoals.BrowserReport(scope,
      new AttentionGoals.BrowserEvent(second,null,ref,Instant.now(),"일정 계획",step,"START"));
  assertThat(service.browserGoal(fromBrowser).get("goalId").toString()).isEqualTo(otherId.toString());
  for(String phase:List.of("EXCLUDE","RESTORE","VERIFY")){
   var update=new AttentionGoals.BrowserReport(scope,
     new AttentionGoals.BrowserEvent(UUID.randomUUID(),id,ref,Instant.now(),"요건 변경",List.of("날짜"),phase));
   var before=service.browserGoal(update);
   assertThat(service.browserGoal(update)).isEqualTo(before);
   SecurityContextHolder.clearContext();
   var current=service.board(null,null,null,null,false,null).goals().get(id);
   assertThat(current.total).isEqualTo("EXCLUDE".equals(phase)?2:3);
   assertThat(current.done).isZero();
   device(owner,device);
  }
  SecurityContextHolder.clearContext();
  assertThat(service.board(null,null,null,null,false,null).goals().get(id).activityCount).isEqualTo(5);
  var host="anon_"+"2".repeat(64);
  var room=UUID.randomUUID().toString();
  var anonymous=command("observe",Map.of("phase","START","title","관람 예약","fact","공연 찾아보기","conversationId",host));
  UUID issued=UUID.fromString(anonymous.get("goalId").toString());
  device(owner,device);
  var attach=new AttentionGoals.BrowserReport(scope,
    new AttentionGoals.BrowserEvent(UUID.randomUUID(),issued,room,Instant.now(),"인계",List.of("전달"),"ATTACH"));
  assertThat(service.browserGoal(attach).get("goalId")).isEqualTo(issued);
  assertThat(service.browserGoal(attach).get("goalId")).isEqualTo(issued);
  var swapped=new AttentionGoals.BrowserReport(scope,new AttentionGoals.BrowserEvent(
      UUID.randomUUID(),issued,UUID.randomUUID().toString(),Instant.now(),"인계",List.of("전달"),"ATTACH"));
  assertThatThrownBy(()->service.browserGoal(swapped)).hasMessage("SOURCE_EXISTS");
  SecurityContextHolder.clearContext();
  var attached=service.board(null,null,null,null,false,null).goals().get(issued);
  assertThat(attached.activityCount).isEqualTo(1);
  assertThat(attached.links).containsExactly(new AttentionGoals.Link("CHATGPT",room,"https://chatgpt.com/c/"+room));
  device(owner,device);
  SecurityContextHolder.clearContext();
  var early=Map.<String,Object>of("phase","START","title","산책 계획 화면 기획","conversationId",host,
    "requestId",UUID.randomUUID().toString(),"fact","경로 검색과 거리 정렬",
    "changes",List.of(Map.of("name","거리 정렬","state","OPEN"),Map.of("name","경로 검색","state","OPEN")));
  var earlyId=UUID.fromString(command("observe",early).get("goalId").toString());
  device(owner,device);
  var wrongRoom=new AttentionGoals.BrowserEvent(UUID.randomUUID(),null,UUID.randomUUID().toString(),Instant.now(),
    "산책 계획 화면 기획",List.of("경로 검색","거리 정렬"),"START");
  assertThat(service.browserGoal(new AttentionGoals.BrowserReport(scope,wrongRoom)).get("goalId")).isNotEqualTo(earlyId);
  var delayed=new AttentionGoals.BrowserReport(scope,new AttentionGoals.BrowserEvent(UUID.randomUUID(),null,room,Instant.now(),
    "산책 계획 화면 기획",List.of("경로 검색","거리 정렬"),"START"));
  var delayedId=service.browserGoal(delayed).get("goalId");
  assertThat(delayedId).isNotEqualTo(earlyId);
  assertThat(service.browserGoal(delayed).get("goalId")).isEqualTo(delayedId);
  SecurityContextHolder.clearContext();
  var bound=service.board(null,null,null,null,false,null).goals().get(earlyId);
  assertThat(bound.activityCount).isEqualTo(1);
   assertThat(bound.links).containsExactly(new AttentionGoals.Link("CHATGPT",host,null));
  assertThat(service.board(null,null,null,null,false,null).goals().get(delayedId).links)
      .containsExactly(new AttentionGoals.Link("CHATGPT",room,"https://chatgpt.com/c/"+room));
  device(owner,device);
  var target=new AttentionGoals.BrowserEvent(UUID.randomUUID(),null,room,Instant.now(),
    "[연습] 여행 기록 화면 기획",List.of("날짜 조건","장소 필터"),"START");
  var first=service.browserGoal(new AttentionGoals.BrowserReport(scope,target)).get("goalId");
  SecurityContextHolder.clearContext();
  var observed=Map.<String,Object>of("phase","START","title","여행 기록 화면 기획","conversationId",host,
     "requestId",UUID.randomUUID().toString(),"fact","날짜 조건 및 장소 필터");
  var noEvidence=new HashMap<>(observed);
  noEvidence.put("conversationId","anon_"+"3".repeat(64));
  noEvidence.put("requestId",UUID.randomUUID().toString());
  assertThat(command("observe",noEvidence).get("goalId").toString()).isNotEqualTo(first.toString());
  var different=new HashMap<>(observed);
  different.put("fact","날짜 조건만 기획");
  different.put("requestId",UUID.randomUUID().toString());
  assertThat(command("observe",different).get("goalId").toString()).isNotEqualTo(first.toString());
  var standalone=command("observe",observed).get("goalId");
  assertThat(standalone.toString()).isNotEqualTo(first.toString());
   assertThat(command("observe",observed).get("goalId").toString()).isEqualTo(standalone.toString());
  var actual=service.board(null,null,null,null,false,null).goals().get(first);
  assertThat(actual.links).hasSize(1);
  assertThat(actual.activityCount).isEqualTo(1);
  device(owner,device);
  var additional=new AttentionGoals.BrowserEvent(UUID.randomUUID(),null,room,Instant.now(),
    "수업 계획 화면 기획",List.of("과목 검색","학기 필터"),"START");
  var extraGoal=service.browserGoal(new AttentionGoals.BrowserReport(scope,additional)).get("goalId");
  SecurityContextHolder.clearContext();
  var another=Map.<String,Object>of("phase","START","title","수업 계획 화면 기획","conversationId",host,
     "requestId",UUID.randomUUID().toString(),"fact","과목 검색 및 학기 필터",
     "changes",List.of(Map.of("name","학기 필터","state","OPEN"),Map.of("name","과목 검색","state","OPEN")));
  var otherStandalone=command("observe",another).get("goalId");
  assertThat(otherStandalone.toString()).isNotEqualTo(extraGoal.toString());
   assertThat(command("observe",another).get("goalId").toString()).isEqualTo(otherStandalone.toString());
  assertThat(service.board(null,null,null,null,false,null).goals().get(extraGoal).activityCount).isEqualTo(1);
  device(owner,device);
  var secondTarget=new AttentionGoals.BrowserEvent(UUID.randomUUID(),null,room,Instant.now(),
    "여행 기록 화면 기획",List.of("날짜 조건","장소 필터"),"START");
  var secondGoal=service.browserGoal(new AttentionGoals.BrowserReport(scope,secondTarget)).get("goalId");
  SecurityContextHolder.clearContext();
  var ambiguous=new HashMap<>(observed);
  ambiguous.put("requestId",UUID.randomUUID().toString());
  assertThat(command("observe",ambiguous).get("goalId").toString()).isNotIn(first.toString(),secondGoal.toString());
  service.revokeBrowser(scope);
  device(owner,device);
  assertThatThrownBy(()->service.browserGoal(req)).hasMessage("BROWSER_CONSENT_REQUIRED");
 }
 @Test void goalLifecycle() {
  UUID request=UUID.randomUUID();
  var start=Map.<String,Object>of("requestId",request.toString(),"phase","START","conversationId","synthetic-room",
   "fact","주간 독서 기록을 검색하기","title","독서 기록 검색","changes",List.of(Map.of("name","검색","state","OPEN")));
  assertThatThrownBy(()->command("observe",start)).hasMessage("GOAL_CONSENT_REQUIRED");
  service.chatConsent(true);
  var response=command("observe",start);
  UUID id=UUID.fromString(response.get("goalId").toString());
  assertThat(command("observe",start).get("goalId").toString()).isEqualTo(id.toString());
  assertThatThrownBy(()->foreign.command("observe",Map.of("requestId",UUID.randomUUID().toString(),"goalId",id,"phase","WAIT","conversationId","synthetic-room","fact","choose"))).hasMessage("GOAL_CONSENT_REQUIRED");
  foreign.command("create",Map.of("requestId",UUID.randomUUID().toString(),"title","owner B"));
  db.update("update attention_queues set chat_goals=true where user_id=?",other);
  assertThatThrownBy(()->foreign.command("observe",Map.of("requestId",UUID.randomUUID().toString(),"goalId",id,"phase","WAIT","conversationId","synthetic-room","fact","choose"))).hasMessage("ITEM_NOT_FOUND");
  assertThatThrownBy(()->command("observe",Map.of("phase","START","conversationId","synthetic-room","title","test","fact","Bearer dummy"))).hasMessage("UNSAFE_GOAL_FIELD");
  Item item=service.item(id);
  var step=new AttentionGoals.Command(UUID.randomUUID(),item.revision(),"STEP","검색","DONE",null,null,null);
  service.changeGoal(id,step);
  service.changeGoal(id,step);
  assertThatThrownBy(()->service.changeGoal(id,new AttentionGoals.Command(UUID.randomUUID(),step.expectedRevision(),"STEP","검색","OPEN",null,null,null))).hasMessage("REVISION_CONFLICT");
  for(int n=0;n<10;n++)command("observe",Map.of("phase","PROGRESS","goalId",id,"conversationId","synthetic-room","fact","수정 "+n,"changes",List.of(Map.of("name","검색","state","OPEN"))));
  var board=service.board(null,null,null,null,false,null);
  assertThat(board.feed().items()).hasSize(1);
  var view=board.goals().get(id);
  assertThat(view.history).hasSize(12);
  assertThat(view.progress).isEqualTo(100);
  assertThat(view.conflicts).containsExactly("검색");
  assertThat(view.steps.getFirst().by()).isEqualTo("USER");
  assertThat(service.board(null,null,null,null,false,board.tag()).goals()).isNull();
  var second=create("직접 추가");
  service.changeGoal(second.id(),new AttentionGoals.Command(UUID.randomUUID(),second.revision(),"ORDER",null,null,"ACTIVE",id,service.revision()));
  assertThat(service.board(null,null,null,null,false,null).goals().get(second.id()).rank).isZero();
  item=service.item(id);
  var removed=service.changeGoal(id,new AttentionGoals.Command(UUID.randomUUID(),item.revision(),"DELETE",null,null,null,null,null)).item();
  assertThat(removed.status()).isEqualTo("DISMISSED");
  assertThat(service.status(id,"OPEN",new Action(UUID.randomUUID(),removed.revision(),removed.source().generation())).item().status()).isEqualTo("OPEN");
  assertThat(service.board(null,null,null,null,false,null).goals().get(id).progress).isEqualTo(100);
 }

 @Test void progressAndReopening(){
  service.chatConsent(true);
  var v=new AttentionGoals.View();
  assertThat(AttentionGoals.percent(0,0)).isNull();
  int[] expected={50,63,75,75,88,78,89,100,89};
  int[] counts={4,5,6,6,7,7,8,9,8};
  for(int p=0;p<expected.length;p++){
   List<Map<String,String>> changes=new ArrayList<>();
   for(int i=1;i<=(p>=5?9:8);i++)
    changes.add(i<=counts[p]?Map.of("name","항목"+i,"state","DONE","proof","수행 보고 "+i)
       : Map.of("name","항목"+i,"state",p==8?"FAILED":"OPEN"));
   Map<String,Object> in=new HashMap<>(Map.of("conversationId","synthetic-room","fact","단계 "+p,"phase",p==0?"START":p==3?"RESULT":"PROGRESS","title","진행률 회귀","changes",changes));
   if(p>0)in.put("goalId",service.feed(null,null,null,null,false).items().getFirst().id());
   command("observe",in);
   v=service.board(null,null,null,null,false,null).goals().values().iterator().next();
   assertThat(v.progress).isEqualTo(expected[p]);
  }
  assertThat(v.history).hasSize(9);
 }

 @Test void desktopConsentRetryAndReverseDelivery() throws Exception {
  var json=JsonMapper.builder().build();
  var raw=new AttentionContent(db,service,json,"DEV",true,true);
  var flag=AttentionContent.class.getDeclaredField("desktopCapture");flag.setAccessible(true);flag.set(raw,true);
  var content=proxy(raw);
  UUID device=UUID.randomUUID(),scope=UUID.randomUUID(),session=UUID.randomUUID();
  db.update("insert into attention_credentials(id,user_id,kind,device_name,namespace,token_hash,expires_at) values(?,?,'DEVICE','fixture','fixture',?,now()+interval '1 day')",device,owner,"2".repeat(64));
  content.authorizeDesktop(new AttentionContentTypes.DesktopConsent(scope,device));
  SecurityContextHolder.getContext().setAuthentication(new AttentionAuthentication(owner,device,"paired","DEVICE"));
  Instant now=Instant.now();
  UUID card=null;
  for(int n:new int[]{0,2,1}){
   var report=new AttentionContentTypes.Report("검색 구현","검색, 날짜 필터",List.of(),new AttentionContentTypes.Outcome("UNKNOWN","수행 관측 "+n),List.of(),List.of(),List.of());
   var event=new AttentionContentTypes.DesktopSubmission("work-goal.v2",scope,UUID.randomUUID(),session,"turn-1",new String[]{"START","PROGRESS","STOP"}[n],n,now.plusSeconds(n),true,false,report,null,null);
   byte[] body=json.writeValueAsBytes(event);
   var receipt=content.submitDesktop(body);
   assertThat(content.submitDesktop(body).itemId()).isEqualTo(receipt.itemId());
   if(card!=null)assertThat(receipt.itemId()).isEqualTo(card);
   card=receipt.itemId();
  }
  SecurityContextHolder.clearContext();
  var view=service.board(null,null,null,null,false,null).goals().get(card);
  assertThat(view.history).hasSize(3);
  assertThat(view.phase).isEqualTo("RESULT");assertThat(view.progress).isZero();assertThat(view.total).isEqualTo(2);
  service.chatConsent(true);
  var planned=command("observe",Map.of("phase","START","conversationId","planning-room","fact","검색 기획","title","검색"));
  UUID plannedId=UUID.fromString(planned.get("goalId").toString());
  var transfer=new AttentionGoals.Rebind(UUID.randomUUID(),view.history.getFirst().id(),plannedId,service.revision());
  service.linkGoal(card,transfer);
  var merged=service.board(null,null,null,null,false,null);
  assertThat(merged.goals().get(plannedId).links).hasSize(2);
  assertThat(merged.feed().items()).hasSize(1);
  assertThat(service.feed(null,null,"CODEX_DESKTOP",null,false).items()).extracting(Item::id).containsExactly(plannedId);
  assertThat(service.feed(null,null,"CHATGPT",null,false).items()).extracting(Item::id).containsExactly(plannedId);
  service.linkGoal(plannedId,new AttentionGoals.Rebind(UUID.randomUUID(),view.history.getFirst().id(),null,service.revision()));
  assertThat(service.board(null,null,null,null,false,null).feed().items()).hasSize(2);
  content.revokeDesktop(scope);
  SecurityContextHolder.getContext().setAuthentication(new AttentionAuthentication(owner,device,"paired","DEVICE"));
  assertThatThrownBy(()->content.requireDesktopConsent(scope)).hasMessage("DESKTOP_CONSENT_REQUIRED");
 }
 @Test void naturalChangesAndActivityPages() {
  assertThat(AttentionGoals.requirements("주간 독서 기록 화면에 검색과 날짜 필터를 넣고 싶어요. 두 기능을 기획해 주세요."))
      .extracting(AttentionGoals.Change::name).containsExactly("검색","날짜 필터");
  for(String s:List.of("ㅇㅇ 그렇게 가자","아 모바일에서 초기화 버튼도 넣어줘","날짜 필터는 이번엔 빼자","아까 뺀 날짜 필터 다시 살려줘","이거 다시 한번 체크해봐","검색어 지우는 기능까지 포함해줘","PC 쪽은 그대로 두고 모바일만 수정하자","검증에서 실패한 것만 다시 해줘","아직 배포하지 말고 결과만 정리해줘"))
     assertThat(AttentionGoals.continuation(s)).as(s).isTrue();
  assertThat(AttentionGoals.continuation("다른 프로젝트를 기획해 주세요")).isFalse();
  assertThat(AttentionGoals.requirements("날짜 필터는 이번엔 빼자")).containsExactly(new AttentionGoals.Change("날짜 필터","EXCLUDED",null));
  assertThat(AttentionGoals.requirements("아까 뺀 날짜 필터 다시 살려줘")).containsExactly(new AttentionGoals.Change("날짜 필터","OPEN",null));
  assertThat(AttentionGoals.requirements("PC 쪽은 그대로 두고 모바일만 수정하자")).isEmpty();
  assertThat(AttentionGoals.requirements("아직 배포하지 말고 결과만 정리해줘")).isEmpty();
  service.chatConsent(true);
  var response=command("observe",Map.of("phase","START","title","독서","fact","검색, 날짜 필터"));
  UUID id=UUID.fromString(response.get("goalId").toString());
  for(int n=0;n<42;n++)command("observe",Map.of("phase","PROGRESS","goalId",id,"conversationId","synthetic-room","fact","추가 변경 "+n));
  var view=service.board(null,"추가 변경 39",null,null,false,null).goals().get(id);
  assertThat(view.activityCount).isEqualTo(43);
  assertThat(view.history).hasSize(40);
  var older=service.goalHistory(id,40,service.revision());
  assertThat(older).hasSize(3).doesNotContainAnyElementsOf(view.history);
  assertThat(older.getLast().event().fact()).isEqualTo("검색, 날짜 필터");
  assertThatThrownBy(()->service.goalHistory(id,40,service.revision()-1)).hasMessage("QUEUE_CHANGED");
 }

 @Test void intakeDoesNotLeakAnotherOwnersActivityOrClaimLiveConnection() {
  var different=proxy(new AttentionService(db,()->other,JsonMapper.builder().build()));
  assertThat(service.intake()).isEqualTo(new AttentionService.Intake(false,null,null));
  service.chatConsent(true);
  assertThat(service.intake()).isEqualTo(new AttentionService.Intake(true,null,null));
  command("observe",Map.of("title","필터","phase","START","fact","검색"));
  var received=service.intake();
  assertThat(received.chat().receivedAt()).isNotNull();
  assertThat(received.desktop()).isNull();
  assertThat(different.intake()).isEqualTo(new AttentionService.Intake(false,null,null));
  service.chatConsent(false);
  assertThat(service.intake()).isEqualTo(new AttentionService.Intake(false,received.chat(),null));
  SecurityContextHolder.getContext().setAuthentication(new AttentionAuthentication(owner,UUID.randomUUID(),"device","DEVICE"));
  assertThatThrownBy(service::intake).isInstanceOf(AttentionException.class);
 }

 @Test void ownerScopedBoundary() throws Exception {
  Instant oldTime=Instant.now().minusSeconds(60);
  var first=create("a");
  var second=create("b");
  service.hide(second.id(),new Action(UUID.randomUUID(),second.revision(),second.source().generation()));
  var completed=create("c");
  service.group(completed.id(),new Group(UUID.randomUUID(),completed.revision(),completed.source().generation(),"COMPLETED"));
  foreign.command("create",Map.of("title","other","requestId",UUID.randomUUID().toString()));
  String cutover=Files.readString(Path.of("../ops/attention-cutover.sql"));
  service.chatConsent(true);
  UUID project=UUID.randomUUID(),task=UUID.randomUUID();
  db.update("insert into projects(id,user_id,name) values(?,?,?)",project,owner,"독서");
  db.update("insert into work_tasks(id,user_id,project_id) values(?,?,?)",task,owner,project);
  db.update("update attention_items set project_id=?,work_task_id=? where id=?",project,task,first.id());
  long revision=service.revision();
  var tx=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(db.getDataSource()));
  Runnable apply=()->{
   db.execute("set local wq.database='postgres';set local wq.schema='"+schema+"';set local wq.owner='"+owner+"';set local wq.mode='verified-cutover-v2';set local wq.revision='"+revision+"';set local wq.counts='{\"OPEN\":1,\"COMPLETED\":1,\"DISMISSED\":1}'");
   db.execute(cutover);
  };
  tx.executeWithoutResult(s->{apply.run();s.setRollbackOnly();});
  assertThat(service.item(first.id()).action()).isEqualTo("a");
  var waiting=new java.util.concurrent.CountDownLatch(1);
  var writer=tx.execute(s->{
   apply.run();
   var future=java.util.concurrent.CompletableFuture.supplyAsync(()->{
    waiting.countDown();
    return command("observe",Map.of("conversationId","new-room","title","[독서] new","fact","new task","phase","START"));
   });
   try{assertThat(waiting.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();}catch(InterruptedException ex){throw new AssertionError(ex);}
   assertThat(service.feed(null,null,null,null,false).items()).isEmpty();
   assertThat(future.isDone()).isFalse();
   return future;
  });
  var fresh=writer.get(20,java.util.concurrent.TimeUnit.SECONDS);
  assertThat(service.item(UUID.fromString(fresh.get("goalId").toString())).projectId()).isEqualTo(project);
  assertThat(db.queryForObject("select status from work_tasks where id=?",String.class,task)).isEqualTo("WAITING");
  assertThat(db.queryForObject("select status from projects where id=?",String.class,project)).isEqualTo("ACTIVE");
  assertThat(service.history("DISMISSED",null,null).items()).isEmpty();
  assertThatThrownBy(()->service.item(first.id())).hasMessage("ITEM_NOT_FOUND");
  assertThat(db.queryForObject("select count(*) from attention_items where user_id=?",Long.class,other)).isEqualTo(1);
  assertThatThrownBy(()->service.create(new Create(UUID.randomUUID(),first.id(),first.action(),null,"",null,first.source(),null))).isInstanceOf(org.springframework.dao.DataAccessException.class);
  assertThat(service.chatConsent(null)).isTrue();
  tx.executeWithoutResult(s->apply.run());
  assertThat(service.feed(null,null,null,null,false).items()).extracting(Item::id).containsExactly(UUID.fromString(fresh.get("goalId").toString()));
  var goals=service.goals();
  String oldThread=UUID.randomUUID().toString();
  var observation=new AttentionGoals.Event("START","새 업무",List.of(),oldThread,null,List.of(),List.of(),List.of());
  var op=UUID.randomUUID();
  assertThatThrownBy(()->tx.execute(s->goals.observe("CODEX_DESKTOP",op,oldThread+"/delayed",0,oldTime,null,"지연",null,observation,"a".repeat(64)))).hasMessage("RETIRED_EVENT");
  var freshId=UUID.randomUUID();
  var newTime=Instant.now();
  var created=tx.execute(s->goals.observe("CODEX_DESKTOP",freshId,oldThread+"/new",0,newTime,null,"새 업무",null,observation,"b".repeat(64)));
  var replay=tx.execute(s->goals.observe("CODEX_DESKTOP",freshId,oldThread+"/new",0,newTime,null,"새 업무",null,observation,"b".repeat(64)));
  assertThat(created).isEqualTo(replay);
  tx.executeWithoutResult(s->apply.run());
  assertThat(service.feed(null,null,null,null,false).items()).hasSize(2);
 }

 @Test void naturalVerdictNeverInfersFromQuestionsOrNegation(){
  for(String text:List.of("검색 테스트가 통과했나요?","검색 테스트가 실패하지 않았습니다.","검색 테스트가 통과하면 배포","테스트 통과","검색 테스트 실패 후 수정"))
    assertThat(AttentionGoals.testVerdict(text)).isNull();
  assertThat(AttentionGoals.testVerdict("검색 테스트가 실패했습니다.").state()).isEqualTo("FAILED");
  assertThat(AttentionGoals.requirements("아 이것까지 포함해줘")).isEmpty();
 }

 @Test @EnabledIfEnvironmentVariable(named="WQ_TEST_WIRE_DIR",matches=".+")
 void collectorFailureRetryAndComplete() throws Exception {
  var inputDir=Path.of(System.getenv("WQ_TEST_WIRE_DIR"));
  var json=JsonMapper.builder().build();
  var raw=new AttentionContent(db,service,json,"DEV",true,true);
  var flag=AttentionContent.class.getDeclaredField("desktopCapture");flag.setAccessible(true);flag.set(raw,true);
  var content=proxy(raw);
  var scope=UUID.fromString(json.readTree(Files.readAllBytes(inputDir.resolve("event-0.json"))).get("scopeId").asString());
  var device=UUID.randomUUID();
  db.update("insert into attention_credentials(id,user_id,kind,device_name,namespace,token_hash,expires_at) values(?,?,'DEVICE','fixture','fixture',?,now()+interval '1 day')",device,owner,"2".repeat(64));
  content.authorizeDesktop(new AttentionContentTypes.DesktopConsent(scope,device));
  UUID card=null;
  int n=0;
  for(String expected:List.of("OPEN","FAILED","OPEN","DONE")){
    var event=json.readValue(Files.readAllBytes(inputDir.resolve("event-"+n+".json")),Map.class);
    // Rebase only the wall clock so saved fixtures are newer than this isolated scope.
    event.put("producedAt",Instant.now().toString());
    byte[] payload=json.writeValueAsBytes(event);
    SecurityContextHolder.getContext().setAuthentication(new AttentionAuthentication(owner,device,"paired","DEVICE"));
    var receipt=content.submitDesktop(payload);
    assertThat(content.submitDesktop(payload).itemId()).isEqualTo(receipt.itemId());
    SecurityContextHolder.clearContext();
    if(card==null)card=receipt.itemId();
    assertThat(receipt.itemId()).isEqualTo(card);
    var board=service.board(null,null,null,null,false,null);
    assertThat(board.feed().items()).hasSize(1);
    var view=board.goals().get(card);
    assertThat(view.steps).hasSize(1);
    assertThat(view.steps.getFirst().state()).isEqualTo(expected);
    assertThat(view.activityCount).isEqualTo(n+1);
    assertThat(view.progress).isEqualTo(n==3?100:0);
    if(n==1)assertThat(view.report.get("다음 행동")).contains("수정");
    if(n>=1)assertThat(view.history).extracting(row->row.event().phase()).contains("FAILED");
    assertThat(service.intake().desktop()).isNotNull();
    n++;
  }
 }

 @Test void kafkaReceiptIsAtomicLeasedAndReplaySafe() throws Exception {
  db.execute(Files.readString(Path.of("src/main/resources/db/migration/R__wq_kafka_delivery.sql")));
  var channel=new AttentionKafkaDelivery(db,"unused","test","test");
  var item=create("owned test").id();
  var event=UUID.randomUUID();
  var tx=new org.springframework.transaction.support.TransactionTemplate(
    new DataSourceTransactionManager(db.getDataSource()));
  Runnable record=()->{
   db.update("""
    insert into attention_goal_events(user_id,item_id,origin,event_id,fingerprint,stream,version,occurred_at,payload)
    values(?,?,'USER',?,repeat('a',64),'test',0,now(),'{}'::jsonb)
    """,owner,item,event);
   channel.append(owner,"USER",event);
  };
  tx.executeWithoutResult(status->{record.run();status.setRollbackOnly();});
  assertThat(channel.claim()).isEmpty();
  tx.executeWithoutResult(status->record.run());
  var claimed=channel.claim();
  assertThat(claimed).hasSize(1);
  var first=claimed.getFirst();
  assertThat(channel.claim()).isEmpty();
  String value="v1:"+first.id();
  channel.receive(UUID.randomUUID().toString(),value);
  db.update("update attention_kafka_delivery set next_attempt=now() where delivery_id=?",first.id());
  assertThat(channel.claim().getFirst().attempts()).isEqualTo(2);
  channel.receive(item.toString(),value);
  var check="select consumed_at from attention_kafka_delivery where delivery_id=?";
  var receipt=db.queryForObject(check,Timestamp.class,first.id());
  assertThat(receipt).isNotNull();
  channel.receive(item.toString(),value);
  assertThat(db.queryForObject(check,Timestamp.class,first.id())).isEqualTo(receipt);
  db.update("delete from attention_goal_events where user_id=? and event_id=?",owner,event);
  channel.receive(item.toString(),value);
  assertThat(db.queryForObject("select count(*) from attention_kafka_delivery",Integer.class)).isZero();
  channel.shutdown();
 }
}
