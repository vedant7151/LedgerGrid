package com.payflow.transactions.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Validates Supabase Auth ES256 JWTs against the project's JWKS endpoint.
 * Extracts roles strictly from {@code app_metadata.role} (never user-editable {@code user_metadata}).
 */
@Component
public class SupabaseJwksValidator {

    private static final Logger log = LoggerFactory.getLogger(SupabaseJwksValidator.class);
    private static final Duration CACHE_TTL = Duration.ofHours(1);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String jwksUrl;
    private final String expectedIssuer;
    private final HttpClient httpClient;
    private final Map<String, PublicKey> keysByKid = new ConcurrentHashMap<>();
    private volatile Instant lastFetchedAt = Instant.EPOCH;

    public SupabaseJwksValidator(
            @Value("${supabase.auth.jwks-url:}") String jwksUrl,
            @Value("${supabase.auth.issuer:}") String expectedIssuer) {
        this.jwksUrl = jwksUrl == null ? "" : jwksUrl.strip();
        this.expectedIssuer = expectedIssuer == null ? "" : expectedIssuer.strip();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public boolean isEnabled() {
        return !jwksUrl.isBlank();
    }

    /** Returns true if the token header declares ES256 (Supabase asymmetric signing). */
    public boolean isEs256Token(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) {
                return false;
            }
            byte[] headerBytes = Base64.getUrlDecoder().decode(parts[0]);
            JsonNode header = MAPPER.readTree(headerBytes);
            return "ES256".equals(header.path("alg").asText());
        } catch (Exception e) {
            return false;
        }
    }

    public Claims validate(String token) {
        if (!isEnabled()) {
            throw new JwtException("Supabase JWKS validation is not configured");
        }
        String kid = extractKid(token);
        PublicKey key = resolveKey(kid);
        if (key == null) {
            throw new JwtException("Unknown Supabase signing key id: " + kid);
        }
        var parser = Jwts.parser().verifyWith(key);
        if (!expectedIssuer.isBlank()) {
            parser.requireIssuer(expectedIssuer);
        }
        return parser.build().parseSignedClaims(token).getPayload();
    }

    /** Extracts role strictly from app_metadata.role (defaults to USER). */
    @SuppressWarnings("unchecked")
    public String extractRole(Claims claims) {
        Object appMetadataObj = claims.get("app_metadata");
        if (appMetadataObj instanceof Map<?, ?> appMetadata) {
            Object role = appMetadata.get("role");
            if (role instanceof String r && !r.isBlank()) {
                return r.strip().toUpperCase();
            }
        }
        return "USER";
    }

    public String extractPrincipal(Claims claims) {
        String email = claims.get("email", String.class);
        return (email != null && !email.isBlank()) ? email : claims.getSubject();
    }

    private String extractKid(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length != 3) {
                throw new JwtException("Malformed JWT");
            }
            JsonNode header = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[0]));
            if (!"ES256".equals(header.path("alg").asText())) {
                throw new JwtException("Unsupported JWT algorithm");
            }
            String kid = header.path("kid").asText(null);
            if (kid == null || kid.isBlank()) {
                throw new JwtException("Missing kid in JWT header");
            }
            return kid;
        } catch (JwtException e) {
            throw e;
        } catch (Exception e) {
            throw new JwtException("Invalid JWT header", e);
        }
    }

    private PublicKey resolveKey(String kid) {
        if (Instant.now().isAfter(lastFetchedAt.plus(CACHE_TTL)) || !keysByKid.containsKey(kid)) {
            refreshJwks();
        }
        return keysByKid.get(kid);
    }

    private synchronized void refreshJwks() {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(jwksUrl))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() != 200) {
                log.warn("Failed to fetch Supabase JWKS (HTTP {})", res.statusCode());
                return;
            }
            JsonNode root = MAPPER.readTree(res.body());
            JsonNode keys = root.path("keys");
            if (!keys.isArray()) {
                return;
            }
            AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
            params.init(new ECGenParameterSpec("secp256r1"));
            ECParameterSpec ecSpec = params.getParameterSpec(ECParameterSpec.class);
            KeyFactory keyFactory = KeyFactory.getInstance("EC");

            for (JsonNode jwk : keys) {
                if (!"EC".equals(jwk.path("kty").asText()) || !"P-256".equals(jwk.path("crv").asText())) {
                    continue;
                }
                String kid = jwk.path("kid").asText(null);
                String xB64 = jwk.path("x").asText(null);
                String yB64 = jwk.path("y").asText(null);
                if (kid == null || xB64 == null || yB64 == null) {
                    continue;
                }
                BigInteger x = new BigInteger(1, Base64.getUrlDecoder().decode(xB64));
                BigInteger y = new BigInteger(1, Base64.getUrlDecoder().decode(yB64));
                PublicKey pub = keyFactory.generatePublic(new ECPublicKeySpec(new ECPoint(x, y), ecSpec));
                keysByKid.put(kid, pub);
            }
            lastFetchedAt = Instant.now();
        } catch (Exception e) {
            log.warn("Error refreshing Supabase JWKS from {}: {}", jwksUrl, e.toString());
        }
    }
}
