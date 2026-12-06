package dev.cloudpilot.investigation;

import static org.assertj.core.api.Assertions.assertThat;

import dev.cloudpilot.investigation.Hypotheses.Hypothesis;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class HypothesesTest {

    @Test
    void dropsHypothesesWithoutEvidenceOrWithUnknownEvidence() {
        Hypothesis good = new Hypothesis(1, "ok", 0.8, List.of(1L, 2L), null, null);
        Hypothesis noEvidence = new Hypothesis(2, "none", 0.9, List.of(), null, null);
        Hypothesis fabricated = new Hypothesis(3, "made up", 0.9, List.of(1L, 99L), null, null);

        List<Hypothesis> kept = Hypotheses.validate(List.of(good, noEvidence, fabricated), Set.of(1L, 2L));

        assertThat(kept).containsExactly(good);
    }
}
