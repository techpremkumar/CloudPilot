package dev.cloudpilot.cloudprovider;

import java.time.Instant;
import java.util.List;

/** READ-ONLY view of infrastructure. Agents and monitoring may only use this interface. */
public interface CloudProvider {

    String name();

    List<ResourceInfo> listResources();

    /** Latest datapoints in [from, to]. Local provider returns the current sample. */
    List<MetricPoint> metrics(String externalId, String metric, Instant from, Instant to);

    /** Extra live evidence (for example top processes). Empty when the provider has none. */
    default List<EvidenceItem> diagnostics(String externalId) {
        return List.of();
    }

    record ResourceInfo(String externalId, String name, String type, String state) {}

    record MetricPoint(Instant ts, double value) {}

    record EvidenceItem(String source, String description, String payload) {}
}
