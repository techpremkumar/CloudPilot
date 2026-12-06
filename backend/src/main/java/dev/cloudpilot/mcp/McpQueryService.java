package dev.cloudpilot.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Read models exposed by the MCP server. Every query is parameterised and every enum-like input is whitelisted. */
@Service
public class McpQueryService {

    static final Set<String> METRICS = Set.of("CPU_UTILIZATION", "MEMORY_USED_PERCENT");
    static final Set<String> INCIDENT_STATUSES = Set.of("OPEN", "INVESTIGATED", "RESOLVED", "ALL");

    private final JdbcTemplate jdbc;

    McpQueryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Map<String, Object> overview(String provider) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", provider);
        out.put("resources", count("SELECT count(*) FROM cloud_resources"));
        out.put("openIncidents", count("SELECT count(*) FROM incidents WHERE status <> 'RESOLVED'"));
        out.put("awaitingApprovals", count("SELECT count(*) FROM recovery_plans WHERE status = 'AWAITING_APPROVAL'"));
        out.put("auditEvents", count("SELECT count(*) FROM audit_events"));
        out.put("lastMetricAt", jdbc.queryForObject("SELECT max(ts) FROM infrastructure_metrics", Object.class));
        return out;
    }

    List<Map<String, Object>> resources() {
        return jdbc.queryForList(
                "SELECT id, provider, external_id, name, type, state, updated_at FROM cloud_resources ORDER BY id");
    }

    List<Map<String, Object>> metrics(long resourceId, String metric, int minutes) {
        String m = metric == null ? "CPU_UTILIZATION" : metric.trim().toUpperCase();
        if (!METRICS.contains(m)) {
            throw new McpToolException("Unsupported metric '" + metric + "'. Use one of " + METRICS);
        }
        int window = Math.max(1, Math.min(minutes, 1440));
        return jdbc.queryForList(
                "SELECT ts, value FROM infrastructure_metrics WHERE resource_id = ? AND metric = ?"
                        + " AND ts > now() - (? * interval '1 minute') ORDER BY ts", resourceId, m, window);
    }

    List<Map<String, Object>> incidents(String status, int limit) {
        String s = status == null ? "ALL" : status.trim().toUpperCase();
        if (!INCIDENT_STATUSES.contains(s)) {
            throw new McpToolException("Unsupported status '" + status + "'. Use one of " + INCIDENT_STATUSES);
        }
        int n = Math.max(1, Math.min(limit, 200));
        return jdbc.queryForList(
                "SELECT i.id, i.type, i.severity, i.status, i.title, i.detected_at, i.investigated_at,"
                        + " i.resolved_at, r.external_id FROM incidents i JOIN cloud_resources r ON r.id = i.resource_id"
                        + " WHERE (? = 'ALL' OR i.status = ?) ORDER BY i.id DESC LIMIT ?", s, s, n);
    }

    Map<String, Object> incident(long id) {
        List<Map<String, Object>> inc = jdbc.queryForList(
                "SELECT i.id, i.type, i.severity, i.status, i.title, i.detected_at, i.investigated_at,"
                        + " i.resolved_at, r.external_id FROM incidents i JOIN cloud_resources r ON r.id = i.resource_id"
                        + " WHERE i.id = ?", id);
        if (inc.isEmpty()) {
            throw new McpToolException("Incident " + id + " not found");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("incident", inc.get(0));
        out.put("events", jdbc.queryForList(
                "SELECT occurred_at, kind, message FROM incident_events WHERE incident_id = ? ORDER BY id", id));
        out.put("evidence", jdbc.queryForList(
                "SELECT id, source, description, payload, sha256, collected_at FROM evidence"
                        + " WHERE incident_id = ? ORDER BY id", id));
        out.put("reports", jdbc.queryForList(
                "SELECT revision, hypotheses, narrative, narrative_source, created_at FROM investigation_reports"
                        + " WHERE incident_id = ? ORDER BY revision DESC", id));
        return out;
    }

    List<Map<String, Object>> recoveryPlans(int limit) {
        int n = Math.max(1, Math.min(limit, 200));
        return jdbc.queryForList(
                "SELECT p.id, p.incident_id, p.action_type, p.target_id, p.risk, p.status, p.rationale, p.requested_by,"
                        + " p.created_at, p.expires_at, e.status AS execution_status, e.detail, e.verified,"
                        + " e.verification_detail FROM recovery_plans p LEFT JOIN recovery_executions e ON e.plan_id = p.id"
                        + " ORDER BY p.id DESC LIMIT ?", n);
    }

    Map<String, Object> recoveryPlan(long id) {
        List<Map<String, Object>> plans = jdbc.queryForList(
                "SELECT p.id, p.incident_id, p.action_type, p.target_id, p.risk, p.status, p.rationale, p.requested_by,"
                        + " p.created_at, p.expires_at FROM recovery_plans p WHERE p.id = ?", id);
        if (plans.isEmpty()) {
            throw new McpToolException("Recovery plan " + id + " not found");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("plan", plans.get(0));
        out.put("approvals", jdbc.queryForList(
                "SELECT approver, decision, decided_at FROM recovery_approvals WHERE plan_id = ? ORDER BY id", id));
        List<Map<String, Object>> executions = jdbc.queryForList(
                "SELECT status, detail, started_at, finished_at, verified, verification_detail"
                        + " FROM recovery_executions WHERE plan_id = ?", id);
        out.put("execution", executions.isEmpty() ? null : executions.get(0));
        return out;
    }

    private long count(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }
}
