
package com.kafka.backend.workflow.queue;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import com.kafka.backend.workflow.attention.AttentionException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

import static com.kafka.backend.workflow.queue.WorkQueueIntake.rejected;

@Configuration(proxyBeanMethods=false)
public class WorkQueueConfig {
    static final String WEB="/api/workflow/work-queue";
    static final String BRIDGE=WEB+"/bridge";
    static final String HOOK=WEB+"/codex";
    public final boolean enabled;
    public final boolean legacyPaused;
    final boolean hostedDev;
    private final UUID owner;
    private final String workerToken;
    private final String hookToken;

    public WorkQueueConfig(@Value("${app.work-queue.enabled:false}") boolean enabled,
            @Value("${app.work-queue.legacy-paused:false}") boolean legacyPaused,
            @Value("${app.work-queue.owner:}") String owner,
            @Value("${app.work-queue.worker-token:}") String workerToken,
            @Value("${app.work-queue.hook-token:}") String hookToken,
            @Value("${app.work-queue.hosted-dev:false}") boolean hostedDev,
            Environment environment) {
        if (hostedDev && !environment.acceptsProfiles(Profiles.of("hosted-dev & !prod")))
            throw new IllegalArgumentException("Hosted work queue requires the hosted-dev profile");
        this.enabled=enabled;
        this.hostedDev=hostedDev;
        this.legacyPaused=(enabled && !hostedDev) || legacyPaused;
        this.owner=owner.isBlank()?null:WorkQueueIntake.uuid(owner);
        this.workerToken=workerToken;
        this.hookToken=hookToken;
        if (enabled && workerToken.length()<32)
            throw new IllegalArgumentException("Work queue requires a worker credential");
        if (enabled && !hostedDev && (this.owner==null || hookToken.length()<32 || workerToken.equals(hookToken)))
            throw new IllegalArgumentException("Work queue requires an owner and distinct worker/Codex credentials");
    }

    void requireEnabled() { if (!enabled) throw rejected(404,"WORK_QUEUE_DISABLED"); }

    UUID authorizeOwner(UUID caller) {
        requireEnabled();
        if (!hostedDev && !caller.equals(owner)) throw rejected(403,"OWNER_REQUIRED");
        return caller;
    }

    UUID ownerFor(String token,boolean worker) {
        requireTransport(token,worker);
        return owner;
    }

    UUID workerOwner(String ownerHeader) {
        if (!hostedDev) return owner;
        if (ownerHeader==null) throw rejected(400,"OWNER_REQUIRED");
        return WorkQueueIntake.uuid(ownerHeader);
    }

    void requireTransport(String token,boolean worker) {
        requireEnabled();
        if (hostedDev && !worker) throw rejected(404,"AI_CAPTURE_DISABLED");
        String expected=worker?workerToken:hookToken;
        if (token==null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8))) throw rejected(401,"CREDENTIAL_REQUIRED");
    }

    private static boolean transport(HttpServletRequest request) {
        String p=request.getRequestURI().substring(request.getContextPath().length());
        return p.equals(BRIDGE+"/owners") || p.equals(BRIDGE+"/poll") || p.equals(BRIDGE+"/ack") || p.equals(BRIDGE+"/answer") || p.equals(BRIDGE+"/registrations")
                || p.equals(HOOK+"/events") || p.equals(HOOK+"/receipt");
    }

    // These exact endpoints perform their own role-specific authentication before accessing state.
    @Bean @Order(-3)
    SecurityFilterChain workQueueTransport(HttpSecurity http) throws Exception {
        return http.securityMatcher(WorkQueueConfig::transport)
                .csrf(c->c.disable()).requestCache(c->c.disable())
                .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new OncePerRequestFilter() {
                    @Override
                    protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
                            throws ServletException,IOException {
                        boolean worker=request.getRequestURI().startsWith(request.getContextPath()+BRIDGE+"/");
                        try {
                            requireTransport(request.getHeader(worker?"X-Work-Queue-Worker":"X-Work-Queue-Codex"),worker);
                        } catch (AttentionException e) {
                            response.setStatus(e.status());
                            response.setContentType("application/json");
                            response.setHeader("Cache-Control","no-store");
                            response.getWriter().write("{\"code\":\""+e.code()+"\"}");
                            return;
                        }
                        chain.doFilter(request,response);
                    }
                },AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(a->a.anyRequest().permitAll()).build();
    }
}
