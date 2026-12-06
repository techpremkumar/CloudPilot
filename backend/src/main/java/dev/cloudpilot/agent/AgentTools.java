package dev.cloudpilot.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Read-only tool surface for the agents. There is intentionally no approve/execute tool here: the agent can
 * investigate and propose, but a human must convert a proposal into a recovery plan and a different human must
 * approve it. Every query is parameterised and enum-like inputs are whitelisted.
 */
@Component
public class AgentTools {

    private static final Set<String> METRICS = Set.of("CPU_UTILIZATION", "MEMORY_USED_PERCENT");
    private static final Set<String> STATUSES = Set.of("OPEN", "INVESTIGATED", "RESOLVED", "ALL");

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final KnowledgeBase knowledge;

    public AgentTools(JdbcTemplate jdbc, ObjectMapper mapper, KnowledgeBase knowledge) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.knowledge = knowledge;
    }

    @Tool(description = "Read-only platform overview: resource count, open incidents, plans awaiting approval, "
            + "audit event count and the newest metric timestamp.")
    public String getPlatformOverview() {
        requireAuthenticated();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("resources", count("SELECT count(*) FROM cloud_resources"));
        out.put("openIncidents", count("SELECT count(*) FROM incidents WHERE status <> 'RESOLVED'"));
        out.put("awaitingApprovals", count("SELECT count(*) FROM recovery_plans WHERE status = 'AWAITING_APPROVAL'"));
        out.put("auditEvents", count("SELECT count(*) FROM audit_events"));
        out.put("lastMetricAt", jdbc.queryForObject("SELECT max(ts) FROM infrastructure_metrics", Object.class));
        return json(out);
    }

    @Tool(description = "List incidents, newest first. status is one of OPEN, INVESTIGATED, RESOLVED or ALL.")
    public String listIncidents(
            @ToolParam(description = "OPEN, INVESTIGATED, RESOLVED or ALL", required = false) String status,
            @ToolParam(description = "Maximum rows, 1-50", required = false) Integer limit) {
        requireAuthenticated();
        String s = status == null || status.isBlank() ? "ALL" : status.trim().toUpperCase();
        if (!STATUSES.contains(s)) {
            return error("Unsupported status '" + status + "'. Use one of " + STATUSES);
        }
        int n = limit == null ? 10 : Math.max(1, Math.min(limit, 50));
        return json(jdbc.queryForList(
                "SELECT i.id, i.type, i.severity, i.status, i.title, i.detected_at, i.investigated_at,"
                        + " i.resolved_at, r.external_id FROM incidents i JOIN cloud_resources r ON r.id = i.resource_id"
                        + " WHERE (? = 'ALL' OR i.status = ?) ORDER BY i.id DESC LIMIT ?", s, s, n));
    }

    @Tool(description = "Read one incident with its timeline, immutable evidence (including SHA-256 hashes) and "
            + "investigation reports. Use the evidence ids when citing a hypothesis.")
    public String getIncident(@ToolParam(description = "Incident id") long incidentId) {
        requireAuthenticated();
        List<Map<String, Object>> inc = jdbc.queryForList(
                "SELECT i.id, i.type, i.severity, i.status, i.title, i.detected_at, i.investigated_at,"
                        + " i.resolved_at, i.resource_id, r.external_id, r.name AS resource_name"
                        + " FROM incidents i JOIN cloud_resources r ON r.id = i.resource_id WHERE i.id = ?", incidentId);
        if (inc.isEmpty()) {
            return error("Incident " + incidentId + " not found");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("incident", inc.get(0));
        out.put("events", jdbc.queryForList(
                "SELECT occurred_at, kind, message FROM incident_events WHERE incident_id = ? ORDER BY id", incidentId));
        out.put("evidence", jdbc.queryForList(
                "SELECT id, source, description, payload, sha256, collected_at FROM evidence"
                        + " WHERE incident_id = ? ORDER BY id", incidentId));
        out.put("reports", jdbc.queryForList(
                "SELECT revision, hypotheses, narrative, narrative_source, created_at FROM investigation_reports"
                        + " WHERE incident_id = ? ORDER BY revision DESC", incidentId));
        return json(out);
    }

    @Tool(description = "Read stored time-series samples for one resource and metric over the last N minutes. "
            + "Supported metrics: CPU_UTILIZATION, MEMORY_USED_PERCENT.")
    public String getMetrics(
            @ToolParam(description = "Resource id from getIncident or listResources") long resourceId,
            @ToolParam(description = "CPU_UTILIZATION or MEMORY_USED_PERCENT") String metric,
            @ToolParam(description = "Look-back window in minutes, 1-1440", required = false) Integer minutes) {
        requireAuthenticated();
        String m = metric == null ? "CPU_UTILIZATION" : metric.trim().toUpperCase();
        if (!METRICS.contains(m)) {
            return error("Unsupported metric '" + metric + "'. Use one of " + METRICS);
        }
        int window = minutes == null ? 30 : Math.max(1, Math.min(minutes, 1440));
        return json(jdbc.queryForList(
                "SELECT ts, value FROM infrastructure_metrics WHERE resource_id = ? AND metric = ?"
                        + " AND ts > now() - (? * interval '1 minute') ORDER BY ts", resourceId, m, window));
    }

    @Tool(description = "List recovery plans with their approval and execution status, newest first.")
    public String listRecoveryPlans(@ToolParam(description = "Maximum rows, 1-50", required = false) Integer limit) {
        requireAuthenticated();
        int n = limit == null ? 20 : Math.max(1, Math.min(limit, 50));
        return json(jdbc.queryForList(
                "SELECT p.id, p.incident_id, p.action_type, p.target_id, p.risk, p.status, p.rationale,"
                        + " p.requested_by, p.created_at, p.expires_at, e.status AS execution_status, e.verified"
                        + " FROM recovery_plans p LEFT JOIN recovery_executions e ON e.plan_id = p.id"
                        + " ORDER BY p.id DESC LIMIT ?", n));
    }

    @Tool(description = "Search the operational knowledge base (incident-response runbook, CPU saturation guide, "
            + "recovery policy). Returns grounded snippets with their source URI.")
    public String searchRunbooks(@ToolParam(description = "What you want to look up") String query) {
        requireAuthenticated();
        if (query == null || query.isBlank()) {
            return error("query is required");
        }
        return json(knowledge.search(query, 4));
    }

    private void requireAuthenticated() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            throw new IllegalStateException("Authentication required");
        }
    }

    private long count(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return error("Could not serialise a tool result");
        }
    }

    private String error(String message) {
        return "{\"error\":\"" + message.replace("\"", "'") + "\"}";
    }
}
