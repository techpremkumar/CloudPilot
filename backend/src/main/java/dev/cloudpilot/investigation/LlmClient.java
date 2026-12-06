package dev.cloudpilot.investigation;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Talks to a local Ollama server. Never throws: callers fall back to a template when unavailable. */
@Component
class LlmClient {

    private static final Logger log = LoggerFactory.getLogger(LlmClient.class);

    private final RestClient client;
    private final boolean enabled;
    private final String model;

    LlmClient(@Value("${cloudpilot.llm.base-url:http://localhost:11434}") String baseUrl,
              @Value("${cloudpilot.llm.model:llama3.1:8b}") String model,
              @Value("${cloudpilot.llm.timeout-seconds:90}") int timeoutSeconds,
              @Value("${cloudpilot.llm.enabled:true}") boolean enabled) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(3000);
        f.setReadTimeout(timeoutSeconds * 1000);
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(f).build();
        this.model = model;
        this.enabled = enabled;
    }

    String model() {
        return model;
    }

    Optional<String> generate(String prompt) {
        if (!enabled) {
            return Optional.empty();
        }
        try {
            JsonNode n = client.post().uri("/api/generate").contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("model", model, "prompt", prompt, "stream", false))
                    .retrieve().body(JsonNode.class);
            String text = n == null ? null : n.path("response").asText(null);
            return text == null || text.isBlank() ? Optional.empty() : Optional.of(text.trim());
        } catch (Exception e) {
            log.warn("LLM unavailable, using template narrative: {}", e.getMessage());
            return Optional.empty();
        }
    }
}
