package dev.cloudpilot.audit;

import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AuditController {

    private final AuditService audit;

    AuditController(AuditService audit) {
        this.audit = audit;
    }

    @GetMapping("/api/audit")
    @PreAuthorize("hasAnyRole('AUDITOR','ADMIN')")
    List<AuditService.AuditRecord> recent(@RequestParam(defaultValue = "50") int limit) {
        return audit.recent(limit);
    }

    @GetMapping("/api/audit/verify")
    @PreAuthorize("hasAnyRole('AUDITOR','ADMIN')")
    AuditService.VerificationResult verify() {
        return audit.verify();
    }
}
