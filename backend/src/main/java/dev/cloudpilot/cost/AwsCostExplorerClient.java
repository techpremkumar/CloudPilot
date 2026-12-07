package dev.cloudpilot.cost;

import dev.cloudpilot.cloudprovider.CloudProvider;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

/**
 * AWS Cost Explorer API client for retrieving cloud expenditure data.
 * Uses read-only AWS permissions via IAM roles or environment-based credential providers.
 */
public interface AwsCostExplorerClient {

    /**
     * Retrieve daily cost data for a given date range and filter.
     *
     * @param startDate the start date (inclusive)
     * @param endDate the end date (exclusive)
     * @param filter optional filter for service, region, or usage type
     * @return list of daily cost records
     */
    List<CostRecord> getDailyCosts(LocalDate startDate, LocalDate endDate, String filter);

    /**
     * Retrieve monthly cost breakdown by service.
     *
     * @param month the month to retrieve data for
     * @param filter optional filter for region or service
     * @return map of service name to total cost
     */
    Map<String, BigDecimal> getMonthlyServiceBreakdown(LocalDate month, String filter);

    /**
     * Retrieve monthly cost breakdown by region.
     *
     * @param month the month to retrieve data for
     * @param filter optional filter for service
     * @return map of region name to total cost
     */
    Map<String, BigDecimal> getMonthlyRegionBreakdown(LocalDate month, String filter);

    /**
     * Retrieve usage-type breakdown for a given period.
     *
     * @param startDate the start date (inclusive)
     * @param endDate the end date (exclusive)
     * @param filter optional filter
     * @return map of usage type to total cost
     */
    Map<String, BigDecimal> getUsageTypeBreakdown(LocalDate startDate, LocalDate endDate, String filter);

    /**
     * Retrieve cost anomaly data from AWS Cost Explorer.
     *
     * @param serviceName the service to check for anomalies
     * @param anomalyDetectorId optional existing anomaly detector ID
     * @return anomaly detection results
     */
    AnomalyResult detectCostAnomalies(String serviceName, String anomalyDetectorId);

    /**
     * Retrieve resource utilization metrics from CloudWatch.
     *
     * @param resourceId the EC2/RDS resource ID
     * @param metricName the CloudWatch metric name
     * @param startDate the start date for the analysis window
     * @param endDate the end date for the analysis window
     * @return metric data points
     */
    List<UtilizationPoint> getResourceUtilization(long resourceId, String metricName, LocalDate startDate, LocalDate endDate);

    /**
     * Check if billing data is available for the given period.
     *
     * @param month the month to check
     * @return true if billing data exists, false if delayed/missing
     */
    boolean isBillingDataAvailable(LocalDate month);
}

/**
 * Cost record representing a single cost entry from AWS Cost Explorer.
 */
class CostRecord {
    public LocalDate date;
    public String service;
    public String region;
    public String usageType;
    public BigDecimal amount;
    public String currency;

    public CostRecord() {}
}

/**
 * Utilization point from CloudWatch metrics.
 */
class UtilizationPoint {
    public LocalDate timestamp;
    public BigDecimal value;
    public String unit;

    public UtilizationPoint() {}
}

/**
 * Anomaly detection result from AWS Cost Explorer.
 */
class AnomalyResult {
    public boolean anomalyDetected;
    public String serviceName;
    public BigDecimal previousAmount;
    public BigDecimal currentAmount;
    public double percentageChange;
    public String severity;
    public long detectionTimestamp;

    public AnomalyResult() {}
}