package dev.cloudpilot.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.cloudpilot.agent.AgentOrchestrator;
import dev.cloudpilot.audit.AuditService;
import dev.cloudpilot.cost.CostQueryService;
import dev.cloudpilot.cloudprovider.CloudProvider;
import dev.cloudpilot.investigation.InvestigationService;
import dev.cloudpilot.mcp.McpCaller;
import dev.cloudpilot.recovery.RecoveryService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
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
    private final CostQueryService costQueryService;
    private final ObjectMapper mapper;
    private final String provider;

    @Autowired
    public CloudPilotMcpTools(McpQueryService query, InvestigationService investigation, RecoveryService recovery,
                              AgentOrchestrator agents, AuditService audit, CostQueryService costQueryService,
                              ObjectMapper mapper,
                              @Value("${cloudpilot.provider:local}") String provider) {
        this.query = query;
        this.investigation = investigation;
        this.recovery = recovery;
        this.agents = agents;
        this.audit = audit;
        this.costQueryService = costQueryService;
        this.mapper = mapper;
        this.provider = provider;
    }

    // ==================== Existing Tools (unchanged) ====================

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

    // ==================== Phase 8.9 Cost Intelligence MCP Tools ====================

    @McpTool(name = "get_aws_cost_summary",
            description = "Retrieve AWS cost summary for a date range. Provides total expenditure, currency,",
            annotations = @McpTool.McpAnnotations(title = "AWS cost summary", readOnlyHint = true,
                destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String getAWSCostSummary(
            @McpToolParam(description = "Start date (yyyy-mm-dd)", required = true) String startDate,
            @McpToolParam(description = "End date (yyyy-mm-dd)", required = true) String endDate) {
        McpCaller.requireAnyRole("ENGINEER", "ADMIN", "VIEWER");
        try {
            LocalDate sd = LocalDate.parse(startDate);
            LocalDate ed = LocalDate.parse(endDate);
            Map<String, Object> summary = costQueryService.getCostSummary(sd, ed);
            return json(Map.of(
                    "total_amount", summary.get("total_amount"),
                    "currency", summary.get("currency"),
                    "record_count", summary.get("record_count"),
                    "period_start", startDate,
                    "period_end", endDate));
        } catch (Exception e) {
            throw new McpToolException("Failed to retrieve cost summary: " + e.getMessage());
        }
    }

    @McpTool(name = "get_service_cost_breakdown",
            description = "Retrieve service-wise cost breakdown for a date range.",
            annotations = @McpTool.McpAnnotations(title = "Service cost breakdown", readOnlyHint = true,
                destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String getServiceCostBreakdown(
            @McpToolParam(description = "Start date (yyyy-mm-dd)", required = true) String startDate,
            @McpToolParam(description = "End date (yyyy-mm-dd)", required = true) String endDate) {
        McpCaller.requireAnyRole("ENGINEER", "ADMIN", "VIEWER");
        try {
            LocalDate sd = LocalDate.parse(startDate);
            LocalDate ed = LocalDate.parse(endDate);
            Map<String, BigDecimal> breakdown = costQueryService.getServiceCostBreakdown(sd, ed);
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<String, BigDecimal> entry : breakdown.entrySet()) {
                result.put(entry.getKey(), entry.getValue().toString());
            }
            return json(result);
        } catch (Exception e) {
            throw new McpToolException("Failed to retrieve service cost breakdown: " + e.getMessage());
        }
    }

    @McpTool(name = "get_daily_cost_trend",
            description = "Retrieve daily cost trend for the specified number of days for forecasting analysis.",
            annotations = @McpTool.McpAnnotations(title = "Daily cost trend", readOnlyHint = true,
                destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String getDailyCostTrend(
            @McpToolParam(description = "Number of days back from today (1-90)", required = true) int days) {
        McpCaller.requireAnyRole("ENGINEER", "ADMIN", "VIEWER");
        try {
            if (days < 1 || days > 90) {
                throw new McpToolException("Days must be between 1 and 90");
            }
            List<Map<String, Object>> trend = costQueryService.getDailyCostTrend(days);
            return json(trend);
        } catch (Exception e) {
            throw new McpToolException("Failed to retrieve daily cost trend: " + e.getMessage());
        }
    }

    @McpTool(name = "detect_cost_anomalies",
            description = "Detect cost anomalies with configurable thresholds. Identifies sudden spending increases.",
            annotations = @McpTool.McpAnnotations(title = "Cost anomaly detection", readOnlyHint = true,
                destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String detectCostAnomalies(
            @McpToolParam(description = "Optional service name filter", required = false) String serviceName,
            @McpToolParam(description = "Percentage change threshold (default 50)", required = false) double thresholdPercent) {
        McpCaller.requireAnyRole("ENGINEER", "ADMIN", "VIEWER");
        try {
            if (thresholdPercent <= 0) {
                thresholdPercent = 50.0; // default
            }
            List<Map<String, Object>> anomalies = costQueryService.detectCostAnomalies(
                    serviceName != null ? serviceName : null, thresholdPercent);
            return json(anomalies);
        } catch (Exception e) {
            throw new McpToolException("Failed to detect cost anomalies: " + e.getMessage());
        }
    }

    @McpTool(name = "analyze_resource_utilization",
            description = "Analyze resource utilization alongside cost expenditure. Supports EC2, EBS, RDS,",
            annotations = @McpTool.McpAnnotations(title = "Resource utilization analysis", readOnlyHint = true,
                destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String analyzeResourceUtilization(
            @McpToolParam(description = "Resource type (EC2, EBS, RDS, Load Balancer, NAT Gateway, S3)", required = true) String resourceType,
            @McpToolParam(description = "Comma-separated list of resource IDs", required = true) String resourceIds,
            @McpToolParam(description = "Analysis window in days (7-365, default 30)", required = false) int windowDays) {
        McpCaller.requireAnyRole("ENGINEER", "ADMIN", "VIEWER");
        try {
            if (windowDays < 7 || windowDays > 365) {
                windowDays = 30; // default
            }
            String[] ids = resourceIds.split(",");
            List<Long> idList = new ArrayList<>();
            for (String id : ids) {
                idList.add(Long.parseLong(id.trim()));
            }
            costQueryService.analyzeResourceUtilization(resourceType, idList, windowDays);
            return json(Map.of("resource_type", resourceType,
                    "resource_count", idList.size(),
                    "window_days", windowDays,
                    "status", "analysis_started"));
        } catch (Exception e) {
            throw new McpToolException("Failed to analyze resource utilization: " + e.getMessage());
        }
    }

    @McpTool(name = "find_underutilized_resources",
            description = "Identify cloud resources that may be unnecessarily expensive based on utilization analysis.",
            annotations = @McpTool.McpAnnotations(title = "Underutilized resources", readOnlyHint = true,
                destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String findUnderutilizedResources(
            @McpToolParam(description = "Comma-separated list of resource types (EC2, EBS, RDS, Load Balancer, NAT Gateway, S3)", required = true) String resourceTypes,
            @McpToolParam(description = "Analysis window in days (7-365, default 30)", required = false) int windowDays,
            @McpToolParam(description = "Utilization threshold percentage (0-100, default 20)", required = false) double utilizationThreshold) {
        McpCaller.requireAnyRole("ENGINEER", "ADMIN", "VIEWER");
        try {
            if (windowDays < 7 || windowDays > 365) {
                windowDays = 30;
            }
            if (utilizationThreshold < 0 || utilizationThreshold > 100) {
                utilizationThreshold = 20.0;
            }
            String[] types = resourceTypes.split(",");
            List<String> typeList = new ArrayList<>();
            for (String t : types) {
                typeList.add(t.trim());
            }
            List<Map<String, Object>> underutilized = costQueryService.getUnderutilizedResources(
                    typeList, windowDays, utilizationThreshold);
            return json(underutilized);
        } catch (Exception e) {
            throw new McpToolException("Failed to find underutilized resources: " + e.getMessage());
        }
    }

    @McpTool(name = "estimate_optimization_savings",
            description = "Estimate potential cost savings from identified optimization opportunities.",
            annotations = @McpTool.McpAnnotations(title = "Optimization savings estimation", readOnlyHint = true,
                destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String estimateOptimizationSavings(
            @McpToolParam(description = "Comma-separated list of opportunity types (EC2_utilization, EBS_unattached, NAT_Gateway, RDS_sizing, High_cost_service)", required = true) String opportunityTypes) {
        McpCaller.requireAnyRole("ENGINEER", "ADMIN", "VIEWER");
        try {
            String[] types = opportunityTypes.split(",");
            List<Map<String, Object>> recommendations = costQueryService.getOptimizationRecommendations();

            // Filter by requested opportunity types
            Set<String> typeSet = new java.util.HashSet<>();
            for (String t : types) {
                typeSet.add(t.trim());
            }

            List<Map<String, Object>> filtered = recommendations.stream()
                    .filter(r -> {
                        String recType = (String) r.get("recommendation_type");
                        return typeSet.isEmpty() || typeSet.contains(recType);
                    })
                    .limit(10)
                    .collect(Collectors.toList());

            BigDecimal totalPotentialSavings = BigDecimal.ZERO;
            for (Map<String, Object> r : filtered) {
                BigDecimal savings = (BigDecimal) r.get("estimated_monthly_savings");
                if (savings != null) {
                    totalPotentialSavings = totalPotentialSavings.add(savings);
                }
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("opportunities_analyzed", filtered.size());
            result.put("total_potential_monthly_savings", totalPotentialSavings);
            result.put("currency", "USD");
            result.put("disclaimer",
                    "Estimated savings are not guaranteed. Actual savings may vary based on implementation, workload patterns, and operational requirements.");
            result.put("opportunity_details", filtered);

            return json(result);
        } catch (Exception e) {
            throw new McpToolException("Failed to estimate optimization savings: " + e.getMessage());
        }
    }

    @McpTool(name = "generate_cost_optimization_report",
            description = "Generate a structured AI-powered cost optimization report with executive summary,",
            annotations = @McpTool.McpAnnotations(title = "Cost optimization report", readOnlyHint = true,
                destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public String generateCostOptimizationReport() {
        McpCaller.requireAnyRole("ENGINEER", "ADMIN", "VIEWER");
        try {
            // Call the agent's optimization report generation
            Map<String, Object> analysis = costQueryService.generateCostOptimizationReport();

            // Transform to MCP-compatible output
            Map<String, Object> output = new LinkedHashMap<>();
            Object execSummary = analysis.get("executive_summary");
            if (execSummary instanceof Map) {
                output.put("executive_summary", ((Map<?, ?>) execSummary).get("total_expenditure"));
            } else {
                output.put("executive_summary", execSummary);
            }
            output.put("total_expenditure", analysis.get("total_expenditure"));
            output.put("currency", "USD");
            output.put("highest_cost_services", analysis.get("highest_cost_services"));
            output.put("detected_anomalies", analysis.get("detected_anomalies"));
            output.put("underutilized_resources", analysis.get("underutilized_resources"));
            output.put("optimization_opportunities", analysis.get("optimization_opportunities"));
            Object savings = analysis.get("estimated_monthly_savings");
            output.put("estimated_monthly_savings", savings != null ? savings : BigDecimal.ZERO);
            output.put("estimated_monthly_savings_disclaimer",
                    "Estimated savings are not guaranteed. Actual savings may vary based on implementation, workload patterns, and operational requirements.");
            Object risks = analysis.get("operational_risks_summary");
            output.put("operational_risks_summary", risks != null ? risks : new ArrayList<>());
            Object actions = analysis.get("recommended_next_actions");
            output.put("recommended_next_actions", actions != null ? actions : new ArrayList<>());
            Object evidence = analysis.get("evidence_refs");
            output.put("evidence_refs", evidence != null ? evidence : new ArrayList<>());
            Object confidence = analysis.get("confidence_information");
            output.put("confidence_information", confidence != null ? confidence : "Report generated from available data");
            output.put("generated_at", new Date());

            return json(output);
        } catch (Exception e) {
            throw new McpToolException("Failed to generate cost optimization report: " + e.getMessage());
        }
    }

    // Keep the rest of the existing methods and add the new ones above
}