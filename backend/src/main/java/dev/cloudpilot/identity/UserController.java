package dev.cloudpilot.identity;

import dev.cloudpilot.audit.AuditService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class UserController {

    record CreateUserRequest(
            @NotBlank @Email @Size(max = 255) String email,
            @NotBlank @Size(min = 12, max = 128) String password,
            @NotEmpty List<@NotBlank String> roles) {}

    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final AuditService audit;

    UserController(UserRepository users, PasswordEncoder encoder, AuditService audit) {
        this.users = users;
        this.encoder = encoder;
        this.audit = audit;
    }

    @GetMapping("/api/me")
    Map<String, Object> me(@AuthenticationPrincipal Jwt jwt) {
        return Map.of("email", jwt.getSubject(), "roles", jwt.getClaimAsStringList("roles"));
    }

    @PostMapping("/api/admin/users")
    @PreAuthorize("hasRole('ADMIN')")
    ResponseEntity<Map<String, Object>> create(@Valid @RequestBody CreateUserRequest r, @AuthenticationPrincipal Jwt jwt) {
        List<String> roles = r.roles().stream().map(x -> x.trim().toUpperCase(Locale.ROOT)).distinct().toList();
        UUID id = users.create(r.email(), encoder.encode(r.password()), roles);
        audit.record(jwt.getSubject(), "USER_CREATED", "user", id.toString(),
                Map.of("email", r.email().toLowerCase(Locale.ROOT), "roles", String.join(",", roles)));
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", id.toString()));
    }
}
