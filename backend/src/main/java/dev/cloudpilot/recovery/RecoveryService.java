package dev.cloudpilot.recovery;

import dev.cloudpilot.audit.AuditService;
import dev.cloudpilot.cloudprovider.CloudProvider;
import dev.cloudpilot.cloudprovider.OperationsProvider;
import dev.cloudpilot.cloudprovider.OperationsProvider.ExecutionResult;
import dev.cloudpilot.events.Events;
import dev.cloudpilot.events.Timeline;
import dev.cloudpilot.web.BadRequestException;
import dev.cloudpilot.web.Hashing;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Approval-gated recovery: propose, validate, human approval (not the requester), restricted execution,
 * verification, audit. The AI side can only propose; nothing here is reachable without an approval row.
 */
@Service
public class RecoveryService {

    private static final Logger log = LoggerFactory.getLogger(RecoveryService.class);
    private static final String AGENT = "cloudpilot-agent";

    private final JdbcTemplate jdbc;
    private final OperationsProvider ops;
    private final CloudProvider provider;
    private final AuditService audit;
    private final Timeline timeline;
    private final long ttlMinutes;
    private final int verifySeconds;
    private final double threshold;

    RecoveryService(JdbcTemplate jdbc, OperationsProvider ops, CloudProvider provider, AuditService audit,
                    Timeline timeline,
                    @Value("${cloudpilot.recovery.approval-ttl-minutes:30}") long ttlMinutes,
                    @Value("${cloudpilot.recovery.verify-timeout-seconds:60}") int verifySeconds,
                    @Value("${cloudpilot.monitoring.cpu-threshold:80}") double threshold) {
        this.jdbc = jdbc;
        this.ops = ops;
        this.provider = provider;
        this.audit = audit;
        this.timeline = timeline;
        this.ttlMinutes = ttlMinutes;
        this.verifySeconds = verifySeconds;
        this.threshold = threshold;
    }

    // ---- 1. proposal (from the investigation) ----
    @EventListener
    public void onInvestigation(Events.InvestigationCompleted e) {
        if (e.actionType() == null) {
            return;
        }
        String problem = ops.validate(e.actionType(), e.targetId());
        if (problem != null) {
            timeline.add(e.incidentId(), "NO_SAFE_ACTION", "Automated action blocked by policy: " + problem);
            return;
        }
        String key = "incident:" + e.incidentId() + ":rev:" + e.revision() + ":" + e.actionType() + ":" + e.targetId();
        List<Long> ids = jdbc.queryForList(
                "INSERT INTO recovery_plans (incident_id, action_type, target_id, risk, status, plan_hash, requested_by,"
                        + " rationale, expires_at, idempotency_key) VALUES (?, ?, ?, ?, 'AWAITING_APPROVAL', ?, ?, ?, ?, ?)"
                        + " ON CONFLICT (idempotency_key) DO NOTHING RETURNING id",
                Long.class, e.incidentId(), e.actionType(), e.targetId(), risk(e.actionType()),
                planHash(e.actionType(), e.targetId()), AGENT, e.rationale(),
                OffsetDateTime.now().plusMinutes(ttlMinutes), key);
        if (ids.isEmpty()) {
            return;
        }
        timeline.add(e.incidentId(), "PLAN_PROPOSED", "Recovery plan #" + ids.get(0) + ": " + e.actionType()
                + " on " + e.targetId() + " (awaiting human approval)");
        audit.record(AGENT, "PLAN_PROPOSED", "recovery_plan", String.valueOf(ids.get(0)),
                Map.of("action", e.actionType(), "target", e.targetId()));
    }

    /**
     * Converts an agent proposal into a normal approval-gated plan. This is called by a human action, never by the
     * agent itself. The requester is that human, so a different human must approve and execute.
     */
    public long proposeFromAgent(long incidentId, String action, String target, String rationale,
                                 String requestedBy, String idempotencyKey) {
        List<Map<String, Object>> incidents = jdbc.queryForList(
                "SELECT status FROM incidents WHERE id = ?", incidentId);
        if (incidents.isEmpty()) {
            throw new BadRequestException("Incident not found");
        }
        if ("RESOLVED".equals(incidents.get(0).get("status"))) {
            throw new BadRequestException("Incident is already resolved");
        }
        String problem = ops.validate(action, target);
        if (problem != null) {
            throw new BadRequestException("Policy check failed: " + problem);
        }
        List<Long> ids = jdbc.queryForList(
                "INSERT INTO recovery_plans (incident_id, action_type, target_id, risk, status, plan_hash, requested_by,"
                        + " rationale, expires_at, idempotency_key) VALUES (?, ?, ?, ?, 'AWAITING_APPROVAL', ?, ?, ?, ?, ?)"
                        + " ON CONFLICT (idempotency_key) DO NOTHING RETURNING id",
                Long.class, incidentId, action, target, risk(action), planHash(action, target), requestedBy,
                rationale, OffsetDateTime.now().plusMinutes(ttlMinutes), idempotencyKey);
        if (ids.isEmpty()) {
            return jdbc.queryForObject(
                    "SELECT id FROM recovery_plans WHERE idempotency_key = ?", Long.class, idempotencyKey);
        }
        long planId = ids.get(0);
        timeline.add(incidentId, "PLAN_PROPOSED", "Recovery plan #" + planId + ": " + action + " on " + target
                + " (from an agent proposal; awaiting human approval)");
        audit.record(requestedBy, "PLAN_PROPOSED", "recovery_plan", String.valueOf(planId),
                Map.of("action", action, "target", target, "source", "agent-proposal"));
        return planId;
    }

    // ---- 2. approval -> execution ----
    public Map<String, Object> approve(long planId, String approver) {
        Map<String, Object> p = load(planId);
        long incidentId = ((Number) p.get("incident_id")).longValue();
        String action = (String) p.get("action_type");
        String target = (String) p.get("target_id");

        if (!"AWAITING_APPROVAL".equals(p.get("status"))) {
            throw new BadRequestException("Plan is not awaiting approval");
        }
        if (Boolean.TRUE.equals(p.get("expired"))) {
            setStatus(planId, "EXPIRED");
            throw new BadRequestException("Plan expired");
        }
        if (approver.equalsIgnoreCase((String) p.get("requested_by"))) {
            throw new BadRequestException("Requester cannot approve their own plan");
        }
        if ("RESOLVED".equals(p.get("incident_status"))) {
            setStatus(planId, "CANCELLED");
            throw new BadRequestException("Incident is already resolved");
        }
        if (!planHash(action, target).equals(((String) p.get("plan_hash")).trim())) {
            setStatus(planId, "REJECTED_TAMPERED");
            audit.record(approver, "PLAN_TAMPER_DETECTED", "recovery_plan", String.valueOf(planId), Map.of());
            throw new BadRequestException("Plan content changed after proposal");
        }
        String problem = ops.validate(action, target);
        if (problem != null) {
            setStatus(planId, "CANCELLED");
            timeline.add(incidentId, "PLAN_CANCELLED", "Policy check failed at approval: " + problem);
            throw new BadRequestException("Policy check failed: " + problem);
        }
        // Atomic state transition: a double click or race cannot approve twice.
        if (jdbc.update("UPDATE recovery_plans SET status = 'APPROVED' WHERE id = ? AND status = 'AWAITING_APPROVAL'", planId) != 1) {
            throw new BadRequestException("Plan was already decided");
        }
        jdbc.update("INSERT INTO recovery_approvals (plan_id, approver, decision) VALUES (?, ?, 'APPROVED')", planId, approver);
        audit.record(approver, "PLAN_APPROVED", "recovery_plan", String.valueOf(planId), Map.of("action", action, "target", target));
        timeline.add(incidentId, "PLAN_APPROVED", "Plan #" + planId + " approved by " + approver);
        return execute(planId, incidentId, action, target, (String) p.get("external_id"));
    }

    public void reject(long planId, String approver) {
        Map<String, Object> p = load(planId);
        if (jdbc.update("UPDATE recovery_plans SET status = 'REJECTED' WHERE id = ? AND status = 'AWAITING_APPROVAL'", planId) != 1) {
            throw new BadRequestException("Plan is not awaiting approval");
        }
        jdbc.update("INSERT INTO recovery_approvals (plan_id, approver, decision) VALUES (?, ?, 'REJECTED')", planId, approver);
        audit.record(approver, "PLAN_REJECTED", "recovery_plan", String.valueOf(planId), Map.of());
        timeline.add(((Number) p.get("incident_id")).longValue(), "PLAN_REJECTED", "Plan #" + planId + " rejected by " + approver);
    }

    private Map<String, Object> execute(long planId, long incidentId, String action, String target, String ext) {
        if (jdbc.update("UPDATE recovery_plans SET status = 'EXECUTING' WHERE id = ? AND status = 'APPROVED'", planId) != 1) {
            throw new BadRequestException("Plan is not in an executable state");
        }
        long execId = jdbc.queryForObject(
                "INSERT INTO recovery_executions (plan_id, status) VALUES (?, 'RUNNING') RETURNING id", Long.class, planId);
        audit.record(AGENT, "EXECUTION_STARTED", "recovery_plan", String.valueOf(planId), Map.of("action", action, "target", target));

        ExecutionResult result;
        try {
            result = ops.execute(action, target);
        } catch (Exception ex) {
            log.error("Execution failed for plan {}", planId, ex);
            result = new ExecutionResult(false, "Execution error: " + ex.getClass().getSimpleName());
        }
        boolean verified = false;
        String verification = "not attempted";
        if (result.success()) {
            String[] v = verify(ext);
            verified = "true".equals(v[0]);
            verification = v[1];
        }
        String finalStatus = !result.success() ? "FAILED" : verified ? "SUCCEEDED" : "EXECUTED_UNVERIFIED";
        jdbc.update("UPDATE recovery_executions SET status = ?, detail = ?, finished_at = now(), verified = ?,"
                + " verification_detail = ? WHERE id = ?", finalStatus, result.detail(), verified, verification, execId);
        setStatus(planId, finalStatus);
        if (verified) {
            jdbc.update("UPDATE incidents SET status = 'RESOLVED', resolved_at = now() WHERE id = ? AND status <> 'RESOLVED'", incidentId);
        }
        timeline.add(incidentId, "EXECUTION_" + finalStatus, result.detail() + "; verification: " + verification);
        audit.record(AGENT, "EXECUTION_FINISHED", "recovery_plan", String.valueOf(planId),
                Map.of("status", finalStatus, "verified", String.valueOf(verified)));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("planId", planId);
        out.put("status", finalStatus);
        out.put("verified", verified);
        out.put("detail", result.detail());
        out.put("verification", verification);
        return out;
    }

    /** Polls the provider until CPU is below the threshold or the timeout passes. Returns {verified, detail}. */
    private String[] verify(String ext) {
        long deadline = System.nanoTime() + verifySeconds * 1_000_000_000L;
        double last = Double.NaN;
        while (System.nanoTime() < deadline) {
            try {
                var pts = provider.metrics(ext, "CPU_UTILIZATION", Instant.now().minusSeconds(120), Instant.now());
                if (!pts.isEmpty()) {
                    last = pts.get(pts.size() - 1).value();
                    if (last < threshold) {
                        return new String[] {"true", String.format(Locale.ROOT, "CPU %.1f%% is below %.0f%%", last, threshold)};
                    }
                }
                Thread.sleep(3000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ex) {
                log.warn("Verification sample failed: {}", ex.getMessage());
            }
        }
        return new String[] {"false", Double.isNaN(last) ? "no metric samples within timeout"
                : String.format(Locale.ROOT, "CPU still %.1f%% after %ds", last, verifySeconds)};
    }

    private Map<String, Object> load(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT p.id, p.incident_id, p.action_type, p.target_id, p.status, p.plan_hash, p.requested_by,"
                        + " (p.expires_at < now()) AS expired, i.status AS incident_status, r.external_id"
                        + " FROM recovery_plans p JOIN incidents i ON i.id = p.incident_id"
                        + " JOIN cloud_resources r ON r.id = i.resource_id WHERE p.id = ?", id);
        if (rows.isEmpty()) {
            throw new BadRequestException("Plan not found");
        }
        return rows.get(0);
    }

    private void setStatus(long id, String status) {
        jdbc.update("UPDATE recovery_plans SET status = ? WHERE id = ?", status, id);
    }

    static String planHash(String action, String target) {
        return Hashing.sha256(action + "|" + target);
    }

    static String risk(String action) {
        return "REBOOT_INSTANCE".equals(action) ? "MEDIUM" : "LOW";
    }
}
