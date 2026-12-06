package dev.cloudpilot.investigation;

import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class InvestigationController {

    private final InvestigationService service;

    InvestigationController(InvestigationService service) {
        this.service = service;
    }

    @PostMapping("/api/incidents/{id}/investigate")
    @PreAuthorize("hasAnyRole('ENGINEER','ADMIN')")
    Map<String, String> rerun(@PathVariable long id) {
        service.investigate(id);
        return Map.of("status", "investigated");
    }
}
