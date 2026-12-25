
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
    final boolean hostedProd;
    final boolean chatgptCapture;
    final boolean codexCapture;
    private final UUID owner;
    private final String workerToken;
    private final String hookToken;

    public WorkQueueConfig(@Value("${app.work-queue.enabled:false}") boolean enabled,
            @Value("${app.work-queue.legacy-paused:false}") boolean legacyPaused,
            @Value("${app.work-queue.owner:}") String owner,
            @Value("${app.work-queue.worker-token:}") String workerToken,
            @Value("${app.work-queue.hook-token:}") String hookToken,
            @Value("${app.work-queue.hosted-dev:false}") boolean hostedDev,
            @Value("${app.work-queue.hosted-prod:false}") boolean hostedProd,
            @Value("${app.work-queue.chatgpt-capture:false}") boolean chatgptCapture,
            @Value("${app.work-queue.codex-capture:false}") boolean codexCapture,
            @Value("${app.work-queue.environment:dev}") String queueEnvironment,
            Environment environment) {
        if (hostedDev && !environment.acceptsProfiles(Profiles.of("hosted-dev & !prod")))
            throw new IllegalArgumentException("Hosted work queue requires the hosted-dev profile");
        if (hostedProd && (hostedDev || !queueEnvironment.equals("prod")
                || !environment.acceptsProfiles(Profiles.of("prod & !hosted-dev"))))
            throw new IllegalArgumentException("Railway production work queue requires the isolated prod scope");
        this.enabled=enabled;
        this.hostedDev=hostedDev;
        this.hostedProd=hostedProd;
        boolean standalone=!hosted();
        this.chatgptCapture=enabled && (chatgptCapture || standalone);
        this.codexCapture=enabled && (codexCapture || standalone);
        this.legacyPaused=(enabled && standalone) || legacyPaused;
        this.owner=owner.isBlank()?null:WorkQueueIntake.uuid(owner);
        this.workerToken=workerToken;
        this.hookToken=hookToken;
        if (enabled && workerToken.length()<32)
            throw new IllegalArgumentException("Work queue requires a worker credential");
        if (enabled && (!hostedDev || this.codexCapture) && this.owner==null)
            throw new IllegalArgumentException("Work queue requires an owner for this scope");
        if (this.codexCapture && (hookToken.length()<32 || workerToken.equals(hookToken)))
            throw new IllegalArgumentException("Work queue requires distinct worker/Codex credentials");
    }

    void requireEnabled() { if (!enabled) throw rejected(404,"WORK_QUEUE_DISABLED"); }

    boolean hosted() { return hostedDev || hostedProd; }

    boolean visibleTo(UUID caller) { return enabled && (hostedDev || caller.equals(owner)); }

    UUID authorizeOwner(UUID caller) {
        requireEnabled();
        if (!visibleTo(caller)) throw rejected(403,"OWNER_REQUIRED");
        return caller;
    }

    UUID ownerFor(String token,boolean worker) {
        requireTransport(token,worker);
        return owner;
    }

    UUID workerOwner(String ownerHeader) {
        if (!hosted()) return owner;
        if (ownerHeader==null) throw rejected(400,"OWNER_REQUIRED");
        return authorizeOwner(WorkQueueIntake.uuid(ownerHeader));
    }

    void requireTransport(String token,boolean worker) {
        requireEnabled();
        if (!worker && !codexCapture) throw rejected(404,"AI_CAPTURE_DISABLED");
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
