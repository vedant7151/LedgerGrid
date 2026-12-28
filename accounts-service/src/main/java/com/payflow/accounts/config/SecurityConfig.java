package com.payflow.accounts.config;

import com.payflow.accounts.security.JwtAuthFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * Stateless JWT-based security for accounts-service.
 * Accepts Supabase Auth ES256 tokens for end users and HS256 tokens for internal
 * service-to-service calls.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final JwtAuthFilter jwtAuthFilter;
    private final boolean actuatorPublic;
    private final boolean swaggerPublic;

    public SecurityConfig(
            JwtAuthFilter jwtAuthFilter,
            @Value("${security.actuator-public:false}") boolean actuatorPublic,
            @Value("${security.swagger-public:false}") boolean swaggerPublic) {
        this.jwtAuthFilter = jwtAuthFilter;
        this.actuatorPublic = actuatorPublic;
        this.swaggerPublic = swaggerPublic;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        return http
                .cors(Customizer.withDefaults())
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
                        .accessDeniedHandler((req, res, denied) -> res.setStatus(HttpStatus.FORBIDDEN.value()))
                )
                .authorizeHttpRequests(auth -> {
                    // Always allow PaaS liveness/readiness probes
                    auth.requestMatchers("/actuator/health", "/actuator/health/**").permitAll();
                    if (actuatorPublic) {
                        auth.requestMatchers("/actuator/**").permitAll();
                    } else {
                        auth.requestMatchers("/actuator/**").hasAnyRole("ADMIN", "SERVICE");
                    }
                    if (swaggerPublic) {
                        auth.requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**").permitAll();
                    } else {
                        auth.requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**").hasRole("ADMIN");
                    }
                    // Direct balance mutations are restricted to internal service calls or admins
                    auth.requestMatchers("/accounts/*/debit", "/accounts/*/credit").hasAnyRole("SERVICE", "ADMIN");
                    // Everything else requires a valid JWT
                    auth.anyRequest().authenticated();
                })
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }
}
