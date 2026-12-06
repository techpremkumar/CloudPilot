package dev.cloudpilot.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.cloudpilot.audit.AuditService;
import org.springaicommunity.mcp.annotation.McpResource;
import org.springframework.stereotype.Component;

/**
 * MCP resources: read-only documents and JSON views addressed by URI. Resource reads are authenticated by the same
 * bearer-token filter chain as tools; audit resources additionally require AUDITOR or ADMIN.
 */
@Component
public class CloudPilotMcpResources {

    private final McpQueryService query;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public CloudPilotMcpResources(McpQueryService query, AuditService audit, ObjectMapper mapper) {
        this.query = query;
        this.audit = audit;
        this.mapper = mapper;
    }

    @McpResource(uri = "cloudpilot://runbooks/incident-response", name = "incident-response-runbook",
            title = "Incident response runbook", mimeType = "text/markdown",
            description = "Human-approved procedure for triaging a CloudPilot anomaly without skipping evidence.")
    public String incidentResponseRunbook() {
        return """
                # CloudPilot incident response

                1. Read the incident: `get_incident(incidentId)`.
                2. Confirm the evidence is immutable: every row carries a SHA-256 hash and a collection timestamp.
                3. Read every hypothesis. A hypothesis is only valid when it cites stored evidence ids.
                4. If the report is stale or missing, ask an ENGINEER/ADMIN to run `investigate_incident`.
                5. Review the proposed recovery plan with `get_recovery_plan(planId)`.
                6. A human with the APPROVER or ADMIN role must approve the exact plan.
                   The requester can never approve their own plan.
                7. After execution, check the verification result and `verify_audit_chain`.

                Never fabricate evidence, identifiers or commands. Never approve a plan on the user's behalf.
                """;
    }

    @McpResource(uri = "cloudpilot://policies/recovery", name = "recovery-policy",
            title = "Recovery policy", mimeType = "text/markdown",
            description = "The guardrails enforced before any recovery action executes.")
    public String recoveryPolicy() {
        return """
                # Recovery policy

                - The agent may propose an action; it may never approve one.
                - A plan is bound to its incident, action type and target by a SHA-256 plan hash.
                - Plans expire; expired plans cannot be approved.
                - The approver must differ from the requester.
                - The operations provider re-validates the action at approval time (managed/non-production targets only).
                - Execution is followed by metric verification; an unverified recovery stays EXECUTED_UNVERIFIED.
                - Every proposal, approval, rejection, execution and verification is written to the append-only audit chain.
                """;
    }

    @McpResource(uri = "cloudpilot://resources", name = "resource-inventory",
            title = "Cloud resource inventory", mimeType = "application/json",
            description = "Current resource inventory as JSON.")
    public String resourceInventory() {
        return json(query.resources());
    }

    @McpResource(uri = "cloudpilot://incidents/{id}", name = "incident-detail",
            title = "Incident detail", mimeType = "application/json",
            description = "Incident, timeline, evidence and investigation reports as JSON.")
    public String incidentDetail(String id) {
        return json(query.incident(parseId(id, "incident")));
    }

    @McpResource(uri = "cloudpilot://recovery-plans/{id}", name = "recovery-plan-detail",
            title = "Recovery plan detail", mimeType = "application/json",
            description = "Recovery plan with approvals and execution result as JSON.")
    public String recoveryPlanDetail(String id) {
        return json(query.recoveryPlan(parseId(id, "recovery plan")));
    }

    @McpResource(uri = "cloudpilot://audit/chain-status", name = "audit-chain-status",
            title = "Audit chain status", mimeType = "application/json",
            description = "Full audit hash-chain verification. Requires AUDITOR or ADMIN.")
    public String auditChainStatus() {
        McpCaller.requireAnyRole("AUDITOR", "ADMIN");
        return json(audit.verify());
    }

    private static long parseId(String raw, String what) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new McpToolException("Invalid " + what + " id: " + raw);
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new McpToolException("Could not serialise the resource");
        }
    }
}
