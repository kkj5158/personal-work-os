
package com.kafka.backend.workflow.queue;

import tools.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static com.kafka.backend.workflow.queue.WorkQueueIntake.rejected;

/** Results live only until the waiting HTTPS request returns. */
@Component
public class WorkQueueRelay {
    private record Request(UUID owner,JsonNode body,CompletableFuture<JsonNode> result) {}
    private final ConcurrentMap<UUID,Request> requests = new ConcurrentHashMap<>();
    private final ConcurrentMap<UUID,Instant> heartbeats = new ConcurrentHashMap<>();
    private final Semaphore slots = new Semaphore(64);
    private final WorkQueueIntake intake;
    private final WorkQueueConfig config;
    private volatile Instant hostedHeartbeat=Instant.EPOCH;

    public WorkQueueRelay(WorkQueueIntake intake,WorkQueueConfig config) {
        this.intake=intake;
        this.config=config;
    }

    public void hostedHeartbeat() { hostedHeartbeat=Instant.now(); }

    public Set<UUID> waitingOwners() {
        var owners = new LinkedHashSet<UUID>();
        for (var request : requests.values())
            if (!request.result().isDone()) owners.add(request.owner());
        return owners;
    }

    public boolean online(UUID owner) {
        Instant last=config.hostedDev?hostedHeartbeat:heartbeats.getOrDefault(owner,Instant.EPOCH);
        return last.plusSeconds(18).isAfter(Instant.now());
    }

    public List<Map<String,Object>> poll(UUID owner) {
        if (!config.hostedDev) heartbeats.put(owner,Instant.now());
        return requests.entrySet().stream().filter(e -> e.getValue().owner().equals(owner)
                  && !e.getValue().result().isDone()).limit(16)
                .map(e -> Map.<String,Object>of("id",e.getKey(),"body",e.getValue().body())).toList();
    }

    public void answer(UUID owner,UUID id,JsonNode result) {
        var request = requests.get(id);
        if (request==null || !request.owner().equals(owner)) return;
        synchronized (request) {
            if (!request.result().isDone()) {
                intake.updateRegistration(owner,result);
                request.result().complete(result);
            }
        }
    }

    public long timeoutMillis() { return Duration.ofSeconds(12).toMillis(); }

    public CompletableFuture<JsonNode> request(UUID owner,JsonNode body) {
        if (!online(owner)) throw rejected(503,config.hostedDev?"WORKER_OFFLINE":"DESKTOP_OFFLINE");
        if (!slots.tryAcquire()) throw rejected(503,"RELAY_BUSY");
        UUID id=UUID.randomUUID();
        var request=new Request(owner,body,new CompletableFuture<>());
        requests.put(id,request);
        request.result().orTimeout(timeoutMillis(),TimeUnit.MILLISECONDS).whenComplete((value,error)->{
            requests.remove(id,request);
            slots.release();
        });
        return request.result();
    }
}
