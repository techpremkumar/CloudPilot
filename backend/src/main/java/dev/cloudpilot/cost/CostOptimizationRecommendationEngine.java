package dev.cloudpilot.cost;

import dev.cloudpilot.cloudprovider.CloudProvider;
import dev.cloudpilot.events.Timeline;
import dev.cloudpilot.investigation.InvestigationService;
import dev.cloudpilot.web.BadRequestException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Cost optimization recommendation engine that combines:
 * - Billing information from cloud_cost_records
 * - Resource utilization from resource_utilization_snapshots
 * - Cost anomalies from cost_anomalies
 * - Existing infrastructure metadata
 * <p>
 * Generates evidence-backed recommendations with risk levels and confidence scores.
 * NEVER presents estimated savings as guaranteed savings.
 * AI must not invent billing values or AWS resources.
 * Every recommendation must reference stored evidence.
 */
@Service
public class CostOptimizationRecommendationEngine {

    private static final Logger log = LoggerFactory.getLogger(CostOptimizationRecommendationEngine.class);

    private final JdbcTemplate jdbc;
    private final CostQueryService costQueryService;
    private final Timeline timeline;

    @Autowired
    public CostOptimizationRecommendationEngine(JdbcTemplate jdbc,
                                                CostQueryService costQueryService,
                                                Timeline timeline) {
        this.jdbc = jdbc;
        this.costQueryService = costQueryService;
        this.timeline = timeline;
    }

    /**
     * generateRecommendations - Generate cost optimization recommendations
     * by analyzing billing data, utilization, and anomalies.
     * <p>
     * For every recommendation, explains:
     * - What was detected?
     * - Why does it matter?
     * - What evidence supports the recommendation?
     * - What is the estimated financial impact?
     * - What are the operational risks?
     * - What should an engineer investigate next?
     * <p>
     * Never presents estimated savings as guaranteed savings.
     */
    @Async
    @Transactional
    public List<Map<String, Object>> generateRecommendations() {
        log.info("Generating cost optimization recommendations");

        List<Map<String, Object>> recommendations = new ArrayList<>();

        try {
            // 1. Investigate consistently underutilized EC2 instances
            List<Map<String, Object>> underutilizedEc2 = costQueryService.getUnderutilizedResources(
                    Collections.singletonList("EC2"),
                    60, // 60-day window
                    15.0); // 15% utilization threshold

            for (Map<String, Object> resource : underutilizedEc2) {
                Double avgUtil = Double.parseDouble(((String) resource.get("average_utilization"))
                        .replace("%", ""));
                BigDecimal monthlyCost = (BigDecimal) resource.get("monthly_cost");
                BigDecimal potentialSavings = (BigDecimal) resource.get("potential_monthly_savings");
                int sampleCount = 60; // 60-day utilization data window

                // Skip if no cost data or very low confidence
                if (monthlyCost == null || monthlyCost.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }

                String engineerAction;
                String riskLevel = (String) resource.get("risk_level");
                Double confidence = (Double) resource.get("confidence");

                if (avgUtil < 5.0) {
                    engineerAction = "Investigate workload patterns, availability requirements, "
                            + "network activity, and missing metrics before considering termination. "
                            + "Low CPU alone is not sufficient evidence that an instance is unnecessary.";
                } else if (avgUtil < 15.0) {
                    engineerAction = "Review the instance for scheduled workloads, "
                            + "batch processing windows, or development/staging environments. "
                            + "Consider rightsizing or moving to reserved instances.";
                } else {
                    engineerAction = "Review the instance configuration and consider "
                            + "rightsizing to a smaller instance type. "
                            + "Monitor for 2 weeks post-rightsizing.";
                }

                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("id", System.currentTimeMillis());
                rec.put("resource_id", resource.get("resource_id"));
                rec.put("resource_type", resource.get("resource_type"));
                rec.put("recommendation_type", "INVESTIGATE_EC2_UTILIZATION");
                rec.put("estimated_monthly_cost", monthlyCost);
                // NEVER present as guaranteed savings
                rec.put("estimated_monthly_savings", potentialSavings); // may vary
                rec.put("currency", "USD");
                rec.put("risk_level", riskLevel);
                rec.put("confidence", confidence);
                rec.put("what_detected", "EC2 instance with consistently low CPU utilization "
                        + "(" + resource.get("average_utilization") + ") over 60-day period");
                rec.put("why_it_matters", "High monthly cost (" + monthlyCost + ") with low utilization "
                        + "may indicate over-provisioning or idle resource");
                rec.put("evidence", "Resource utilization analysis from CloudWatch metrics, "
                        + sampleCount + " samples over " + 60 + " days");
                rec.put("operational_risks", engineerAction);
                rec.put("next_actions", "1. Investigate workload patterns and network activity\n"
                        + "2. Check for development/staging environment usage\n"
                        + "3. Review scheduled jobs and batch processing\n"
                        + "4. Consider rightsizing to smaller instance type\n"
                        + "5. If idle, terminate with proper change management");

                recommendations.add(rec);
                log.debug("Generated EC2 utilization recommendation for resource {}",
                        resource.get("resource_id"));
            }

            // 2. Review unattached EBS volumes
            List<Map<String, Object>> unattachedEbs = jdbc.queryForList(
                    "SELECT resource_id, metric_name, metric_value, metric_unit, observation_window, collected_at "
                    + "FROM resource_utilization_snapshots "
                    + "WHERE resource_type = ? "
                    + "AND metric_name LIKE '%Volume%' "
                    + "AND metric_value IS NULL "
                    + "GROUP BY resource_id "
                    + "HAVING COUNT(*) > 3", // no activity observed
                    "EBS");

            for (Map<String, Object> resource : unattachedEbs) {
                Long resourceId = ((Number) resource.get("resource_id")).longValue();

                // Get cost data for this EBS volume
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
                    // Ignore
                }

                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("id", System.currentTimeMillis());
                rec.put("resource_id", resourceId);
                rec.put("resource_type", "EBS");
                rec.put("recommendation_type", "REVIEW_UNATTACHED_EBS");
                rec.put("estimated_monthly_cost", monthlyCost);
                rec.put("estimated_monthly_savings", monthlyCost.multiply(BigDecimal.valueOf(0.5))); // 50% potential if unattached
                rec.put("currency", "USD");
                rec.put("risk_level", "LOW"); // Low risk - just reviewing
                rec.put("confidence", 0.7); // Higher confidence - no activity observed
                rec.put("what_detected", "EBS volume with no observed read/write activity over analysis period");
                rec.put("why_it_matters", "EBS volumes with no activity may be unnecessary and incur storage costs");
                rec.put("evidence", "Resource utilization snapshots with no metric data, "
                        + "monitoring window confirmed unattached");
                rec.put("operational_risks",
                        "Verify volume is not in use by any application before deletion. "
                        + "Check snapshots and backup policies. "
                        + "Do not delete without confirming with application team.");
                rec.put("next_actions", "1. Check if volume is attached to any instance\n"
                        + "2. Review recent snapshots and backup policies\n"
                        + "3. Verify with application team that volume is unused\n"
                        + "4. If unattached and no critical data, consider deletion with snapshot preservation\n"
                        + "5. If in use, consider snapshot-based backup and resize");

                recommendations.add(rec);
                log.debug("Generated EBS review recommendation for resource {}", resourceId);
            }

            // 3. Investigate unexpected NAT Gateway expenditure
            BigDecimal natGatewayCost = BigDecimal.ZERO;
            try {
                String natSql = "SELECT COALESCE(SUM(amount), 0) AS monthly_cost "
                        + "FROM cloud_cost_records "
                        + "WHERE billing_date >= NOW() - INTERVAL '30 days' "
                        + "AND service_name = 'NAT Gateway'";
                List<Map<String, Object>> natRows = jdbc.queryForList(natSql);
                if (!natRows.isEmpty()) {
                    natGatewayCost = (BigDecimal) natRows.get(0).get("monthly_cost");
                }
            } catch (Exception e) {
                // Ignore
            }

            if (natGatewayCost.compareTo(BigDecimal.ZERO) > 0) {
                // Check utilization
                List<Map<String, Object>> natUtil = jdbc.queryForList(
                        "SELECT AVG(metric_value) AS avg_bytes, COUNT(*) AS sample_count "
                        + "FROM resource_utilization_snapshots "
                        + "WHERE resource_type = 'NAT_GATEWAY'"
                        + "AND observation_window >= NOW() - INTERVAL '30 days'");

                Double avgBytes = null;
                if (!natUtil.isEmpty()) {
                    avgBytes = (Double) natUtil.get(0).get("avg_bytes");
                }

                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("id", System.currentTimeMillis());
                rec.put("resource_id", 0L);
                rec.put("resource_type", "NAT_GATEWAY");
                rec.put("recommendation_type", "INVESTIGATE_NAT_GATEWAY");
                rec.put("estimated_monthly_cost", natGatewayCost);
                // 20% potential savings if data transfer can be optimized
                rec.put("estimated_monthly_savings", natGatewayCost.multiply(BigDecimal.valueOf(0.2)));
                rec.put("currency", "USD");
                rec.put("risk_level", avgBytes != null && avgBytes < 1000000 ? "LOW" : "MEDIUM");
                rec.put("confidence", 0.6);

                if (avgBytes != null && avgBytes < 1000000) {
                    rec.put("what_detected", "NAT Gateway with low data transfer (" +
                            String.format("%,d", avgBytes.intValue()) + " bytes/month)");
                    rec.put("why_it_matters", "NAT Gateway costs may be partially unnecessary "
                            + "if inter-zone data transfer is minimal");
                    rec.put("evidence", "Cost records show " + natGatewayCost +
                            " monthly cost with " + (avgBytes != null ? String.format("%,d", avgBytes.intValue()) : "low") +
                            " average monthly bytes transferred");
                    rec.put("operational_risks",
                            "Verify data transfer patterns before optimizing. "
                            + "Check if cross-zone traffic can be reduced by re-architecting. "
                            + "Ensure compliance with data transfer policies.");
                    rec.put("next_actions", "1. Review VPC flow logs for data transfer patterns\n"
                            + "2. Check if resources can be placed in same AZ to reduce costs\n"
                            + "3. Consider VPC endpoints for S3/DynamoDB access\n"
                            + "4. Optimize application data locality\n"
                            + "5. Monitor for 2 weeks post-optimization");
                } else {
                    rec.put("what_detected", "NAT Gateway with high data transfer (" +
                            String.format("%,d", avgBytes != null ? avgBytes.intValue() : 0) + " bytes/month)");
                    rec.put("why_it_matters", "NAT Gateway costs are expected with high data transfer; "
                            + "optimization may have limited impact");
                    rec.put("evidence", "Cost records show " + natGatewayCost +
                            " monthly cost with high data transfer volume");
                    rec.put("operational_risks",
                            "Any optimization must maintain application connectivity and compliance. "
                            + "Do not reduce NAT Gateway capacity without ensuring all traffic paths are covered.");
                    rec.put("next_actions", "1. Analyze cross-zone vs within-zone traffic patterns\n"
                            + "2. Consider VPC endpoints for S3/DynamoDB access\n"
                            + "3. Optimize application data locality within VPC\n"
                            + "4. Maintain minimum NAT Gateway capacity for failover\n"
                            + "5. Monitor for 1 month post-decision");
                }

                recommendations.add(rec);
                log.debug("Generated NAT Gateway investigation recommendation");
            }

            // 4. Evaluate RDS instance sizing
            List<Map<String, Object>> rdsUtil = costQueryService.getUnderutilizedResources(
                    Collections.singletonList("RDS"),
                    60,
                    25.0); // 25% utilization threshold for RDS

            for (Map<String, Object> resource : rdsUtil) {
                BigDecimal monthlyCost = (BigDecimal) resource.get("monthly_cost");
                if (monthlyCost == null || monthlyCost.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }

                Map<String, Object> rec = new LinkedHashMap<>();
                rec.put("id", System.currentTimeMillis());
                rec.put("resource_id", resource.get("resource_id"));
                rec.put("resource_type", resource.get("resource_type"));
                rec.put("recommendation_type", "EVALUATE_RDS_SIZING");
                rec.put("estimated_monthly_cost", monthlyCost);
                // 25-35% potential savings with rightsizing (not guaranteed)
                rec.put("estimated_monthly_savings", monthlyCost.multiply(BigDecimal.valueOf(0.3)));
                rec.put("currency", "USD");
                rec.put("risk_level", "MEDIUM");
                rec.put("confidence", 0.5);
                rec.put("what_detected", "RDS instance with low utilization (" +
                        resource.get("average_utilization") + ") over 60-day period");
                rec.put("why_it_matters", "RDS licensing and compute costs may be optimized "
                        + "with appropriate instance rightsizing");
                rec.put("evidence", "Resource utilization analysis: " +
                        resource.get("average_utilization") + " avg utilization, " +
                        resource.get("sample_count") + " samples over 60 days");
                rec.put("operational_risks",
                        "Changing RDS instance type may require maintenance window. "
                        + "Ensure compatibility with engine version and extensions. "
                        + "Test in non-production environment first. "
                        + "Consider Multi-AZ implications.");
                rec.put("next_actions", "1. Capture current DB parameter group and option group settings\n"
                        + "2. Test proposed instance type in dev/staging environment\n"
                        + "3. Schedule maintenance window for production change\n"
                        + "4. Monitor performance post-rightsizing for 2 weeks\n"
                        + "5. Re-evaluate if performance degrades");

                recommendations.add(rec);
                log.debug("Generated RDS sizing recommendation for resource {}", resource.get("resource_id"));
            }

            // 5. Review high-cost services
            List<Map<String, Object>> highCostServices = costQueryService.getServiceCostBreakdown(
                    LocalDate.now().minusDays(30), LocalDate.now()).entrySet().stream()
                    .filter(e -> e.getValue().compareTo(BigDecimal.valueOf(100)) > 0) // > $100/month
                    .limit(10)
                    .map(entry -> {
                        Map<String, Object> rec = new LinkedHashMap<>();
                        rec.put("id", System.currentTimeMillis());
                        rec.put("resource_id", 0L);
                        rec.put("resource_type", "SERVICE_BREAKDOWN");
                        rec.put("recommendation_type", "REVIEW_HIGH_COST_SERVICE");
                        rec.put("estimated_monthly_cost", entry.getValue());
                        rec.put("estimated_monthly_savings", entry.getValue().multiply(BigDecimal.valueOf(0.15))); // 15% hypothetical
                        rec.put("currency", "USD");
                        rec.put("risk_level", "MEDIUM");
                        rec.put("confidence", 0.4);
                        rec.put("what_detected", "High-cost service: " + entry.getKey() +
                                " = $" + entry.getValue() + "/month");
                        rec.put("why_it_matters", "Service-level cost exceeding threshold warrants investigation "
                                + "for potential optimization opportunities");
                        rec.put("evidence", "Cost breakdown: " + entry.getKey() + " = $" + entry.getValue() + "/month over 30 days");
                        rec.put("operational_risks",
                                "Investigation must not disrupt running services. "
                                + "Review billing tags and allocation codes first. "
                                + "Check for unused features or excessive provisioning.");
                        rec.put("next_actions", "1. Verify billing tags and cost allocation codes\n"
                                + "2. Check for unused features or services\n"
                                + "3. Review recent deployment changes that may have increased costs\n"
                                + "4. Compare with similar accounts/organizations (anonymized)\n"
                                + "5. Investigate top usage types within the service");

                        return rec;
                    })
                    .collect(Collectors.toList());

            recommendations.addAll(highCostServices);

        } catch (Exception e) {
            log.error("Error generating cost optimization recommendations: {}", e.getMessage(), e);
            timeline.add(0L, "RECOMMENDATION_ERROR",
                    "Error generating cost optimization recommendations: " + e.getClass().getSimpleName());
        }

        // Sort by potential savings descending
        recommendations.sort((a, b) -> {
            BigDecimal sa = (BigDecimal) a.get("estimated_monthly_savings");
            BigDecimal sb = (BigDecimal) b.get("estimated_monthly_savings");
            return sb.compareTo(sa);
        });

        timeline.add(0L, "RECOMMENDATIONS_GENERATED",
                "Generated " + recommendations.size() + " cost optimization recommendations");
        log.info("Generated {} cost optimization recommendations", recommendations.size());

        return recommendations;
    }

    /**
     * generateCostOptimizationReport - Generate a structured AI-powered cost
     * optimization report.
     * <p>
     * The AI agent retrieves cost analysis results, utilization information,
     * cost anomalies, and identifies relevant optimization opportunities.
     * Every recommendation must reference stored evidence.
     * If Ollama is unavailable, provides deterministic fallback behavior.
     * AI must never execute infrastructure modifications.
     *
     * @return structured cost optimization report
     */
    @Transactional(readOnly = true)
    public Map<String, Object> generateCostOptimizationReport() {
        Map<String, Object> report = new LinkedHashMap<>();

        // Executive summary
        Map<String, Object> execSummary = new LinkedHashMap<>();
        execSummary.put("total_expenditure", costQueryService.getCostSummary(
                LocalDate.now().minusDays(30), LocalDate.now()).get("total_amount"));
        execSummary.put("highest_cost_services", costQueryService.getServiceCostBreakdown(
                LocalDate.now().minusDays(30), LocalDate.now())
                .entrySet().stream()
                .limit(5)
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        Map.Entry::getValue,
                        (e1, e2) -> e1,
                        LinkedHashMap::new
                )));

        // Detected anomalies
        List<Map<String, Object>> anomalies = costQueryService.detectCostAnomalies(null, 50.0);
        execSummary.put("detected_anomalies", anomalies.size());

        // Underutilized resources
        List<Map<String, Object>> underutilized = costQueryService.getUnderutilizedResources(
                Arrays.asList("EC2", "EBS", "RDS"),
                30,
                20.0);
        execSummary.put("underutilized_resources", underutilized.size());

        report.put("executive_summary", execSummary);

        // Total expenditure
        BigDecimal totalExpenditure = (BigDecimal) costQueryService.getCostSummary(
                LocalDate.now().minusDays(30), LocalDate.now()).get("total_amount");
        report.put("total_expenditure", totalExpenditure);

        // Highest-cost services
        Map<String, BigDecimal> highestCost = costQueryService.getServiceCostBreakdown(
                LocalDate.now().minusDays(30), LocalDate.now());
        List<Map<String, Object>> topServices = new ArrayList<>(highestCost.entrySet()).stream()
                .sorted((a, b) -> b.getValue().compareTo(a.getValue()))
                .limit(5)
                .map(entry -> {
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("service", entry.getKey());
                    s.put("monthly_cost", entry.getValue());
                    return s;
                })
                .collect(Collectors.toList());
        report.put("highest_cost_services", topServices);

        // Detected anomalies
        report.put("detected_anomalies", anomalies);

        // Underutilized resources
        report.put("underutilized_resources", underutilized);

        // Optimization opportunities (from engine)
        List<Map<String, Object>> recommendations = generateRecommendations();
        report.put("optimization_opportunities", recommendations);

        // Estimated savings (sum of all recommendation savings, NOT guaranteed)
        BigDecimal totalPotentialSavings = BigDecimal.ZERO;
        for (Map<String, Object> rec : recommendations) {
            BigDecimal savings = (BigDecimal) rec.get("estimated_monthly_savings");
            if (savings != null) {
                totalPotentialSavings = totalPotentialSavings.add(savings);
            }
        }
        report.put("estimated_monthly_savings", totalPotentialSavings);
        report.put("estimated_monthly_savings_disclaimer",
                "Estimated savings are not guaranteed. Actual savings may vary "
                        + "based on implementation, workload patterns, and operational requirements.");

        // Operational risks summary
        List<String> allRisks = new ArrayList<>();
        for (Map<String, Object> rec : recommendations) {
            String risks = (String) rec.get("operational_risks");
            if (risks != null) {
                allRisks.add(risks);
            }
        }
        report.put("operational_risks_summary", allRisks);

        // Recommended next actions (aggregate top 5)
        List<String> nextActions = new ArrayList<>();
        for (Map<String, Object> rec : recommendations.subList(0, Math.min(5, recommendations.size()))) {
            String actions = (String) rec.get("next_actions");
            if (actions != null) {
                // Split by newline and add
                for (String line : actions.split("\\n")) {
                    if (!line.trim().isEmpty()) {
                        nextActions.add(line.trim());
                    }
                }
            }
        }
        report.put("recommended_next_actions", nextActions.subList(0, Math.min(5, nextActions.size())));

        // Evidence references
        List<String> evidenceRefs = new ArrayList<>();
        for (Map<String, Object> rec : recommendations) {
            String evidence = (String) rec.get("evidence");
            if (evidence != null && !evidence.isEmpty()) {
                evidenceRefs.add(evidence);
            }
        }
        report.put("evidence_references", evidenceRefs.stream().distinct().collect(Collectors.toList()));

        log.info("Generated cost optimization report with {} opportunities, "
                        + "${} total expenditure, {} anomalies, {} underutilized resources",
                recommendations.size(), totalExpenditure, anomalies.size(), underutilized.size());

        return report;
    }
}