package com.payflow.transactions.web;

import com.payflow.transactions.security.JwtUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Issues JWTs for the demo's hardcoded users. Disabled in the {@code prod} profile,
 * where end users authenticate via Supabase Auth (ES256 JWKS).
 */
@Profile("!prod")
@RestController
@RequestMapping("/auth")
@Tag(name = "Auth", description = "Demo JWT token issuance (disabled in prod)")
public class AuthController {

    private static final Map<String, String[]> USERS = Map.of(
            "admin", new String[]{"admin123", "ADMIN"},
            "user",  new String[]{"user123",  "USER"}
    );

    private final JwtUtil jwtUtil;

    public AuthController(JwtUtil jwtUtil) {
        this.jwtUtil = jwtUtil;
    }

    @Operation(summary = "Authenticate a demo user and return a signed JWT (1h expiry)")
    @PostMapping("/login")
    public ResponseEntity<Map<String, String>> login(@Valid @RequestBody LoginRequest request) {
        if (request == null || request.username() == null || request.password() == null) {
            return ResponseEntity.status(401)
                    .body(Map.of("error", "Invalid username or password."));
        }
        String[] creds = USERS.get(request.username());
        if (creds == null || !creds[0].equals(request.password())) {
            return ResponseEntity.status(401)
                    .body(Map.of("error", "Invalid username or password."));
        }
        String token = jwtUtil.generate(request.username(), creds[1]);
        return ResponseEntity.ok(Map.of(
                "token", token,
                "username", request.username(),
                "role", creds[1]
        ));
    }
}
