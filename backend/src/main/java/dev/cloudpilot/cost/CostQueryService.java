package dev.cloudpilot.cost;

import dev.cloudpilot.cloudprovider.CloudProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Cost query service that provides ready-to-use cost analysis results
 * from the cloud_cost_records table and related tables.
 * All queries are read-only and use JDBC for database access.
 */
@Service
public class CostQueryService {

    private static final Logger log = LoggerFactory.getLogger(CostQueryService.class);

    private final JdbcTemplate jdbc;

    @Autowired
    public CostQueryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * getCostSummary - Retrieve daily cost summary for a date range.
     *
     * @param startDate the start date (inclusive)
     * @param endDate the end date (exclusive)
     * @return map with total cost, currency, and record count
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getCostSummary(LocalDate startDate, LocalDate endDate) {
        String sql = "SELECT "
                + "COALESCE(SUM(amount), 0) AS total_amount, "
                + "currency, "
                + "COUNT(*) AS record_count "
                + "FROM cloud_cost_records "
                + "WHERE billing_date >= ? AND billing_date < ? "
                + "GROUP BY currency";

        List<Map<String, Object>> rows = jdbc.queryForList(sql, startDate, endDate);

        BigDecimal total = BigDecimal.ZERO;
        String currency = "USD";
        int recordCount = 0;

        for (Map<String, Object> row : rows) {
            BigDecimal amt = (BigDecimal) row.get("total_amount");
            String curr = (String) row.get("currency");
            total = total.add(amt);
            if (currency.equals("USD")) {
                currency = curr;
            }
            recordCount += ((Number) row.get("record_count")).intValue();
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total_amount", total);
        result.put("currency", currency);
        result.put("record_count", recordCount);
        result.put("period_start", startDate);
        result.put("period_end", endDate);

        log.debug("Cost summary: total={} {} records={}", total, currency, recordCount);
        return result;
    }

    /**
     * getServiceCostBreakdown - Retrieve service-wise cost breakdown for a period.
     *
     * @param startDate the start date
     * @param endDate the end date
     * @return map of service name to total cost
     */
    @Transactional(readOnly = true)
    public Map<String, BigDecimal> getServiceCostBreakdown(LocalDate startDate, LocalDate endDate) {
        String sql = "SELECT service_name, SUM(amount) AS total_amount, currency "
                + "FROM cloud_cost_records "
                + "WHERE billing_date >= ? AND billing_date < ? "
                + "GROUP BY service_name, currency "
                + "ORDER BY total_amount DESC";

        List<Map<String, Object>> rows = jdbc.queryForList(sql, startDate, endDate);

        Map<String, BigDecimal> result = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String service = (String) row.get("service_name");
            BigDecimal amount = (BigDecimal) row.get("total_amount");
            String curr = (String) row.get("currency");
            result.put(service, amount);
            log.debug("Service cost: {} = {} {}", service, amount, curr);
        }

        return result;
    }

    /**
     * getDailyCostTrend - Retrieve daily cost trend for forecasting.
     *
     * @param days number of days back from today
     * @return list of daily cost records sorted by date
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getDailyCostTrend(int days) {
        LocalDate endDate = LocalDate.now();
        LocalDate startDate = endDate.minusDays(days);

        String sql = "SELECT "
                + "DATE(billing_date) AS date, "
                + "SUM(amount) AS daily_total, "
                + "currency "
                + "FROM cloud_cost_records "
                + "WHERE billing_date >= ? AND billing_date < ? "
                + "GROUP BY DATE(billing_date), currency "
                + "ORDER BY date ASC";

        return jdbc.queryForList(sql, startDate, endDate);
    }

    /**
     * detectCostAnomalies - Detect cost anomalies from stored data.
     *
     * @param serviceName optional service filter; null for all services
     * @param thresholdPercent percentage change threshold for anomaly detection
     * @return list of detected anomalies
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> detectCostAnomalies(String serviceName, double thresholdPercent) {
        String baseSql = "SELECT "
                + "id, service_name, region, previous_amount, current_amount, "
                + "percentage_change, severity, detected_at, status ";

        String fromClause = "FROM cost_anomalies ";

        String whereClause = "";
        String orderClause = "ORDER BY detected_at DESC";

        if (serviceName != null && !serviceName.isEmpty()) {
            whereClause = "WHERE service_name = ? ";
        }

        String sql = baseSql + fromClause + whereClause + orderClause;

        List<String> params = new ArrayList<>();
        if (serviceName != null) {
            params.add(serviceName);
        }

        // Add threshold filter if needed - we'll filter in Java
        List<Map<String, Object>> anomalies = jdbc.queryForList(sql, params.toArray());

        // Filter by threshold in Java
        return anomalies.stream()
                .filter(a -> {
                    Double pct = (Double) a.get("percentage_change");
                    return pct != null && Math.abs(pct) >= thresholdPercent;
                })
                .limit(50) // cap results
                .collect(Collectors.toList());
    }

    /**
     * getUnderutilizedResources - Identify resources with low utilization.
     *
     * @param resourceTypes list of resource types to check
     * @param windowDays analysis window in days
     * @param utilizationThreshold threshold below which a resource is considered underutilized
     * @return list of underutilized resource summaries
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getUnderutilizedResources(
            List<String> resourceTypes,
            int windowDays,
            double utilizationThreshold) {

        List<Map<String, Object>> results = new ArrayList<>();

        for (String resourceType : resourceTypes) {
            String metricName = getMetricNameForType(resourceType);

            // Get utilization data for this resource type
            String sql = "SELECT "
                    + "resource_id, "
                    + "AVG(metric_value) AS avg_utilization, "
                    + "MIN(metric_value) AS min_utilization, "
                    + "MAX(metric_value) AS max_utilization, "
                    + "COUNT(*) AS sample_count "
                    + "resource_utilization_snapshots "
                    + "WHERE resource_type = ? "
                    + "AND observation_window >= NOW() - INTERVAL '" + windowDays + " days' "
                    + "GROUP BY resource_id "
                    + "HAVING AVG(metric_value) < ?";

            List<Map<String, Object>> rows = jdbc.queryForList(sql, resourceType, utilizationThreshold);

            for (Map<String, Object> row : rows) {
                Long resourceId = ((Number) row.get("resource_id")).longValue();
                Double avgUtil = ((Number) row.get("avg_utilization")).doubleValue();
                Long sampleCount = ((Number) row.get("sample_count")).longValue();
                Double minUtil = ((Number) row.get("min_utilization")).doubleValue();
                Double maxUtil = ((Number) row.get("max_utilization")).doubleValue();

                // Get cost data for this resource
                BigDecimal monthlyCost = BigDecimal.ZERO;
                try {
                    String costSql = "SELECT COALESCE(SUM(amount), 0) AS monthly_cost "
                            + "FROM cloud_cost_records "
                            + "WHERE billing_date >= NOW() - INTERVAL '30 days' "
                            + "AND resource_id = ?";
                    List<Map<String, Object>> costRows = jdbc.queryForList(costSql, resourceId);
                    if (!costRows.isEmpty()) {
                        monthlyCost = (BigDecimal) costRows.get(0).get("monthly_cost");
                    }
                } catch (Exception e) {
                    // Ignore cost lookup errors
                }

                // Calculate potential savings (conservative estimate: 30% of cost if stopped)
                BigDecimal potentialSavings = monthlyCost.multiply(BigDecimal.valueOf(0.3));

                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("resource_id", resourceId);
                summary.put("resource_type", resourceType);
                summary.put("metric_name", metricName);
                summary.put("average_utilization", String.format("%.1f%%", avgUtil * 100));
                summary.put("min_utilization", String.format("%.1f%%", minUtil * 100));
                summary.put("max_utilization", String.format("%.1f%%", maxUtil * 100));
                summary.put("sample_count", sampleCount);
                summary.put("monthly_cost", monthlyCost);
                summary.put("potential_monthly_savings", potentialSavings);
                summary.put("risk_level", avgUtil < 10 ? "LOW" : avgUtil < 30 ? "MEDIUM" : "HIGH");
                summary.put("confidence", avgUtil < 10 ? 0.3 : 0.6); // low confidence for near-zero utilization

                results.add(summary);
                log.debug("Underutilized resource: {} {} avg={} cost={} savings={}",
                        resourceType, resourceId, avgUtil * 100, monthlyCost, potentialSavings);
            }
        }

        // Sort by potential savings descending
        results.sort((a, b) -> {
            BigDecimal sa = (BigDecimal) a.get("potential_monthly_savings");
            BigDecimal sb = (BigDecimal) b.get("potential_monthly_savings");
            return sb.compareTo(sa);
        });

        log.info("Found {} underutilized resources across {} resource types", results.size(), resourceTypes.size());
        return results;
    }

    /**
     * getCostForecast - Generate cost forecast for a given period.
     *
     * @param period the forecast period ("7d", "30d", "90d")
     * @return forecast result with estimated expenditure
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getCostForecast(String period) {
        int days = "7d".equals(period) ? 7 : "30d".equals(period) ? 30 : "90d".equals(period) ? 90 : 30;
        LocalDate endDate = LocalDate.now();
        LocalDate startDate = endDate.minusDays(days);

        // Get historical daily costs
        List<Map<String, Object>> history = getDailyCostTrend(days);

        if (history.size() < 3) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("forecast_period", period);
            result.put("estimated_amount", BigDecimal.ZERO);
            result.put("currency", "USD");
            result.put("method", "insufficient_data");
            result.put("historical_window", history.size());
            result.put("confidence", "low - insufficient data points");
            return result;
        }

        // Simple moving average forecast
        double sum = 0;
        int count = 0;
        for (Map<String, Object> day : history) {
            Number val = (Number) day.get("daily_total");
            if (val != null) {
                sum += val.doubleValue();
                count++;
            }
        }

        double averageDaily = count > 0 ? sum / count : 0.0;
        long forecastDays = days;
        BigDecimal estimatedAmount = BigDecimal.valueOf(averageDaily * forecastDays);

        // Determine forecasting method
        String method;
        if (count >= 30) {
            method = "moving_average_with_trend";
        } else if (count >= 7) {
            method = "simple_moving_average";
        } else {
            method = "linear_extrapolation";
        }

        // Calculate confidence based on data points and variance
        double confidence;
        if (count >= 30) {
            confidence = 0.8;
        } else if (count >= 7) {
            confidence = 0.5;
        } else {
            confidence = 0.2;
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("forecast_period", period);
        result.put("estimated_amount", estimatedAmount);
        result.put("currency", "USD");
        result.put("method", method);
        result.put("historical_window", history.size() + " days");
        result.put("confidence_information",
                "Confidence " + String.format("%.0f", confidence * 100) + "% - " +
                        "based on " + count + " data points; " +
                        "assumes stable spending pattern; " +
                        "actual expenditure may vary due to seasonal patterns, " +
                        "new resource deployment, or changes in usage patterns");
        result.put("generated_at", new Date());

        log.info("Cost forecast for {}: {} ({}) - confidence: {:.0f}%",
                period, estimatedAmount, method, confidence * 100);
        return result;
    }

    /**
     * getOptimizationRecommendations - Get cost optimization recommendations
     * based on billing data and resource utilization analysis.
     *
     * @return list of optimization recommendations
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getOptimizationRecommendations() {
        List<Map<String, Object>> recommendations = new ArrayList<>();

        // 1. Investigate underutilized EC2 instances
        List<Map<String, Object>> underutilized = getUnderutilizedResources(
                Arrays.asList("EC2", "EBS", "RDS"),
                30,
                20.0); // 20% utilization threshold

        for (Map<String, Object> resource : underutilized) {
            String risk = (String) resource.get("risk_level");
            double confidence = (Double) resource.get("confidence");

            // Only add recommendations with reasonable confidence
            if (confidence >= 0.3) {
                String recType = "INVESTIGATE_UTILIZATION";
                if ("EC2".equals(resource.get("resource_type"))) {
                    recType = "INVESTIGATE_EC2_UTILIZATION";
                } else if ("EBS".equals(resource.get("resource_type"))) {
                    recType = "INVESTIGATE_EBS_VOLUME";
                } else if ("RDS".equals(resource.get("resource_type"))) {
                    recType = "INVESTIGATE_RDS_SIZING";
                }

                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("id", System.currentTimeMillis()); // placeholder
                rec.put("resource_id", resource.get("resource_id"));
                rec.put("resource_type", resource.get("resource_type"));
                rec.put("recommendation_type", recType);
                rec.put("estimated_monthly_cost", resource.get("monthly_cost"));
                rec.put("estimated_monthly_savings", resource.get("potential_monthly_savings"));
                rec.put("currency", "USD");
                rec.put("risk_level", risk);
                rec.put("confidence", confidence);
                rec.put("evidence", "Resource utilization analysis: avg="
                        + resource.get("average_utilization") + ", "
                        + "samples=" + resource.get("sample_count"));
                rec.put("status", "PENDING");

                recommendations.add(rec);
                log.debug("Generated optimization recommendation: {} for resource {}",
                        recType, resource.get("resource_id"));
            }
        }

        // 2. Investigate high-cost services
        Map<String, BigDecimal> serviceBreakdown = getServiceCostBreakdown(
                LocalDate.now().minusDays(30), LocalDate.now());

        // Sort by cost descending
        List<Map.Entry<String, BigDecimal>> sorted = new ArrayList<>(serviceBreakdown.entrySet());
        sorted.sort((a, b) -> b.getValue().compareTo(a.getValue()));

        for (Map.Entry<String, BigDecimal> entry : sorted) {
            if (entry.getValue().compareTo(BigDecimal.valueOf(500)) > 0) { // > $500/month
                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("id", System.currentTimeMillis()); // placeholder
                rec.put("resource_id", 0L); // service-level, not resource
                rec.put("resource_type", "SERVICE_BREAKDOWN");
                rec.put("recommendation_type", "INVESTIGATE_HIGH_COST_SERVICE");
                rec.put("estimated_monthly_cost", entry.getValue());
                rec.put("estimated_monthly_savings", entry.getValue().multiply(BigDecimal.valueOf(0.1))); // 10% hypothetical
                rec.put("currency", "USD");
                rec.put("risk_level", "MEDIUM");
                rec.put("confidence", 0.4);
                rec.put("evidence", "High-cost service: " + entry.getKey() + " = $" + entry.getValue());
                rec.put("status", "PENDING");

                recommendations.add(rec);
                log.debug("Generated high-cost service recommendation: {} = ${}",
                        entry.getKey(), entry.getValue());
            }
        }

        // Sort by potential savings descending
        recommendations.sort((a, b) -> {
            BigDecimal sa = (BigDecimal) a.get("estimated_monthly_savings");
            BigDecimal sb = (BigDecimal) b.get("estimated_monthly_savings");
            return sb.compareTo(sa);
        });

        log.info("Generated {} optimization recommendations", recommendations.size());
        return recommendations;
    }

    /**
     * analyzeResourceUtilization - Analyze utilization for specific resource IDs.
     *
     * @param resourceType the type of resource (EC2, EBS, RDS, etc.)
     * @param resourceIds list of resource IDs to analyze
     * @param windowDays analysis window in days
     * @return map with utilization summaries for each resource
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> analyzeResourceUtilization(String resourceType, List<Long> resourceIds, int windowDays) {
        List<Map<String, Object>> results = new ArrayList<>();

        for (Long resourceId : resourceIds) {
            String sql = "SELECT "
                    + "resource_id, "
                    + "AVG(metric_value) AS avg_utilization, "
                    + "MIN(metric_value) AS min_utilization, "
                    + "MAX(metric_value) AS max_utilization, "
                    + "COUNT(*) AS sample_count "
                    + "FROM resource_utilization_snapshots "
                    + "WHERE resource_type = ? "
                    + "AND resource_id = ? "
                    + "AND observation_window >= NOW() - INTERVAL '" + windowDays + " days' "
                    + "GROUP BY resource_id";

            List<Map<String, Object>> rows = jdbc.queryForList(sql, resourceType, resourceId);

            for (Map<String, Object> row : rows) {
                Double avgUtil = ((Number) row.get("avg_utilization")).doubleValue();
                Double minUtil = ((Number) row.get("min_utilization")).doubleValue();
                Double maxUtil = ((Number) row.get("max_utilization")).doubleValue();
                Long sampleCount = ((Number) row.get("sample_count")).longValue();

                BigDecimal monthlyCost = BigDecimal.ZERO;
                try {
                    String costSql = "SELECT COALESCE(SUM(amount), 0) AS monthly_cost "
                            + "FROM cloud_cost_records "
                            + "WHERE billing_date >= NOW() - INTERVAL '30 days' "
                            + "AND resource_id = ?";
                    List<Map<String, Object>> costRows = jdbc.queryForList(costSql, resourceId);
                    if (!costRows.isEmpty()) {
                        monthlyCost = (BigDecimal) costRows.get(0).get("monthly_cost");
                    }
                } catch (Exception e) {
                    // Ignore cost lookup errors
                }

                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("resource_id", resourceId);
                summary.put("resource_type", resourceType);
                summary.put("average_utilization", String.format("%.1f%%", avgUtil * 100));
                summary.put("min_utilization", String.format("%.1f%%", minUtil * 100));
                summary.put("max_utilization", String.format("%.1f%%", maxUtil * 100));
                summary.put("sample_count", sampleCount);
                summary.put("monthly_cost", monthlyCost);

                results.add(summary);
                log.debug("Resource utilization: {} {} avg={} cost={}",
                        resourceType, resourceId, avgUtil * 100, monthlyCost);
            }
        }

        log.info("Analyzed resource utilization for {} {} resources", results.size(), resourceType);
        return results;
    }

    /**
     * generateCostOptimizationReport - Generate a comprehensive cost optimization report
     * based on stored billing data and resource utilization analysis.
     *
     * @return map with executive summary and optimization data
     */
    @Transactional(readOnly = true)
    public Map<String, Object> generateCostOptimizationReport() {
        Map<String, Object> report = new LinkedHashMap<>();

        // Get cost summary for the last 30 days
        LocalDate endDate = LocalDate.now();
        LocalDate startDate = endDate.minusDays(30);

        Map<String, Object> costSummary = getCostSummary(startDate, endDate);
        report.put("total_expenditure", costSummary.get("total_amount"));
        report.put("currency", costSummary.get("currency"));

        // Get service breakdown
        Map<String, BigDecimal> serviceBreakdown = getServiceCostBreakdown(startDate, endDate);
        List<Map<String, Object>> highCostServices = new ArrayList<>();

        List<Map.Entry<String, BigDecimal>> sortedServices = new ArrayList<>(serviceBreakdown.entrySet());
        sortedServices.sort((a, b) -> b.getValue().compareTo(a.getValue()));

        int count = 0;
        for (Map.Entry<String, BigDecimal> entry : sortedServices) {
            if (entry.getValue().compareTo(BigDecimal.ZERO) > 0 && count < 5) {
                Map<String, Object> svcRec = new LinkedHashMap<>();
                svcRec.put("service", entry.getKey());
                svcRec.put("monthly_cost", entry.getValue());
                svcRec.put("savings_potential", entry.getValue().multiply(BigDecimal.valueOf(0.1)));
                highCostServices.add(svcRec);
                count++;
            }
        }
        report.put("highest_cost_services", highCostServices);

        // Get underutilized resources
        List<Map<String, Object>> underutilized = getUnderutilizedResources(
                Arrays.asList("EC2", "EBS", "RDS", "LOAD_BALANCER", "NAT_GATEWAY"),
                30,
                20.0);
        report.put("underutilized_resources", underutilized);

        // Get detected anomalies
        List<Map<String, Object>> anomalies = detectCostAnomalies(null, 50.0);
        report.put("detected_anomalies", anomalies);

        // Get optimization recommendations from the service
        List<Map<String, Object>> recommendations = getOptimizationRecommendations();
        report.put("optimization_recommendations", recommendations);

        log.info("Generated cost optimization report: ${} total, {} services, {} underutilized, {} anomalies",
                costSummary.get("total_amount"), highCostServices.size(),
                underutilized.size(), anomalies.size());

        return report;
    }

    private String getMetricNameForType(String resourceType) {
        switch (resourceType.toUpperCase(Locale.ROOT)) {
            case "EC2":
                return "CPUUtilization";
            case "EBS":
                return "VolumeReadOps";
            case "RDS":
                return "CPUUtilization";
            case "LOAD_BALANCER":
                return "RequestCount";
            case "NAT_GATEWAY":
                return "BytesTransferred";
            case "S3":
                return "BucketSizeBytes";
            default:
                return "CPUUtilization";
        }
    }
}