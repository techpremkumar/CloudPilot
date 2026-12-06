package dev.cloudpilot.identity;

import dev.cloudpilot.audit.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AuthController {

    record LoginRequest(@NotBlank @Size(max = 255) String email, @NotBlank @Size(max = 128) String password) {}

    private final AuthenticationManager authManager;
    private final JwtService jwt;
    private final LoginAttemptLimiter limiter;
    private final AuditService audit;

    AuthController(AuthenticationManager authManager, JwtService jwt, LoginAttemptLimiter limiter, AuditService audit) {
        this.authManager = authManager;
        this.jwt = jwt;
        this.limiter = limiter;
        this.audit = audit;
    }

    @PostMapping("/api/auth/login")
    ResponseEntity<?> login(@Valid @RequestBody LoginRequest req, HttpServletRequest http) {
        String email = req.email().trim().toLowerCase(Locale.ROOT);
        Map<String, String> ctx = Map.of("ip", String.valueOf(http.getRemoteAddr()));

        if (limiter.isLocked(email)) {
            audit.record(email, "LOGIN_BLOCKED", "user", email, ctx);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of("error", "too_many_attempts"));
        }
        try {
            Authentication auth = authManager.authenticate(new UsernamePasswordAuthenticationToken(email, req.password()));
            limiter.reset(email);
            List<String> roles = auth.getAuthorities().stream()
                    .map(GrantedAuthority::getAuthority)
                    .map(a -> a.replaceFirst("^ROLE_", ""))
                    .toList();
            audit.record(email, "LOGIN_SUCCESS", "user", email, ctx);
            return ResponseEntity.ok(jwt.issue(email, roles));
        } catch (AuthenticationException ex) {
            limiter.recordFailure(email);
            audit.record(email, "LOGIN_FAILURE", "user", email, ctx);
            // Same response for unknown user, wrong password and disabled account.
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "invalid_credentials"));
        }
    }
}
