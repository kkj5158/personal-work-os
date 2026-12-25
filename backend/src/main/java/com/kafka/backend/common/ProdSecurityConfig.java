package com.kafka.backend.common;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;
import com.kafka.backend.orbit.OrbitDelegatedAccessPolicy;
import org.springframework.security.authorization.AuthorizationDecision;

/**
 * Production security configuration: every {@code /api/**} request must
 * carry a valid Supabase-issued JWT (signature, expiration, and issuer all
 * verified — see {@link #jwtDecoder}); {@code /actuator/health} stays
 * public for platform health checks. {@code @Profile("prod")} restricted —
 * dev uses {@link DevSecurityConfig} (no authentication) instead.
 * <p>
 * The verified JWT's {@code sub} claim becomes the current user id via
 * {@link ProdCurrentUserProvider} — every existing ownership check
 * downstream is unchanged, since it already only ever trusts
 * {@link CurrentUserProvider}, never a client-supplied id.
 */
@Configuration
@EnableWebSecurity
@Profile({"prod", "hosted-dev"})
public class ProdSecurityConfig {

    private final String jwksUri;
    private final String issuer;
    private final List<String> allowedOrigins;

    public ProdSecurityConfig(
            @Value("${app.supabase.jwks-uri}") String jwksUri,
            @Value("${app.supabase.issuer}") String issuer,
            @Value("${app.cors.allowed-origins}") List<String> allowedOrigins
    ) {
        this.jwksUri = jwksUri;
        this.issuer = issuer;
        this.allowedOrigins = allowedOrigins;
    }

    @Bean
    public OrbitDelegatedAccessPolicy orbitDelegatedAccessPolicy(
            @Value("${app.orbit.oauth-client-ids:}") String clients) {
        return new OrbitDelegatedAccessPolicy(clients);
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, OrbitDelegatedAccessPolicy delegated,
            @Value("${app.orbit.money-issuer:}") String moneyIssuer,
            @Value("${app.orbit.money-audience:}") String moneyAudience,
            @Value("${app.work-queue.orbit-audience:}") String queueAudience) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health").permitAll()
                        .requestMatchers("/api/**").access((authentication, context) ->
                                new AuthorizationDecision(delegated.allowed(authentication.get(),
                                        context.getRequest().getMethod(), context.getRequest().getServletPath())))
                        .anyRequest().denyAll()
                )
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt -> jwt.decoder(jwtDecoder())))
                .addFilterAfter(new com.kafka.backend.orbit.OrbitMoneyProofFilter(moneyIssuer,moneyAudience,queueAudience),
                        org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter.class);
        return http.build();
    }

    /**
     * Explicit signature (via the project's own JWKS — Supabase's
     * asymmetric ES256 signing key), expiration, and issuer validation.
     * Built manually (rather than {@code spring.security.oauth2
     * .resourceserver.jwt.issuer-uri}, which triggers OIDC discovery) so
     * only the JWKS endpoint is ever called, with no assumption that
     * Supabase exposes a full OIDC discovery document.
     * <p>
     * {@code .jwsAlgorithm(SignatureAlgorithm.ES256)} is required, not
     * cosmetic: {@link NimbusJwtDecoder.JwkSetUriJwtDecoderBuilder#build()}
     * only trusts RS256 when no algorithm is configured explicitly, so a
     * real Supabase-issued ES256 token was being rejected before signature
     * verification even ran ("Another algorithm expected, or no matching
     * key(s) found" — Nimbus's key-selector error for a JWS algorithm the
     * decoder was never told to accept). Pinning to exactly ES256 (rather
     * than, say, accepting several algorithms) matches Supabase's actual
     * signing key and is stricter than the accidental previous state, not
     * looser.
     */
    @Bean
    public JwtDecoder jwtDecoder() {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwksUri)
                .jwsAlgorithm(SignatureAlgorithm.ES256)
                .build();
        OAuth2TokenValidator<Jwt> withIssuer =
                JwtValidators.createDefaultWithValidators(new JwtTimestampValidator(), new JwtIssuerValidator(issuer),
                        new JwtClaimValidator<List<String>>("aud", audiences -> audiences != null && audiences.contains("authenticated")));
        decoder.setJwtValidator(withIssuer);
        return decoder;
    }

    private CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(allowedOrigins);
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setExposedHeaders(List.of("ETag"));

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
