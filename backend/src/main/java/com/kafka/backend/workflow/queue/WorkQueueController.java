
package com.kafka.backend.workflow.queue;

import tools.jackson.databind.JsonNode;

import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.workflow.attention.AttentionException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.DeferredResult;

import java.util.*;

import static com.kafka.backend.workflow.queue.WorkQueueIntake.rejected;

@RestController
@RequestMapping(WorkQueueConfig.WEB)
public class WorkQueueController {
    private static final String BRIDGE_OWNER = "X-Work-Queue-Owner";
    private final WorkQueueConfig config;
    private final WorkQueueIntake intake;
    private final WorkQueueRelay relay;
    private final CurrentUserProvider users;


    public WorkQueueController(WorkQueueConfig config,WorkQueueIntake intake,WorkQueueRelay relay,
            CurrentUserProvider users) {
        this.config=config; this.intake=intake; this.relay=relay; this.users=users;
    }

    @GetMapping("/mode")
    public Map<String,Boolean> mode() { return Map.of("enabled",config.enabled && config.visibleTo(users.getCurrentUserId()),"legacyPaused",config.legacyPaused); }

    @GetMapping("/status")
    public Map<String,Object> status() {
        UUID owner=owner();
        return Map.of("online",relay.online(owner),"receipts",intake.pending(owner),"hosted",config.hosted());
    }

    @PostMapping("/events")
    public Map<String,Object> manual(@RequestBody JsonNode input) {
        return intake.accept(owner(),"HUMAN",input);
    }

    @GetMapping("/receipt")
    public Map<String,Object> receipt(@RequestParam UUID requestId) {
        return find(owner(),"HUMAN",requestId);
    }

    @PostMapping("/relay")
    public DeferredResult<ResponseEntity<?>> relay(@RequestBody JsonNode input) {
        UUID owner=owner();
        String operation=WorkQueueIntake.field(input,"operation",24,true);
        if (!Set.of("BOARD","DETAIL","EDIT","CHECK","MEMO","STATUS","PIN","LINKS","TRASH","RESTORE","DELETE","MERGE")
                .contains(operation)) throw rejected(400,"UNKNOWN_OPERATION");
        if (input.toString().length()>32000) throw rejected(400,"PAYLOAD_TOO_LARGE");
        String project=WorkQueueIntake.field(input,"projectId",36,false);
        if (project!=null) intake.validateProject(owner,WorkQueueIntake.uuid(project));
        var response=new DeferredResult<ResponseEntity<?>>(relay.timeoutMillis()+1000,
                error(504,"RESULT_UNKNOWN"));
        relay.request(owner,input).whenComplete((result,failure)->{
            if (failure!=null) response.setResult(error(504,"RESULT_UNKNOWN"));
            else response.setResult(ResponseEntity.status(result.path("status").asInt(502))
                    .cacheControl(CacheControl.noStore()).body(result.path("data")));
        });
        return response;
    }

    @PostMapping("/bridge/owners")
    public Map<String,Object> owners(@RequestHeader(value="X-Work-Queue-Worker",required=false) String token,
            @RequestBody JsonNode input) {
        config.requireTransport(token,true);
        if (!config.hosted()) throw rejected(404,"HOSTED_WORKER_DISABLED");
        requireEnvironment(input);
        relay.hostedHeartbeat();
        var owners=relay.waitingOwners();
        owners.addAll(intake.waitingOwners());
        owners.removeIf(owner -> !config.visibleTo(owner));
        return Map.of("version",1,"environment",intake.environment(),"owners",owners);
    }

    @PostMapping("/bridge/poll")
    public Map<String,Object> poll(@RequestHeader(value="X-Work-Queue-Worker",required=false) String token,
            @RequestHeader(value=BRIDGE_OWNER,required=false) String ownerHeader,@RequestBody JsonNode input) {
        UUID owner=workerOwner(token,ownerHeader);
        requireEnvironment(input);
        return Map.of("version",1,"ownerId",owner,"environment",intake.environment(),
                "events",intake.pull(owner),"requests",relay.poll(owner));
    }

    @PostMapping("/bridge/ack")
    public ResponseEntity<Void> ack(@RequestHeader(value="X-Work-Queue-Worker",required=false) String token,
            @RequestHeader(value=BRIDGE_OWNER,required=false) String ownerHeader,@RequestBody List<JsonNode> input) {
        intake.feedback(workerOwner(token,ownerHeader),input);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/bridge/answer")
    public ResponseEntity<Void> answer(@RequestHeader(value="X-Work-Queue-Worker",required=false) String token,
            @RequestHeader(value=BRIDGE_OWNER,required=false) String ownerHeader,@RequestBody JsonNode input) {
        UUID owner=workerOwner(token,ownerHeader);
        relay.answer(owner,WorkQueueIntake.uuid(input.path("id").asText()),input.path("result"));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/bridge/registrations")
    public ResponseEntity<Void> registrations(@RequestHeader(value="X-Work-Queue-Worker",required=false) String token,
            @RequestHeader(value=BRIDGE_OWNER,required=false) String ownerHeader,@RequestBody JsonNode input) {
        UUID owner=workerOwner(token,ownerHeader);
        if (!input.path("registrations").isArray() || input.path("registrations").size()>200)
            throw rejected(400,"INVALID_REGISTRATIONS");
        intake.updateRegistration(owner,input);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/codex/events")
    public Map<String,Object> codex(@RequestHeader(value="X-Work-Queue-Codex",required=false) String token,
            @RequestBody JsonNode input) {
        return intake.accept(config.ownerFor(token,false),"CODEX",input);
    }

    @GetMapping("/codex/receipt")
    public Map<String,Object> codexReceipt(@RequestHeader(value="X-Work-Queue-Codex",required=false) String token,
            @RequestParam UUID requestId) {
        return find(config.ownerFor(token,false),"CODEX",requestId);
    }

    private void requireEnvironment(JsonNode input) {
        if (!intake.environment().equals(input.path("environment").asText()))
            throw rejected(403,"WRONG_ENVIRONMENT");
    }

    private UUID workerOwner(String token,String ownerHeader) {
        config.requireTransport(token,true);
        return config.workerOwner(ownerHeader);
    }

    private UUID owner() {
        return config.authorizeOwner(users.getCurrentUserId());
    }

    private Map<String,Object> find(UUID owner,String actor,UUID id) {
        var result=intake.receipt(owner,actor,id);
        return result==null?Map.of("status","UNKNOWN"):result;
    }

    @ExceptionHandler(AttentionException.class)
    ResponseEntity<Map<String,String>> denied(AttentionException e) { return error(e.status(),e.code()); }

    private static ResponseEntity<Map<String,String>> error(int status,String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code",code));
    }
}
