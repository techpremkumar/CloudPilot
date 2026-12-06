package dev.cloudpilot.agent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Loads everything an agent is allowed to know about one incident. Read-only by construction. */
@Component
public class IncidentContext {

    public record Evidence(long id, String source, String description, String payload, Instant collectedAt) {}

    public record MetricSummary(int samples, double min, double max, double avg, Instant latest) {}

    public record PriorHypothesis(int rank, String summary, double confidence, List<Long> evidenceIds,
                                  String actionType, String targetId) {}

    public record Snapshot(
            long incidentId,
            long resourceId,
            String externalId,
            String resourceName,
            String resourceType,
            String severity,
            String status,
            String incidentType,
            String title,
            Instant detectedAt,
            Instant investigatedAt,
            Instant resolvedAt,
            MetricSummary cpu,
            List<Evidence> evidence,
            List<PriorHypothesis> priorHypotheses,
            List<String> timeline) {

        public String retrievalQuery() {
            return (title + " " + incidentType + " " + severity + " cpu saturation incident response recovery policy")
                    .toLowerCase(java.util.Locale.ROOT);
        }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public IncidentContext(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public Snapshot load(long incidentId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT i.id, i.type, i.severity, i.status, i.title, i.detected_at, i.investigated_at,"
                        + " i.resolved_at, r.id AS resource_id, r.external_id, r.name AS resource_name, r.type AS resource_type"
                        + " FROM incidents i JOIN cloud_resources r ON r.id = i.resource_id WHERE i.id = ?", incidentId);
        if (rows.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Incident " + incidentId + " not found");
        }
        Map<String, Object> row = rows.get(0);
        long resourceId = ((Number) row.get("resource_id")).longValue();

        MetricSummary cpu = jdbc.query(
                "SELECT count(*) AS n, min(value) AS lo, max(value) AS hi, avg(value) AS mean, max(ts) AS latest"
                        + " FROM infrastructure_metrics WHERE resource_id = ? AND metric = 'CPU_UTILIZATION'"
                        + " AND ts > now() - interval '30 minutes'",
                rs -> {
                    if (!rs.next()) {
                        return new MetricSummary(0, 0, 0, 0, null);
                    }
                    int n = rs.getInt("n");
                    if (n == 0) {
                        return new MetricSummary(0, 0, 0, 0, null);
                    }
                    return new MetricSummary(n, rs.getDouble("lo"), rs.getDouble("hi"), rs.getDouble("mean"),
                            instant(rs.getObject("latest", OffsetDateTime.class)));
                }, resourceId);

        List<Evidence> evidence = jdbc.query(
                "SELECT id, source, description, payload, collected_at FROM evidence WHERE incident_id = ? ORDER BY id",
                (rs, i) -> new Evidence(rs.getLong("id"), rs.getString("source"), rs.getString("description"),
                        rs.getString("payload"), instant(rs.getObject("collected_at", OffsetDateTime.class))),
                incidentId);

        List<String> timeline = jdbc.queryForList(
                "SELECT occurred_at::text || ' ' || kind || ': ' || message FROM incident_events"
                        + " WHERE incident_id = ? ORDER BY id DESC LIMIT 25", String.class, incidentId);
        java.util.Collections.reverse(timeline);

        return new Snapshot(incidentId, resourceId,
                (String) row.get("external_id"),
                (String) row.get("resource_name"),
                (String) row.get("resource_type"),
                (String) row.get("severity"),
                (String) row.get("status"),
                (String) row.get("type"),
                (String) row.get("title"),
                instant(row.get("detected_at")),
                instant(row.get("investigated_at")),
                instant(row.get("resolved_at")),
                cpu, evidence, priorHypotheses(incidentId), timeline);
    }

    private List<PriorHypothesis> priorHypotheses(long incidentId) {
        List<String> json = jdbc.queryForList(
                "SELECT hypotheses FROM investigation_reports WHERE incident_id = ? ORDER BY revision DESC LIMIT 1",
                String.class, incidentId);
        if (json.isEmpty() || json.get(0) == null || json.get(0).isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json.get(0), new TypeReference<List<PriorHypothesis>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static Instant instant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof java.sql.Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof java.time.LocalDateTime local) {
            return local.toInstant(java.time.ZoneOffset.UTC);
        }
        return null;
    }
}
