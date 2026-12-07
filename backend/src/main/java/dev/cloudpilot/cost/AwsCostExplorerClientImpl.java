package dev.cloudpilot.cost;

import org.springframework.stereotype.Component;
import dev.cloudpilot.cloudprovider.CloudProvider;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * No-op implementation of AwsCostExplorerClient for local provider mode.
 * Returns empty/null default values without making actual AWS API calls.
 * Used when CLOUDPILOT_PROVIDER=local to avoid AWS dependency.
 */
@Component
class AwsCostExplorerClientImpl implements AwsCostExplorerClient {

    @Override
    public List<CostRecord> getDailyCosts(LocalDate startDate, LocalDate endDate, String filter) {
        return Collections.emptyList();
    }

    @Override
    public Map<String, BigDecimal> getMonthlyServiceBreakdown(LocalDate month, String filter) {
        return Collections.emptyMap();
    }

    @Override
    public Map<String, BigDecimal> getMonthlyRegionBreakdown(LocalDate month, String filter) {
        return Collections.emptyMap();
    }

    @Override
    public Map<String, BigDecimal> getUsageTypeBreakdown(LocalDate startDate, LocalDate endDate, String filter) {
        return Collections.emptyMap();
    }

    @Override
    public AnomalyResult detectCostAnomalies(String serviceName, String anomalyDetectorId) {
        return new AnomalyResult();
    }

    @Override
    public List<UtilizationPoint> getResourceUtilization(long resourceId, String metricName, LocalDate startDate, LocalDate endDate) {
        return Collections.emptyList();
    }

    @Override
    public boolean isBillingDataAvailable(LocalDate month) {
        return false;
    }
}