package com.payflow.accounts.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SupabaseJwksValidatorTest {

    private static final String KID = "test-kid-1";
    private static final String ISSUER = "https://example.supabase.co/auth/v1";

    private KeyPair ecKeyPair;
    private HttpServer jwksServer;
    private SupabaseJwksValidator validator;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        ecKeyPair = kpg.generateKeyPair();

        ECPublicKey pub = (ECPublicKey) ecKeyPair.getPublic();
        String x = base64UrlUnsigned32(pub.getW().getAffineX());
        String y = base64UrlUnsigned32(pub.getW().getAffineY());
        String jwksJson = """
                {"keys":[{"kty":"EC","crv":"P-256","kid":"%s","x":"%s","y":"%s"}]}
                """.formatted(KID, x, y);

        jwksServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwksServer.createContext("/jwks.json", exchange -> {
            byte[] bytes = jwksJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        jwksServer.start();
        String jwksUrl = "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/jwks.json";
        validator = new SupabaseJwksValidator(jwksUrl, ISSUER);
    }

    @AfterEach
    void tearDown() {
        if (jwksServer != null) {
            jwksServer.stop(0);
        }
    }

    @Test
    void validatesEs256TokenAndReadsRoleStrictlyFromAppMetadata() {
        String token = Jwts.builder()
                .header().keyId(KID).and()
                .issuer(ISSUER)
                .subject("user-uuid-1")
                .claim("email", "alice@example.com")
                .claim("app_metadata", Map.of("role", "admin"))
                .claim("user_metadata", Map.of("role", "superadmin"))
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 3600_000))
                .signWith(ecKeyPair.getPrivate(), Jwts.SIG.ES256)
                .compact();

        assertThat(validator.isEs256Token(token)).isTrue();
        Claims claims = validator.validate(token);
        assertThat(validator.extractPrincipal(claims)).isEqualTo("alice@example.com");
        assertThat(validator.extractRole(claims)).isEqualTo("ADMIN");
    }

    @Test
    void ignoresUserMetadataRoleAndDefaultsToUser() {
        String token = Jwts.builder()
                .header().keyId(KID).and()
                .issuer(ISSUER)
                .subject("user-uuid-2")
                .claim("user_metadata", Map.of("role", "ADMIN"))
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 3600_000))
                .signWith(ecKeyPair.getPrivate(), Jwts.SIG.ES256)
                .compact();

        Claims claims = validator.validate(token);
        assertThat(validator.extractPrincipal(claims)).isEqualTo("user-uuid-2");
        assertThat(validator.extractRole(claims)).isEqualTo("USER");
    }

    @Test
    void rejectsHs256AndWrongIssuerTokens() {
        String hsToken = Jwts.builder()
                .subject("alice")
                .claim("role", "ADMIN")
                .signWith(Keys.hmacShaKeyFor("01234567890123456789012345678901".getBytes(StandardCharsets.UTF_8)))
                .compact();
        assertThat(validator.isEs256Token(hsToken)).isFalse();
        assertThatThrownBy(() -> validator.validate(hsToken)).isInstanceOf(JwtException.class);

        String wrongIssuerToken = Jwts.builder()
                .header().keyId(KID).and()
                .issuer("https://attacker.example.com")
                .subject("alice")
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 3600_000))
                .signWith(ecKeyPair.getPrivate(), Jwts.SIG.ES256)
                .compact();
        assertThatThrownBy(() -> validator.validate(wrongIssuerToken)).isInstanceOf(JwtException.class);
    }

    @Test
    void rejectsTamperedEs256Token() {
        String token = Jwts.builder()
                .header().keyId(KID).and()
                .issuer(ISSUER)
                .subject("user-uuid-3")
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 3600_000))
                .signWith(ecKeyPair.getPrivate(), Jwts.SIG.ES256)
                .compact();
        String[] parts = token.split("\\.");
        String tamperedSig = parts[2].substring(0, parts[2].length() - 2)
                + (parts[2].endsWith("AA") ? "BB" : "AA");
        String tampered = parts[0] + "." + parts[1] + "." + tamperedSig;

        assertThatThrownBy(() -> validator.validate(tampered)).isInstanceOf(JwtException.class);
    }

    private static String base64UrlUnsigned32(BigInteger value) {
        byte[] raw = value.toByteArray();
        byte[] fixed = new byte[32];
        if (raw.length > 32) {
            System.arraycopy(raw, raw.length - 32, fixed, 0, 32);
        } else {
            System.arraycopy(raw, 0, fixed, 32 - raw.length, raw.length);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(fixed);
    }
}
