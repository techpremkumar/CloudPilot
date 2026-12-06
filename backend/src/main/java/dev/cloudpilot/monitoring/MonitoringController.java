package dev.cloudpilot.monitoring;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class MonitoringController {

    private final JdbcTemplate jdbc;

    MonitoringController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/api/resources")
    List<Map<String, Object>> resources() {
        return jdbc.queryForList(
                "SELECT id, provider, external_id, name, type, state, updated_at FROM cloud_resources ORDER BY id");
    }

    @GetMapping("/api/metrics")
    List<Map<String, Object>> metrics(@RequestParam long resourceId,
                                      @RequestParam(defaultValue = "CPU_UTILIZATION") String metric,
                                      @RequestParam(defaultValue = "30") int minutes) {
        int m = Math.max(1, Math.min(minutes, 1440));
        return jdbc.queryForList(
                "SELECT ts, value FROM infrastructure_metrics WHERE resource_id = ? AND metric = ?"
                        + " AND ts > now() - (? * interval '1 minute') ORDER BY ts", resourceId, metric, m);
    }
}
