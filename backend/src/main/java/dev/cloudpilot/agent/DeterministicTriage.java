package dev.cloudpilot.agent;

import dev.cloudpilot.agent.AgentDtos.Hypothesis;
import dev.cloudpilot.agent.AgentDtos.KnowledgeSnippet;
import dev.cloudpilot.agent.AgentDtos.TriageReport;
import dev.cloudpilot.agent.IncidentContext.Evidence;
import dev.cloudpilot.agent.IncidentContext.PriorHypothesis;
import dev.cloudpilot.agent.IncidentContext.Snapshot;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Rule-based triage used as the baseline, and as the fallback whenever the local model is unavailable or returns
 * something that fails the evidence gate. It never invents a cause and never executes an action.
 */
@Component
public class DeterministicTriage {

    static final String MODEL = "rules-v1";

    public TriageReport build(Snapshot s, List<KnowledgeSnippet> snippets) {
        Set<Long> knownEvidence = new LinkedHashSet<>();
        s.evidence().forEach(e -> knownEvidence.add(e.id()));

        List<Hypothesis> hypotheses = new ArrayList<>();
        for (PriorHypothesis prior : s.priorHypotheses()) {
            List<Long> cited = prior.evidenceIds() == null ? List.of()
                    : prior.evidenceIds().stream().filter(knownEvidence::contains).toList();
            if (!cited.isEmpty()) {
                hypotheses.add(new Hypothesis(prior.rank(), prior.summary(),
                        clamp(prior.confidence()), List.copyOf(cited)));
            }
        }

        if (hypotheses.isEmpty() && s.cpu().samples() > 0 && !s.evidence().isEmpty()) {
            long metricEvidence = s.evidence().stream()
                    .filter(e -> e.source().contains("metric"))
                    .map(Evidence::id)
                    .findFirst()
                    .orElse(s.evidence().get(0).id());
            double peak = s.cpu().max();
            String summary = String.format(Locale.ROOT,
                    "CPU averaged %.1f%% and peaked at %.1f%% across %d stored samples in the last 30 minutes. "
                            + "This is a measurement, not a root cause; process-level evidence is required before "
                            + "choosing an action.",
                    s.cpu().avg(), peak, s.cpu().samples());
            hypotheses.add(new Hypothesis(1, summary, clamp(0.35 + Math.min(0.35, peak / 300.0)),
                    List.of(metricEvidence)));
        }

        String action = null;
        String target = null;
        for (PriorHypothesis prior : s.priorHypotheses()) {
            if (prior.actionType() != null && prior.targetId() != null) {
                if (validTarget(prior.actionType(), prior.targetId(), s.externalId())) {
                    action = prior.actionType();
                    target = prior.targetId();
                    break;
                }
            }
        }

        boolean resolved = "RESOLVED".equalsIgnoreCase(s.status());
        if (resolved) {
            action = null;
            target = null;
        }

        String summary;
        if (resolved) {
            summary = "Incident #" + s.incidentId() + " on " + s.externalId()
                    + " is resolved. The evidence captured during the incident remains immutable and is cited below.";
        } else if (hypotheses.isEmpty()) {
            summary = "Incident #" + s.incidentId() + " on " + s.externalId()
                    + " has no hypothesis that passes the evidence gate yet. Collect diagnostics before proposing "
                    + "any recovery action.";
        } else {
            summary = "Incident #" + s.incidentId() + " (" + s.severity() + ") on " + s.externalId()
                    + ": " + hypotheses.get(0).summary();
        }

        List<String> nextSteps = new ArrayList<>();
        nextSteps.add("Review the cited evidence and confirm it is current.");
        if (!s.timeline().isEmpty()) {
            nextSteps.add("Check the incident timeline for concurrent changes or deploys.");
        }
        if (action != null) {
            nextSteps.add("Ask an APPROVER or ADMIN to review the proposed " + action
                    + " action; the agent cannot approve or execute it.");
        } else {
            nextSteps.add("Collect process-level or deployment evidence before choosing a recovery action.");
        }
        nextSteps.add("Record the outcome in the post-incident review.");

        List<String> citations = snippets.stream().map(KnowledgeSnippet::uri).distinct().limit(4).toList();

        double confidence = hypotheses.isEmpty() ? 0.2 : hypotheses.get(0).confidence();
        return new TriageReport(s.incidentId(), s.status(), s.severity(), s.externalId(), summary,
                List.copyOf(hypotheses), List.copyOf(knownEvidence), citations, action, target,
                action == null ? "NONE" : "REBOOT_INSTANCE".equals(action) ? "MEDIUM" : "LOW",
                true, clamp(confidence), List.copyOf(nextSteps), "deterministic", MODEL, Instant.now());
    }

    static boolean validTarget(String action, String target, String externalId) {
        if (action == null || target == null || target.isBlank()) {
            return false;
        }
        return switch (action) {
            case "STOP_PROCESS" -> target.matches("\\d{1,10}");
            case "REBOOT_INSTANCE" -> target.equals(externalId);
            default -> false;
        };
    }

    static double clamp(double value) {
        if (Double.isNaN(value)) {
            return 0.0;
        }
        return Math.round(Math.max(0.0, Math.min(1.0, value)) * 100) / 100.0;
    }
}
