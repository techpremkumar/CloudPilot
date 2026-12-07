package dev.cloudpilot.incident;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.cloudpilot.audit.AuditService;
import dev.cloudpilot.cloudprovider.CloudProvider;
import dev.cloudpilot.events.Timeline;
import dev.cloudpilot.investigation.InvestigationService;
import dev.cloudpilot.web.BadRequestException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
class IncidentController {

    private final JdbcTemplate jdbc;
    private final InvestigationService investigationService;
    private final AuditService audit;
    private final Timeline timeline;
    private final ObjectMapper mapper;

    IncidentController(JdbcTemplate jdbc, InvestigationService investigationService,
                       AuditService audit, Timeline timeline, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.investigationService = investigationService;
        this.audit = audit;
        this.timeline = timeline;
        this.mapper = mapper;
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

    @PostMapping("/api/incidents/{id}/investigate")
    Map<String, Object> investigate(@PathVariable long id) {
        investigationService.investigate(id);
        // Return updated incident state
        List<Map<String, Object>> inc = jdbc.queryForList(
                "SELECT i.id, i.type, i.severity, i.status, i.title, i.detected_at, i.investigated_at,"
                        + " i.resolved_at, r.external_id FROM incidents i JOIN cloud_resources r ON r.id = i.resource_id"
                        + " WHERE i.id = ?", id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("incident", inc.isEmpty() ? null : inc.get(0));
        return out;
    }
}