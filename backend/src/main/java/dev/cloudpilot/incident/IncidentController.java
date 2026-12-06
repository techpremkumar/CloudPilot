package dev.cloudpilot.incident;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class IncidentController {

    private final JdbcTemplate jdbc;

    IncidentController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/incidents")
    List<Map<String, Object>> list() {
        return jdbc.queryForList(
                "SELECT i.id, i.type, i.severity, i.status, i.title, i.detected_at, i.investigated_at,"
                        + " i.resolved_at, r.external_id FROM incidents i JOIN cloud_resources r ON r.id = i.resource_id"
                        + " ORDER BY i.id DESC LIMIT 100");
    }

    @GetMapping("/api/incidents/{id}")
    Map<String, Object> detail(@PathVariable long id) {
        List<Map<String, Object>> inc = jdbc.queryForList(
                "SELECT i.id, i.type, i.severity, i.status, i.title, i.detected_at, i.investigated_at,"
                        + " i.resolved_at, r.external_id FROM incidents i JOIN cloud_resources r ON r.id = i.resource_id"
                        + " WHERE i.id = ?", id);
        if (inc.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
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
}
