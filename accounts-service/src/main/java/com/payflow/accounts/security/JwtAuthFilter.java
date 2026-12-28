package com.payflow.accounts.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Reads the {@code Authorization: Bearer <token>} header, validates Supabase ES256 JWTs
 * via {@link SupabaseJwksValidator} (reading roles strictly from {@code app_metadata.role})
 * or falls back to internal/dev HS256 JWTs via {@link JwtUtil}.
 */
@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    private final JwtUtil jwtUtil;
    private final SupabaseJwksValidator supabaseJwksValidator;

    public JwtAuthFilter(JwtUtil jwtUtil, SupabaseJwksValidator supabaseJwksValidator) {
        this.jwtUtil = jwtUtil;
        this.supabaseJwksValidator = supabaseJwksValidator;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain)
            throws ServletException, IOException {

        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7);
            try {
                Claims claims;
                String principal;
                String role;
                if (supabaseJwksValidator.isEnabled() && supabaseJwksValidator.isEs256Token(token)) {
                    claims = supabaseJwksValidator.validate(token);
                    principal = supabaseJwksValidator.extractPrincipal(claims);
                    role = supabaseJwksValidator.extractRole(claims);
                } else {
                    claims = jwtUtil.validate(token);
                    principal = claims.getSubject();
                    role = claims.get("role", String.class);
                }
                List<SimpleGrantedAuthority> authorities = role != null
                        ? List.of(new SimpleGrantedAuthority("ROLE_" + role.toUpperCase()))
                        : List.of();

                UsernamePasswordAuthenticationToken auth =
                        new UsernamePasswordAuthenticationToken(principal, null, authorities);
                SecurityContextHolder.getContext().setAuthentication(auth);
            } catch (JwtException e) {
                // Invalid / expired — let the request proceed unauthenticated;
                // SecurityConfig will reject protected routes with 401.
                SecurityContextHolder.clearContext();
            }
        }

        filterChain.doFilter(request, response);
    }
}
