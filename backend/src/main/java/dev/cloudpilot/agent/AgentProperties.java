package dev.cloudpilot.agent;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Tunables for the Phase 6 agent engine. All values are deliberately bounded in the compact constructor. */
@ConfigurationProperties(prefix = "cloudpilot.agents")
public record AgentProperties(
        boolean llmEnabled,
        String model,
        int maxToolCalls,
        int timeoutSeconds,
        int maxRetries,
        int historyLimit,
        boolean ragEnabled,
        int ragTopK) {

    public AgentProperties {
        model = model == null || model.isBlank() ? "llama3.2:3b" : model;
        maxToolCalls = Math.max(1, Math.min(maxToolCalls, 32));
        timeoutSeconds = Math.max(5, Math.min(timeoutSeconds, 600));
        maxRetries = Math.max(0, Math.min(maxRetries, 5));
        historyLimit = Math.max(1, Math.min(historyLimit, 500));
        ragTopK = Math.max(1, Math.min(ragTopK, 20));
    }
}
