package dev.cloudpilot.investigation;

import java.util.List;
import java.util.Set;

public final class Hypotheses {
    private Hypotheses() {}

    public record Hypothesis(int rank, String summary, double confidence, List<Long> evidenceIds,
                             String actionType, String targetId) {}

    /**
     * Evidence gate: a hypothesis survives only if it cites at least one evidence id and every cited id exists
     * for this incident. A conclusion without verifiable evidence is never reported.
     */
    public static List<Hypothesis> validate(List<Hypothesis> candidates, Set<Long> knownEvidenceIds) {
        return candidates.stream()
                .filter(h -> h.evidenceIds() != null && !h.evidenceIds().isEmpty()
                        && knownEvidenceIds.containsAll(h.evidenceIds()))
                .toList();
    }
}
