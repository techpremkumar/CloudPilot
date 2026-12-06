package dev.cloudpilot.incident;

import dev.cloudpilot.audit.AuditService;
import dev.cloudpilot.events.Events;
import dev.cloudpilot.events.Timeline;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class IncidentService {

    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher publisher;
    private final AuditService audit;
    private final Timeline timeline;

    IncidentService(JdbcTemplate jdbc, ApplicationEventPublisher publisher, AuditService audit, Timeline timeline) {
        this.jdbc = jdbc;
        this.publisher = publisher;
        this.audit = audit;
        this.timeline = timeline;
    }

    @EventListener
    public void onAnomaly(Events.AnomalyDetected e) {
        String severity = e.peak() >= 95 ? "CRITICAL" : "HIGH";
        String title = String.format(Locale.ROOT, "High CPU on %s (peak %.0f%%)", e.externalId(), e.peak());
        // The partial unique index makes this a no-op while an unresolved incident exists (deduplication).
        List<Long> ids = jdbc.queryForList(
                "INSERT INTO incidents (resource_id, type, severity, status, title) VALUES (?, ?, ?, 'OPEN', ?)"
                        + " ON CONFLICT (resource_id, type) WHERE status <> 'RESOLVED' DO NOTHING RETURNING id",
                Long.class, e.resourceId(), e.type(), severity, title);
        if (ids.isEmpty()) {
            return;
        }
        long id = ids.get(0);
        timeline.add(id, "DETECTED", String.format(Locale.ROOT,
                "CPU above threshold for %d consecutive samples (peak %.1f%%)", e.samples(), e.peak()));
        audit.record("cloudpilot-monitor", "INCIDENT_OPENED", "incident", String.valueOf(id),
                Map.of("resource", e.externalId(), "type", e.type()));
        publisher.publishEvent(new Events.IncidentOpened(id, e.resourceId(), e.externalId(), e.type()));
    }

    @EventListener
    public void onNormal(Events.MetricsNormal e) {
        List<Long> ids = jdbc.queryForList(
                "UPDATE incidents SET status = 'RESOLVED', resolved_at = now()"
                        + " WHERE resource_id = ? AND status <> 'RESOLVED' RETURNING id", Long.class, e.resourceId());
        for (Long id : ids) {
            timeline.add(id, "AUTO_RECOVERED", "CPU returned below threshold");
            audit.record("cloudpilot-monitor", "INCIDENT_AUTO_RESOLVED", "incident", String.valueOf(id),
                    Map.of("resource", e.externalId()));
        }
    }
}
