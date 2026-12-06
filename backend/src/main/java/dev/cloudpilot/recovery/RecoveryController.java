package dev.cloudpilot.recovery;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class RecoveryController {

    private final RecoveryService service;
    private final JdbcTemplate jdbc;

    RecoveryController(RecoveryService service, JdbcTemplate jdbc) {
        this.service = service;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/recovery-plans")
    List<Map<String, Object>> list() {
        return jdbc.queryForList(
                "SELECT p.id, p.incident_id, p.action_type, p.target_id, p.risk, p.status, p.rationale, p.requested_by,"
                        + " p.created_at, p.expires_at, e.status AS execution_status, e.detail, e.verified,"
                        + " e.verification_detail FROM recovery_plans p LEFT JOIN recovery_executions e ON e.plan_id = p.id"
                        + " ORDER BY p.id DESC LIMIT 100");
    }

    @PostMapping("/api/recovery-plans/{id}/approve")
    @PreAuthorize("hasAnyRole('APPROVER','ADMIN')")
    Map<String, Object> approve(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        return service.approve(id, jwt.getSubject());
    }

    @PostMapping("/api/recovery-plans/{id}/reject")
    @PreAuthorize("hasAnyRole('APPROVER','ADMIN')")
    Map<String, String> reject(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        service.reject(id, jwt.getSubject());
        return Map.of("status", "REJECTED");
    }
}
