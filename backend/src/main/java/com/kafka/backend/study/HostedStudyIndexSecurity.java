package com.kafka.backend.study;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name = "app.study-index.enabled", havingValue = "true")
class HostedStudyIndexSecurity {
    @Bean
    @Order(5)
    SecurityFilterChain studyIndexExportChain(HttpSecurity http) throws Exception {
        return http.securityMatcher("/api/study-context/v1/export", "/api/study-context/v1/export/stamp")
            .csrf(AbstractHttpConfigurer::disable)
            .securityContext(AbstractHttpConfigurer::disable)
            .requestCache(AbstractHttpConfigurer::disable)
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth.requestMatchers(HttpMethod.GET,
                "/api/study-context/v1/export", "/api/study-context/v1/export/stamp").permitAll()
                .anyRequest().denyAll()).build();
    }
}
