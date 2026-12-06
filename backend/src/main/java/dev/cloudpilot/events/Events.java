package dev.cloudpilot.events;

/** In-process domain events. Keeps modules decoupled (no module cycles). */
public final class Events {
    private Events() {}

    public record AnomalyDetected(long resourceId, String externalId, String type, double peak, int samples) {}

    public record MetricsNormal(long resourceId, String externalId) {}

    public record IncidentOpened(long incidentId, long resourceId, String externalId, String type) {}

    /** actionType and targetId are null when the investigation found no actionable remedy. */
    public record InvestigationCompleted(long incidentId, int revision, String actionType, String targetId,
                                         String rationale) {}
}
