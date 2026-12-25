
package com.kafka.backend.workflow.queue;

import tools.jackson.databind.ObjectMapper;
import com.kafka.backend.common.CurrentUserProvider;
import com.kafka.backend.workflow.attention.AttentionException;
import org.springframework.stereotype.Component;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.*;

@Component
public class WorkQueueChat {
    private final WorkQueueConfig config;
    private final WorkQueueIntake intake;
    private final CurrentUserProvider users;
    private final ObjectMapper json;
    private final boolean requireDelegation;

    public WorkQueueChat(WorkQueueConfig config,WorkQueueIntake intake,CurrentUserProvider users,ObjectMapper json,Environment environment) {
        this.config=config;
        this.intake=intake;
        this.users=users;
        this.json=json;
        requireDelegation=environment.acceptsProfiles(Profiles.of("prod","hosted-dev"));
    }

    public boolean enabled() { return config.enabled && !config.hostedDev; }

    public Map<String,Object> observe(Map<String,Object> args) {
        var input=json.valueToTree(args);
        String phase=input.path("phase").asText();
        if ("START".equals(phase) && !input.path("explicitRegistration").asBoolean(false))
            throw new AttentionException(400,"EXPLICIT_REGISTRATION_REQUIRED");
        if ("LINK".equals(phase) && !input.path("explicitRegistration").asBoolean(false))
            throw new AttentionException(400,"EXPLICIT_LINK_REQUIRED");
        var accepted=new LinkedHashMap<>(intake.accept(owner(),"CHATGPT",input));
        accepted.put("handoff","WQ-GOAL="+accepted.get("goalId"));
        return Map.of("data",accepted);
    }

    public Map<String,Object> receipt(UUID requestId) {
        var data=intake.receipt(owner(),"CHATGPT",requestId);
        return Map.of("data",data==null?Map.of("status","UNKNOWN"):data);
    }

    private UUID owner() {
        if (!enabled()) throw new AttentionException(404,"AI_CAPTURE_DISABLED");
        var auth=SecurityContextHolder.getContext().getAuthentication();
        if (requireDelegation && (!(auth instanceof JwtAuthenticationToken jwt)
                || !jwt.getTokenAttributes().containsKey("client_id")))
            throw new AttentionException(403,"ORBIT_DELEGATION_REQUIRED");
        return config.authorizeOwner(users.getCurrentUserId());
    }

    public void requireLegacy() {
        if (config.legacyPaused) throw new AttentionException(409,"LEGACY_QUEUE_DISABLED");
    }
}
