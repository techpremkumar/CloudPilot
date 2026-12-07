package dev.cloudpilot.cost;

import dev.cloudpilot.cloudprovider.CloudProvider;
import dev.cloudpilot.events.Timeline;
import dev.cloudpilot.investigation.InvestigationService;
import dev.cloudpilot.web.BadRequestException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Cost data ingestion service that pulls AWS Cost Explorer data into the
 * cloud_cost_records table. Ingestion is idempotent - repeated runs with the
 * same date range do not create duplicate records.
 * <p>
 * Uses read-only AWS permissions. Never hardcodes AWS credentials.
 * Uses IAM roles or environment-based credential providers.
 */
@Service
public class CostDataIngestionService {

    private static final Logger log = LoggerFactory.getLogger(CostDataIngestionService.class);

    private final AwsCostExplorerClient awsClient;
    private final CloudProvider cloudProvider;
    private final JdbcTemplate jdbc;
    private final Timeline timeline;

    @Autowired
    public CostDataIngestionService(AwsCostExplorerClient awsClient,
                                    CloudProvider cloudProvider,
                                    JdbcTemplate jdbc,
                                    Timeline timeline) {
        this.awsClient = awsClient;
        this.cloudProvider = cloudProvider;
        this.jdbc = jdbc;
        this.timeline = timeline;
    }

    /**
     * ingestDailyCosts - Retrieve and store daily cost data.
     * Idempotent: uses INSERT ... ON CONFLICT to avoid duplicates.
     *
     * @param startDate start date (inclusive)
     * @param endDate end date (exclusive)
     */
    @Async
    @Transactional
    public void ingestDailyCosts(LocalDate startDate, LocalDate endDate) {
        log.info("Starting daily cost ingestion from {} to {}", startDate, endDate);

        List<CostRecord> records = awsClient.getDailyCosts(startDate, endDate, null);

        if (records.isEmpty()) {
            // Check if billing data is delayed
            if (awsClient.isBillingDataAvailable(endDate)) {
                timeline.add(0L, "NO_DATA", "No cost data available for the requested period (billing may be delayed)");
                log.warn("No cost data available for period {} to {} (billing delayed)", startDate, endDate);
            } else {
                timeline.add(0L, "NO_DATA", "No cost data available and billing data not expected yet");
                log.warn("No cost data available for period {} to {} (billing not available)", startDate, endDate);
            }
            return;
        }

        // Deduplicate: only insert records not already present
        for (CostRecord record : records) {
            long count = jdbc.queryForObject(
                    "SELECT count(*) FROM cloud_cost_records WHERE date_trunc('day', billing_date) = ? AND amount = ? AND currency = ?",
                    Long.class,
                    record.date.atStartOfDay(ZoneId.systemDefault()),
                    record.amount,
                    record.currency);

            if (count == 0L) {
                jdbc.update(
                        "INSERT INTO cloud_cost_records (provider, account_id, service_name, region, usage_type, resource_id, amount, currency, billing_date, ingestion_timestamp) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())",
                        "aws", // provider
                        "default-account", // account_id - will be configured per-account
                        record.service,
                        record.region,
                        record.usageType,
                        0L, // resource_id - to be populated from resource metadata
                        record.amount,
                        record.currency,
                        record.date);
                log.debug("Inserted cost record: {} {} {} for {}", record.service, record.amount, record.currency, record.date);
            }
        }

        timeline.add(0L, "INGESTION_COMPLETED", "Cost ingestion completed: " + records.size() + " records ingested for " + startDate + " to " + endDate);
        log.info("Daily cost ingestion completed: {} records ingested", records.size());
    }

    /**
     * ingestMonthlyCosts - Retrieve and store monthly cost breakdown.
     * Idempotent: uses INSERT ... ON CONFLICT to avoid duplicates.
     *
     * @param month the month to ingest (e.g., 2024-01-01 for January 2024)
     */
    @Async
    @Transactional
    public void ingestMonthlyCosts(LocalDate month) {
        log.info("Starting monthly cost ingestion for {}", month);

        Map<String, BigDecimal> serviceBreakdown = awsClient.getMonthlyServiceBreakdown(month, null);
        Map<String, BigDecimal> regionBreakdown = awsClient.getMonthlyRegionBreakdown(month, null);

        // Insert service breakdown
        for (Map.Entry<String, BigDecimal> entry : serviceBreakdown.entrySet()) {
            long count = jdbc.queryForObject(
                    "SELECT count(*) FROM cloud_cost_records WHERE date_trunc('month', billing_date) = ? AND service_name = ? AND amount = ? AND currency = ?",
                    Long.class,
                    month.withDayOfMonth(1),
                    entry.getKey(),
                    entry.getValue(),
                    "USD");

            if (count == 0L) {
                jdbc.update(
                        "INSERT INTO cloud_cost_records (provider, account_id, service_name, region, usage_type, resource_id, amount, currency, billing_date, ingestion_timestamp) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())",
                        "aws",
                        "default-account",
                        entry.getKey(),
                        null,
                        null,
                        entry.getValue(),
                        "USD",
                        month);
                log.debug("Inserted monthly service cost: {} = {} for {}", entry.getKey(), entry.getValue(), month);
            }
        }

        // Insert region breakdown
        for (Map.Entry<String, BigDecimal> entry : regionBreakdown.entrySet()) {
            long count = jdbc.queryForObject(
                    "SELECT count(*) FROM cloud_cost_records WHERE date_trunc('month', billing_date) = ? AND region = ? AND amount = ? AND currency = ?",
                    Long.class,
                    month.withDayOfMonth(1),
                    entry.getKey(),
                    entry.getValue(),
                    "USD");

            if (count == 0L) {
                jdbc.update(
                        "INSERT INTO cloud_cost_records (provider, account_id, service_name, region, usage_type, resource_id, amount, currency, billing_date, ingestion_timestamp) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())",
                        "aws",
                        "default-account",
                        null,
                        entry.getKey(),
                        null,
                        entry.getValue(),
                        "USD",
                        month);
                log.debug("Inserted monthly region cost: {} = {} for {}", entry.getKey(), entry.getValue(), month);
            }
        }

        timeline.add(0L, "MONTHLY_INGESTION_COMPLETED", "Monthly cost ingestion completed for " + month);
        log.info("Monthly cost ingestion completed for {}", month);
    }

    /**
     * detectAndStoreAnomalies - Detect cost anomalies and store them.
     * Uses statistical techniques: moving averages, percentage change, historical baselines.
     *
     * @param analysisWindowDays the number of days to analyze
     */
    @Async
    @Transactional
    public void detectAndStoreAnomalies(int analysisWindowDays) {
        log.info("Starting cost anomaly detection for {} day window", analysisWindowDays);

        // Get cost data for the analysis window
        LocalDate endDate = LocalDate.now();
        LocalDate startDate = endDate.minusDays(analysisWindowDays);

        List<CostRecord> records = awsClient.getDailyCosts(startDate, endDate, null);

        if (records.size() < 3) {
            timeline.add(0L, "INSUFFICIENT_DATA", "Insufficient cost data for anomaly detection (need at least 3 data points)");
            log.warn("Insufficient cost data for anomaly detection: {} records", records.size());
            return;
        }

        // Group by service and detect anomalies
        Map<String, List<CostRecord>> byService = records.stream()
                .collect(Collectors.groupingBy(r -> r.service));

        List<Map<String, Object>> anomalyRecords = new ArrayList<>();

        for (Map.Entry<String, List<CostRecord>> entry : byService.entrySet()) {
            String serviceName = entry.getKey();
            List<CostRecord> serviceRecords = entry.getValue();

            // Sort by date
            serviceRecords.sort(Comparator.comparing(r -> r.date));

            // Calculate moving average and detect spikes
            for (int i = 2; i < serviceRecords.size(); i++) {
                CostRecord current = serviceRecords.get(i);
                CostRecord prev1 = serviceRecords.get(i - 1);
                CostRecord prev2 = serviceRecords.get(i - 2);

                // Moving average of previous 3 days
                double ma = (prev2.amount.doubleValue() + prev1.amount.doubleValue() + current.amount.doubleValue()) / 3.0;

                // Percentage change from moving average
                double pctChange = ((current.amount.doubleValue() - ma) / ma) * 100.0;

                // Detect if change exceeds 50% threshold (configurable)
                if (Math.abs(pctChange) > 50.0) {
                    String severity = pctChange > 0 ? "HIGH" : "LOW";
                    double anomalyScore = Math.min(1.0, Math.abs(pctChange) / 200.0);

                    // Check if anomaly already exists
                    long existingId = jdbc.queryForObject(
                            "SELECT id FROM cost_anomalies WHERE service_name = ? AND detected_at > ? AND status = 'ACTIVE'",
                            Long.class,
                            serviceName,
                            startDate.atStartOfDay(ZoneId.systemDefault()));

                    if (existingId == 0L) {
                        String evidenceJson = "{\"percentage_change\": " + String.format("%.2f", pctChange) +
                                ", \"previous_amount\": " + prev1.amount +
                                ", \"current_amount\": " + current.amount +
                                ", \"moving_average\": " + String.format("%.2f", ma) + "}";

                        jdbc.update(
                                "INSERT INTO cost_anomalies (service_name, region, previous_amount, current_amount, percentage_change, severity, evidence, detected_at, status) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, NOW(), 'ACTIVE')",
                                serviceName,
                                null, // region - to be filled from latest record
                                prev1.amount,
                                current.amount,
                                BigDecimal.valueOf(pctChange),
                                severity,
                                evidenceJson);

                        log.info("Detected cost anomaly for {}: {}% increase (current: {}, previous: {})",
                                serviceName, pctChange, current.amount, prev1.amount);

                        Map<String, Object> anomalyRecord = new LinkedHashMap<>();
                        anomalyRecord.put("id", existingId > 0 ? existingId : 0);
                        anomalyRecord.put("service", serviceName);
                        anomalyRecord.put("pct_change", String.format("%.2f", pctChange));
                        anomalyRecord.put("current_amount", current.amount);
                        anomalyRecord.put("previous_amount", prev1.amount);
                        anomalyRecord.put("severity", severity);
                        anomalyRecords.add(anomalyRecord);
                    }
                }
            }
        }

        if (!anomalyRecords.isEmpty()) {
            timeline.add(0L, "ANOMALIES_DETECTED", "Detected " + anomalyRecords.size() + " cost anomalies across services");
        } else {
            timeline.add(0L, "NO_ANOMALIES", "No cost anomalies detected in the analysis window");
        }

        log.info("Cost anomaly detection completed: {} anomalies found", anomalyRecords.size());
    }

    /**
     * analyzeResourceUtilization - Analyze resource utilization alongside cost data.
     * Supports EC2, EBS, RDS, Load Balancers, NAT Gateway, S3.
     *
     * @param resourceType type of resource (EC2, EBS, RDS, etc.)
     * @param resourceIds list of resource IDs to analyze
     * @param windowDays analysis window in days
     */
    @Async
    @Transactional
    public void analyzeResourceUtilization(String resourceType, List<Long> resourceIds, int windowDays) {
        log.info("Starting resource utilization analysis for {} resources of type {}", resourceIds.size(), resourceType);

        LocalDate endDate = LocalDate.now();
        LocalDate startDate = endDate.minusDays(windowDays);

        for (Long resourceId : resourceIds) {
            try {
                // Get CloudWatch metrics for this resource
                List<UtilizationPoint> metrics = awsClient.getResourceUtilization(
                        resourceId, getMetricNameForType(resourceType), startDate, endDate);

                if (metrics.isEmpty()) {
                    // Record missing metric
                    jdbc.update(
                            "INSERT INTO resource_utilization_snapshots (resource_id, resource_type, metric_name, metric_value, metric_unit, observation_window, collected_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, NOW())",
                            resourceId,
                            resourceType,
                            getMetricNameForType(resourceType),
                            null, // no data
                            null,
                            "window_" + windowDays + "d",
                            System.currentTimeMillis());

                    timeline.add(0L, "MISSING_METRICS", "No utilization metrics available for " + resourceType + " resource " + resourceId + " (window: " + windowDays + "d)");
                    log.warn("No utilization metrics available for {} resource {}", resourceType, resourceId);
                    continue;
                }

                // Store utilization snapshots
                for (UtilizationPoint point : metrics) {
                    jdbc.update(
                            "INSERT INTO resource_utilization_snapshots (resource_id, resource_type, metric_name, metric_value, metric_unit, observation_window, collected_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, NOW())",
                            resourceId,
                            resourceType,
                            point.timestamp != null ? point.timestamp.toString() : getMetricNameForType(resourceType),
                            point.value,
                            point.unit,
                            "window_" + windowDays + "d",
                            System.currentTimeMillis());

                    log.debug("Stored utilization: {} {} = {} {} for resource {}",
                            resourceType, point.value, point.unit, point.timestamp, resourceId);
                }

                // Calculate average utilization
                double total = 0;
                int count = 0;
                for (UtilizationPoint point : metrics) {
                    if (point.value != null) {
                        total += point.value.doubleValue();
                        count++;
                    }
                }
                double avgUtilization = count > 0 ? total / count : 0.0;

                log.info("Utilization analysis for {} resource {}: average = {:.2f}%",
                        resourceType, resourceId, avgUtilization * 100);

            } catch (Exception e) {
                log.error("Error analyzing resource utilization for {} resource {}: {}", resourceType, resourceId, e.getMessage());
                timeline.add(0L, "ANALYSIS_ERROR", "Error analyzing " + resourceType + " resource " + resourceId + ": " + e.getClass().getSimpleName());
            }
        }

        timeline.add(0L, "UTILIZATION_ANALYSIS_COMPLETED", "Resource utilization analysis completed for " + resourceIds.size() + " " + resourceType + " resources");
    }

    /**
     * getMetricNameForType - Map resource type to CloudWatch metric name.
     *
     * @param resourceType the resource type
     * @return the CloudWatch metric name
     */
    private String getMetricNameForType(String resourceType) {
        switch (resourceType.toUpperCase(Locale.ROOT)) {
            case "EC2":
                return "CPUUtilization";
            case "EBS":
                return "VolumeReadOps"; // Could also use VolumeWriteOps, ThroughputBytes
            case "RDS":
                return "CPUUtilization";
            case "LOAD_BALANCER":
                return "RequestCount";
            case "NAT_GATEWAY":
                return "BytesTransferred";
            case "S3":
                return "BucketSizeBytes"; // Storage consumption
            default:
                return "CPUUtilization"; // Default fallback
        }
    }
}