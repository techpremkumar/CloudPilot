package dev.cloudpilot.mcp;

import io.modelcontextprotocol.spec.McpSchema.GetPromptResult;
import io.modelcontextprotocol.spec.McpSchema.PromptMessage;
import io.modelcontextprotocol.spec.McpSchema.Role;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.util.List;
import org.springaicommunity.mcp.annotation.McpArg;
import org.springaicommunity.mcp.annotation.McpPrompt;
import org.springframework.stereotype.Component;

/**
 * MCP prompts: reusable, tool-aware instructions an MCP client can surface to its model. Prompts never execute
 * anything and never carry authority; the tools they mention enforce RBAC independently.
 */
@Component
public class CloudPilotMcpPrompts {

    @McpPrompt(name = "triage_incident",
            title = "Triage an incident",
            description = "Builds an evidence-first triage prompt for one incident.")
    public GetPromptResult triageIncident(
            @McpArg(name = "incidentId", description = "Incident id", required = true) String incidentId) {
        String text = """
                Triage CloudPilot incident %s using only MCP tool output.

                1. Call get_incident with incidentId=%s.
                2. Summarise, in this order: observed symptoms, each hypothesis with its confidence and cited
                   evidence ids, and what evidence is missing.
                3. State explicitly whether the CPU samples support the top hypothesis. Do not invent causes.
                4. If a recovery plan exists, call get_recovery_plan and explain the risk in plain language.
                5. Do not call approve_recovery_plan or reject_recovery_plan. Approval belongs to a human.
                """.formatted(incidentId, incidentId);
        return new GetPromptResult("Evidence-first triage for incident " + incidentId,
                List.of(new PromptMessage(Role.USER, new TextContent(text))));
    }

    @McpPrompt(name = "recovery_review",
            title = "Review a recovery plan",
            description = "Builds an approval-review prompt for one recovery plan.")
    public GetPromptResult recoveryReview(
            @McpArg(name = "planId", description = "Recovery plan id", required = true) String planId) {
        String text = """
                Review CloudPilot recovery plan %s as a change-approval board would.

                1. Call get_recovery_plan with planId=%s.
                2. Call get_incident for the linked incident and check that the proposed action targets the
                   dominant, evidence-backed cause.
                3. Point out blast radius, reversibility, expiry and any missing verification.
                4. Return APPROVE or REJECT with the evidence you relied on.
                5. Do not call approve_recovery_plan or reject_recovery_plan yourself; a human decides.
                """.formatted(planId, planId);
        return new GetPromptResult("Approval review for recovery plan " + planId,
                List.of(new PromptMessage(Role.USER, new TextContent(text))));
    }

    @McpPrompt(name = "post_incident_review",
            title = "Post-incident review",
            description = "Builds a blameless post-incident review prompt for one incident.")
    public GetPromptResult postIncidentReview(
            @McpArg(name = "incidentId", description = "Incident id", required = true) String incidentId) {
        String text = """
                Produce a blameless post-incident review for CloudPilot incident %s.

                1. Call get_incident with incidentId=%s and use its event timeline as the source of truth.
                2. Separate detection, investigation, approval and execution durations.
                3. Identify which signals were missing before detection and which guardrails worked.
                4. Propose at most three concrete follow-ups with an owner role and a measurable success check.
                5. Cite evidence ids for every factual claim. Do not speculate about people.
                """.formatted(incidentId, incidentId);
        return new GetPromptResult("Post-incident review for incident " + incidentId,
                List.of(new PromptMessage(Role.USER, new TextContent(text))));
    }
}
