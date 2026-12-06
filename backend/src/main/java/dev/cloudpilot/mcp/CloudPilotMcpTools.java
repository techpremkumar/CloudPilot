package dev.cloudpilot.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.cloudpilot.agent.AgentOrchestrator;
import dev.cloudpilot.audit.AuditService;
import dev.cloudpilot.investigation.InvestigationService;
import dev.cloudpilot.recovery.RecoveryService;
import java.util.Map;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * MCP tools exposed over stateless Streamable HTTP at {@code /mcp}.
 *
 * <p>Read tools are available to every authenticated CloudPilot role. Mutating tools re-check the same RBAC rules
 * used by the REST controllers, record the caller in the audit chain, and only act through the existing services.
 * Approval is never inferred: it needs an APPROVER/ADMIN token plus an explicit {@code confirmed=true} argument.
 */
@Component
public class CloudPilotMcpTools {

    private static final String READ_ONLY_TITLE = "Read-only";

    private final McpQueryService query;
    private final InvestigationService investigation;
    private final RecoveryService recovery;
    private final AgentOrchestrator agents;
    private final AuditService audit;
    private final ObjectMapper mapper;
    private final String provider;

    public CloudPilotMcpTools(McpQueryService query, InvestigationService investigation, RecoveryService recovery,
                              AgentOrchestrator agents, AuditService audit, ObjectMapper mapper,
                              @Value("${cloudpilot.provider:local}") String provider) {
        this.query = query;
        this.investigation = investigation;
        this.recovery = recovery;
        this.agents = agents;
        this.audit = audit;
        this.mapper = mapper;
        this.provider = provider;
    }

    @McpTool(name = "get_platform_overview",
            description = "Summarise the CloudPilot platform: provider, resource count, open incidents, plans waiting "
                    + "for approval, audit rows and the timestamp of the newest metric sample.",
            annotations = @McpTool.McpAnnotations(title = READ_ONLY_TITLE, readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String getPlatformOverview() {
        return json(query.overview(provider));
    }

    @McpTool(name = "list_resources",
            description = "List every monitored cloud resource with its provider, external id, type and state.",
            annotations = @McpTool.McpAnnotations(title = READ_ONLY_TITLE, readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String listResources() {
        return json(query.resources());
    }

    @McpTool(name = "get_metrics",
            description = "Read stored time-series samples for one resource and metric.",
            annotations = @McpTool.McpAnnotations(title = READ_ONLY_TITLE, readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String getMetrics(
            @McpToolParam(description = "CloudPilot resource id from list_resources", required = true) long resourceId,
            @McpToolParam(description = "CPU_UTILIZATION or MEMORY_USED_PERCENT", required = true) String metric,
            @McpToolParam(description = "Look-back window in minutes (1-1440)", required = false) int minutes) {
        return json(query.metrics(resourceId, metric, minutes == 0 ? 30 : minutes));
    }

    @McpTool(name = "list_incidents",
            description = "List incidents, newest first. Optionally filter by status.",
            annotations = @McpTool.McpAnnotations(title = READ_ONLY_TITLE, readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String listIncidents(
            @McpToolParam(description = "OPEN, INVESTIGATED, RESOLVED or ALL", required = false) String status,
            @McpToolParam(description = "Maximum rows (1-200, default 50)", required = false) int limit) {
        return json(query.incidents(status, limit == 0 ? 50 : limit));
    }

    @McpTool(name = "get_incident",
            description = "Get one incident with its timeline, immutable evidence (including SHA-256 hashes) and all "
                    + "investigation report revisions.",
            annotations = @McpTool.McpAnnotations(title = READ_ONLY_TITLE, readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String getIncident(
            @McpToolParam(description = "Incident id", required = true) long incidentId) {
        return json(query.incident(incidentId));
    }

    @McpTool(name = "investigate_incident",
            description = "Run deterministic evidence collection and hypothesis ranking for an incident, then store a "
                    + "new investigation report. Requires ENGINEER or ADMIN. This never executes recovery.",
            annotations = @McpTool.McpAnnotations(title = "Investigate incident", readOnlyHint = false,
                    destructiveHint = false, idempotentHint = false, openWorldHint = false))
    public String investigateIncident(
            @McpToolParam(description = "Incident id", required = true) long incidentId) {
        McpCaller.requireAnyRole("ENGINEER", "ADMIN");
        String actor = McpCaller.actor();
        audit.record(actor, "MCP_TOOL_INVOKED", "incident", String.valueOf(incidentId),
                Map.of("tool", "investigate_incident"));
        investigation.investigate(incidentId);
        return json(Map.of("incidentId", incidentId, "status", "investigated", "requestedBy", actor));
    }

    @McpTool(name = "agent_triage_incident",
            description = "Run the multi-agent triage pipeline for an incident: retrieves relevant runbooks, uses "
                    + "read-only tools, returns a structured report with validated evidence ids and an optional action "
                    + "proposal. Requires ENGINEER or ADMIN. The agent can never approve or execute the action.",
            annotations = @McpTool.McpAnnotations(title = "Agent triage", readOnlyHint = false,
                    destructiveHint = false, idempotentHint = false, openWorldHint = false))
    public String agentTriageIncident(
            @McpToolParam(description = "Incident id", required = true) long incidentId) {
        McpCaller.requireAnyRole("ENGINEER", "ADMIN");
        return json(agents.triage(incidentId, McpCaller.actor()));
    }

    @McpTool(name = "search_runbooks",
            description = "Search the operational knowledge base (incident response, CPU saturation, recovery policy, "
                    + "post-incident review) using pgvector retrieval with a keyword fallback.",
            annotations = @McpTool.McpAnnotations(title = READ_ONLY_TITLE, readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String searchRunbooks(
            @McpToolParam(description = "Search query", required = true) String query,
            @McpToolParam(description = "Maximum snippets (1-10, default 4)", required = false) int topK) {
        return json(agents.searchKnowledge(query, topK == 0 ? 4 : topK));
    }

    @McpTool(name = "list_recovery_plans",
            description = "List recovery plans with their approval/execution status, newest first.",
            annotations = @McpTool.McpAnnotations(title = READ_ONLY_TITLE, readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String listRecoveryPlans(
            @McpToolParam(description = "Maximum rows (1-200, default 50)", required = false) int limit) {
        return json(query.recoveryPlans(limit == 0 ? 50 : limit));
    }

    @McpTool(name = "get_recovery_plan",
            description = "Get one recovery plan with its approval decisions and execution/verification result.",
            annotations = @McpTool.McpAnnotations(title = READ_ONLY_TITLE, readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String getRecoveryPlan(
            @McpToolParam(description = "Recovery plan id", required = true) long planId) {
        return json(query.recoveryPlan(planId));
    }

    @McpTool(name = "approve_recovery_plan",
            description = "Approve a plan and immediately execute it through the restricted operations provider, then "
                    + "verify recovery. Requires APPROVER or ADMIN. Pass confirmed=true only after a human reviewed the "
                    + "plan; the requester can never approve their own plan.",
            annotations = @McpTool.McpAnnotations(title = "Approve and execute recovery", readOnlyHint = false,
                    destructiveHint = true, idempotentHint = false, openWorldHint = false))
    public String approveRecoveryPlan(
            @McpToolParam(description = "Recovery plan id", required = true) long planId,
            @McpToolParam(description = "Must be true: confirms a human reviewed this exact plan", required = true)
            boolean confirmed) {
        McpCaller.requireAnyRole("APPROVER", "ADMIN");
        requireConfirmed(confirmed, "approve");
        String actor = McpCaller.actor();
        audit.record(actor, "MCP_TOOL_INVOKED", "recovery_plan", String.valueOf(planId),
                Map.of("tool", "approve_recovery_plan"));
        return json(recovery.approve(planId, actor));
    }

    @McpTool(name = "reject_recovery_plan",
            description = "Reject a plan that is awaiting approval. Requires APPROVER or ADMIN.",
            annotations = @McpTool.McpAnnotations(title = "Reject recovery", readOnlyHint = false,
                    destructiveHint = false, idempotentHint = false, openWorldHint = false))
    public String rejectRecoveryPlan(
            @McpToolParam(description = "Recovery plan id", required = true) long planId,
            @McpToolParam(description = "Must be true: confirms a human reviewed this exact plan", required = true)
            boolean confirmed) {
        McpCaller.requireAnyRole("APPROVER", "ADMIN");
        requireConfirmed(confirmed, "reject");
        String actor = McpCaller.actor();
        audit.record(actor, "MCP_TOOL_INVOKED", "recovery_plan", String.valueOf(planId),
                Map.of("tool", "reject_recovery_plan"));
        recovery.reject(planId, actor);
        return json(Map.of("planId", planId, "status", "REJECTED", "decidedBy", actor));
    }

    @McpTool(name = "get_audit_log",
            description = "Read the newest audit-chain rows. Requires AUDITOR or ADMIN.",
            annotations = @McpTool.McpAnnotations(title = "Read audit log", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String getAuditLog(
            @McpToolParam(description = "Maximum rows (1-200, default 50)", required = false) int limit) {
        McpCaller.requireAnyRole("AUDITOR", "ADMIN");
        return json(audit.recent(limit == 0 ? 50 : limit));
    }

    @McpTool(name = "verify_audit_chain",
            description = "Recompute the full audit hash chain and report whether it is intact. Requires AUDITOR or ADMIN.",
            annotations = @McpTool.McpAnnotations(title = "Verify audit chain", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String verifyAuditChain() {
        McpCaller.requireAnyRole("AUDITOR", "ADMIN");
        return json(audit.verify());
    }

    private static void requireConfirmed(boolean confirmed, String verb) {
        if (!confirmed) {
            throw new McpToolException("Refusing to " + verb + ": pass confirmed=true only after a human reviewed the plan");
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new McpToolException("Could not serialise the result");
        }
    }
}
