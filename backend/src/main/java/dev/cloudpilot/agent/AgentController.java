package dev.cloudpilot.agent;

import dev.cloudpilot.agent.AgentDtos.ChatReply;
import dev.cloudpilot.agent.AgentDtos.ChatRequest;
import dev.cloudpilot.agent.AgentDtos.KnowledgeSnippet;
import dev.cloudpilot.agent.AgentDtos.PlanRequest;
import dev.cloudpilot.agent.AgentDtos.RunSummary;
import dev.cloudpilot.agent.AgentDtos.TriageResponse;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/agents")
class AgentController {

    private final AgentOrchestrator orchestrator;

    AgentController(AgentOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @PostMapping("/incidents/{id}/triage")
    @PreAuthorize("hasAnyRole('ENGINEER','ADMIN')")
    TriageResponse triage(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        return orchestrator.triage(id, jwt.getSubject());
    }

    @PostMapping("/chat")
    ChatReply chat(@Valid @RequestBody ChatRequest request, @AuthenticationPrincipal Jwt jwt) {
        return orchestrator.chat(request.message(), request.incidentId(), jwt.getSubject());
    }

    @GetMapping("/runs")
    List<RunSummary> runs(@RequestParam(defaultValue = "20") int limit) {
        return orchestrator.runs(limit);
    }

    @PostMapping("/runs/{id}/request-approval")
    @PreAuthorize("hasAnyRole('ENGINEER','ADMIN')")
    PlanRequest requestApproval(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        return orchestrator.requestApproval(id, jwt.getSubject());
    }

    @GetMapping("/knowledge/search")
    List<KnowledgeSnippet> searchKnowledge(@RequestParam("q") String query,
                                           @RequestParam(defaultValue = "4") int topK) {
        return orchestrator.searchKnowledge(query, topK);
    }

    @PostMapping("/knowledge/refresh")
    @PreAuthorize("hasRole('ADMIN')")
    boolean refreshKnowledge() {
        return orchestrator.refreshKnowledge();
    }
}
