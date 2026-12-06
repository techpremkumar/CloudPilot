package dev.cloudpilot.monitoring;

import dev.cloudpilot.cloudprovider.CloudProvider;
import dev.cloudpilot.cloudprovider.CloudProvider.ResourceInfo;
import dev.cloudpilot.events.Events;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class MonitoringService {

    private static final Logger log = LoggerFactory.getLogger(MonitoringService.class);
    private static final List<String> METRICS = List.of("CPU_UTILIZATION", "MEMORY_USED_PERCENT");

    private final JdbcTemplate jdbc;
    private final CloudProvider provider;
    private final ApplicationEventPublisher publisher;
    private final double threshold;
    private final int consecutive;

    MonitoringService(JdbcTemplate jdbc, CloudProvider provider, ApplicationEventPublisher publisher,
                      @Value("${cloudpilot.monitoring.cpu-threshold:80}") double threshold,
                      @Value("${cloudpilot.monitoring.consecutive-samples:3}") int consecutive) {
        this.jdbc = jdbc;
        this.provider = provider;
        this.publisher = publisher;
        this.threshold = threshold;
        this.consecutive = consecutive;
    }

    @Scheduled(fixedDelayString = "${cloudpilot.monitoring.poll-interval-ms:10000}",
            initialDelayString = "${cloudpilot.monitoring.initial-delay-ms:5000}")
    public void poll() {
        List<ResourceInfo> resources;
        try {
            resources = provider.listResources();
        } catch (Exception e) {
            log.warn("Could not list resources: {}", e.getMessage());
            return;
        }
        for (ResourceInfo r : resources) {
            try {
                long id = upsert(r);
                collect(id, r);
                detect(id, r);
            } catch (Exception e) {
                log.warn("Monitoring failed for {}: {}", r.externalId(), e.getMessage());
            }
        }
    }

    @Scheduled(cron = "0 0 3 * * *")
    public void purgeOldMetrics() {
        int n = jdbc.update("DELETE FROM infrastructure_metrics WHERE ts < now() - interval '30 days'");
        log.info("Purged {} old metric rows", n);
    }

    private long upsert(ResourceInfo r) {
        Long id = jdbc.queryForObject(
                "INSERT INTO cloud_resources (provider, external_id, name, type, state) VALUES (?, ?, ?, ?, ?)"
                        + " ON CONFLICT (provider, external_id) DO UPDATE SET name = EXCLUDED.name,"
                        + " state = EXCLUDED.state, updated_at = now() RETURNING id",
                Long.class, provider.name(), r.externalId(), r.name(), r.type(), r.state());
        return id;
    }

    private void collect(long resourceId, ResourceInfo r) {
        Instant now = Instant.now();
        for (String metric : METRICS) {
            for (var p : provider.metrics(r.externalId(), metric, now.minusSeconds(900), now)) {
                jdbc.update("INSERT INTO infrastructure_metrics (resource_id, metric, ts, value) VALUES (?, ?, ?, ?)"
                                + " ON CONFLICT DO NOTHING",
                        resourceId, metric, OffsetDateTime.ofInstant(p.ts(), ZoneOffset.UTC), p.value());
            }
        }
    }

    private void detect(long resourceId, ResourceInfo r) {
        List<Double> last = jdbc.queryForList(
                "SELECT value FROM infrastructure_metrics WHERE resource_id = ? AND metric = 'CPU_UTILIZATION'"
                        + " ORDER BY ts DESC LIMIT ?", Double.class, resourceId, consecutive);
        if (last.size() < consecutive) {
            return;
        }
        if (last.stream().allMatch(v -> v > threshold)) {
            double peak = last.stream().mapToDouble(Double::doubleValue).max().orElse(0);
            publisher.publishEvent(new Events.AnomalyDetected(resourceId, r.externalId(), "HIGH_CPU", peak, consecutive));
        } else if (last.stream().allMatch(v -> v <= threshold)) {
            publisher.publishEvent(new Events.MetricsNormal(resourceId, r.externalId()));
        }
    }
}
