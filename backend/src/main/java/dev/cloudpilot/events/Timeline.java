package dev.cloudpilot.events;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class Timeline {
    private final JdbcTemplate jdbc;

    Timeline(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void add(long incidentId, String kind, String message) {
        jdbc.update("INSERT INTO incident_events (incident_id, kind, message) VALUES (?, ?, ?)",
                incidentId, kind, message);
    }
}
