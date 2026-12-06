package dev.cloudpilot.agent;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

/** Wire and persistence models for the agent API. Records are serialised directly by Jackson. */
public final class AgentDtos {

    private AgentDtos() {}

    public record Hypothesis(int rank, String summary, double confidence, List<Long> evidenceIds) {}

    /**
     * Structured output of the triage agent. The evidence list is validated against the incident before the
     * report is returned; the action is only ever a proposal and always requires a human approval.
     */
    public record TriageReport(
            long incidentId,
            String incidentStatus,
            String severity,
            String resource,
            String summary,
            List<Hypothesis> hypotheses,
            List<Long> evidenceIds,
            List<String> citations,
            String recommendedAction,
            String targetId,
            String risk,
            boolean requiresHumanApproval,
            double confidence,
            List<String> nextSteps,
            String source,
            String model,
            Instant generatedAt) {}

    public record TriageResponse(long runId, String status, TriageReport report) {}

    /**
     * Compact structured-output contract for the local model. A small CPU model cannot generate the full report in
     * a reasonable time, so it only produces the parts that need language: a summary, ranked hypotheses, and an
     * optional action. Everything else is derived and validated by the server.
     */
    public record TriageDraft(
            String summary,
            List<HypothesisDraft> hypotheses,
            String recommendedAction,
            String targetId,
            Double confidence) {}

    public record HypothesisDraft(String summary, Double confidence, List<Long> evidenceIds) {}

    public record ChatRequest(
            @NotBlank(message = "message is required") @Size(max = 2000, message = "message is too long") String message,
            Long incidentId) {}

    public record ChatReply(long runId, String reply, String source, String model, int toolCalls, Long incidentId) {}

    public record RunSummary(
            long id,
            Long incidentId,
            String agent,
            String status,
            String model,
            String source,
            long durationMs,
            String createdBy,
            Instant createdAt) {}

    public record KnowledgeSnippet(String uri, String title, String text, double score, boolean vector) {}

    public record PlanRequest(long planId, String status) {}
}
