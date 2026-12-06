package dev.cloudpilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.cloudpilot.cloudprovider.OperationsProvider;
import dev.cloudpilot.identity.UserRepository;
import dev.cloudpilot.web.Hashing;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Phase 6 acceptance: multi-agent triage with structured output, evidence validation, retrieval fallback and the
 * human-only approval bridge. LLM and embeddings are disabled in tests so the deterministic path is exercised.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class AgentIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("pgvector/pgvector:pg16");

    static final String PW = "correct-horse-battery";

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    @MockitoBean OperationsProvider operations;

    record Seeded(long resourceId, long incidentId, long evidenceId) {}

    @BeforeEach
    void seedUsers() {
        seedUser("viewer@example.com", "VIEWER");
        seedUser("engineer@example.com", "ENGINEER");
        seedUser("approver@example.com", "APPROVER");
        seedUser("admin@example.com", "ADMIN");
    }

    @Test
    void engineerGetsGroundedStructuredTriageWithoutAnAutomaticPlan() throws Exception {
        Seeded s = seedIncident();
        Long plansBefore = jdbc.queryForObject("SELECT count(*) FROM recovery_plans", Long.class);

        String body = mvc.perform(post("/api/agents/incidents/" + s.incidentId() + "/triage")
                        .header("Authorization", "Bearer " + login("engineer@example.com")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.report.source").value("deterministic"))
                .andExpect(jsonPath("$.report.requiresHumanApproval").value(true))
                .andExpect(jsonPath("$.report.recommendedAction").value("STOP_PROCESS"))
                .andExpect(jsonPath("$.report.targetId").value("4242"))
                .andExpect(jsonPath("$.report.evidenceIds[0]").value((int) s.evidenceId()))
                .andExpect(jsonPath("$.report.hypotheses[0].evidenceIds[0]").value((int) s.evidenceId()))
                .andReturn().getResponse().getContentAsString();

        JsonNode report = json.readTree(body);
        assertThat(report.path("runId").asLong()).isPositive();
        assertThat(report.path("report").path("citations").isEmpty()).isFalse();

        Long plansAfter = jdbc.queryForObject("SELECT count(*) FROM recovery_plans", Long.class);
        assertThat(plansAfter).isEqualTo(plansBefore);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_runs WHERE incident_id = ?",
                Long.class, s.incidentId())).isEqualTo(1);
    }

    @Test
    void viewerCannotRunTriage() throws Exception {
        Seeded s = seedIncident();
        mvc.perform(post("/api/agents/incidents/" + s.incidentId() + "/triage")
                        .header("Authorization", "Bearer " + login("viewer@example.com")))
                .andExpect(status().isForbidden());
    }

    @Test
    void unknownIncidentIs404() throws Exception {
        mvc.perform(post("/api/agents/incidents/999999/triage")
                        .header("Authorization", "Bearer " + login("engineer@example.com")))
                .andExpect(status().isNotFound());
    }

    @Test
    void chatWorksWithoutTheLocalModel() throws Exception {
        Seeded s = seedIncident();
        String body = json.writeValueAsString(Map.of("message", "Summarise this incident", "incidentId", s.incidentId()));
        mvc.perform(post("/api/agents/chat")
                        .header("Authorization", "Bearer " + login("viewer@example.com"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("deterministic"))
                .andExpect(jsonPath("$.reply").isNotEmpty())
                .andExpect(jsonPath("$.toolCalls").value(0));
    }

    @Test
    void blankChatMessageIsRejected() throws Exception {
        String body = json.writeValueAsString(Map.of("message", "   "));
        mvc.perform(post("/api/agents/chat")
                        .header("Authorization", "Bearer " + login("viewer@example.com"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
    }

    @Test
    void proposalBecomesAPlanThatNeedsADifferentHuman() throws Exception {
        when(operations.validate(anyString(), anyString())).thenReturn(null);
        Seeded s = seedIncident();
        String engineer = login("engineer@example.com");

        String triage = mvc.perform(post("/api/agents/incidents/" + s.incidentId() + "/triage")
                        .header("Authorization", "Bearer " + engineer))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long runId = json.readTree(triage).path("runId").asLong();

        mvc.perform(post("/api/agents/runs/" + runId + "/request-approval")
                        .header("Authorization", "Bearer " + engineer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("AWAITING_APPROVAL"));

        Map<String, Object> plan = jdbc.queryForMap(
                "SELECT action_type, target_id, status, requested_by FROM recovery_plans WHERE incident_id = ?",
                s.incidentId());
        assertThat(plan.get("action_type")).isEqualTo("STOP_PROCESS");
        assertThat(plan.get("target_id")).isEqualTo("4242");
        assertThat(plan.get("status")).isEqualTo("AWAITING_APPROVAL");
        assertThat(plan.get("requested_by")).isEqualTo("engineer@example.com");

        // The requesting engineer cannot approve their own proposal (and has no approver role either).
        long planId = jdbc.queryForObject("SELECT id FROM recovery_plans WHERE incident_id = ?",
                Long.class, s.incidentId());
        mvc.perform(post("/api/recovery-plans/" + planId + "/approve")
                        .header("Authorization", "Bearer " + engineer))
                .andExpect(status().isForbidden());

        // Rejection is the safe decision and does not execute anything.
        mvc.perform(post("/api/recovery-plans/" + planId + "/reject")
                        .header("Authorization", "Bearer " + login("approver@example.com")))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status FROM recovery_plans WHERE id = ?", String.class, planId))
                .isEqualTo("REJECTED");
    }

    @Test
    void viewerCannotRequestApproval() throws Exception {
        Seeded s = seedIncident();
        String engineer = login("engineer@example.com");
        String triage = mvc.perform(post("/api/agents/incidents/" + s.incidentId() + "/triage")
                        .header("Authorization", "Bearer " + engineer))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long runId = json.readTree(triage).path("runId").asLong();

        mvc.perform(post("/api/agents/runs/" + runId + "/request-approval")
                        .header("Authorization", "Bearer " + login("viewer@example.com")))
                .andExpect(status().isForbidden());
    }

    @Test
    void knowledgeSearchFallsBackToKeywords() throws Exception {
        mvc.perform(get("/api/agents/knowledge/search")
                        .param("q", "separation of duties approval")
                        .header("Authorization", "Bearer " + login("viewer@example.com")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].uri").value("cloudpilot://knowledge/recovery-policy"))
                .andExpect(jsonPath("$[0].vector").value(false))
                .andExpect(jsonPath("$[0].text").isNotEmpty());
    }

    @Test
    void runsAreListed() throws Exception {
        Seeded s = seedIncident();
        String engineer = login("engineer@example.com");
        mvc.perform(post("/api/agents/incidents/" + s.incidentId() + "/triage")
                        .header("Authorization", "Bearer " + engineer))
                .andExpect(status().isOk());

        mvc.perform(get("/api/agents/runs").param("limit", "10")
                        .header("Authorization", "Bearer " + engineer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].agent").value("INCIDENT_TRIAGE"))
                .andExpect(jsonPath("$[0].incidentId").value((int) s.incidentId()));
    }

    private void seedUser(String email, String role) {
        if (users.findByEmail(email).isEmpty()) {
            users.create(email, encoder.encode(PW), List.of(role));
        }
    }

    private String login(String email) throws Exception {
        String body = json.writeValueAsString(Map.of("email", email, "password", PW));
        String response = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(response).get("accessToken").asText();
    }

    private Seeded seedIncident() throws Exception {
        String external = "agent-test-" + UUID.randomUUID();
        long resourceId = jdbc.queryForObject(
                "INSERT INTO cloud_resources (provider, external_id, name, type, state)"
                        + " VALUES ('local', ?, 'agent test host', 'host', 'running') RETURNING id",
                Long.class, external);
        long incidentId = jdbc.queryForObject(
                "INSERT INTO incidents (resource_id, type, severity, status, title)"
                        + " VALUES (?, 'CPU_HIGH', 'HIGH', 'OPEN', ?) RETURNING id",
                Long.class, resourceId, "High CPU on " + external);
        for (int i = 1; i <= 3; i++) {
            jdbc.update("INSERT INTO infrastructure_metrics (resource_id, metric, ts, value)"
                            + " VALUES (?, 'CPU_UTILIZATION', now() - (? * interval '5 minutes'), ?)",
                    resourceId, i, 90 + i);
        }
        String payload = "pid=4242 name=stress-ng cpu_cores=1.4";
        long evidenceId = jdbc.queryForObject(
                "INSERT INTO evidence (incident_id, source, description, payload, sha256)"
                        + " VALUES (?, 'process-sample', 'top process sample', ?, ?) RETURNING id",
                Long.class, incidentId, payload, Hashing.sha256(payload));
        jdbc.update("INSERT INTO incident_events (incident_id, kind, message) VALUES (?, 'DETECTED', ?)",
                incidentId, "CPU above threshold for 3 samples");
        jdbc.update("INSERT INTO incident_events (incident_id, kind, message) VALUES (?, 'EVIDENCE_COLLECTED', ?)",
                incidentId, "Collected process sample");

        Map<String, Object> hypothesis = new LinkedHashMap<>();
        hypothesis.put("rank", 1);
        hypothesis.put("summary", "Process 'stress-ng' (pid 4242) is using most of the sampled CPU.");
        hypothesis.put("confidence", 0.82);
        hypothesis.put("evidenceIds", List.of(evidenceId));
        hypothesis.put("actionType", "STOP_PROCESS");
        hypothesis.put("targetId", "4242");
        jdbc.update("INSERT INTO investigation_reports (incident_id, revision, hypotheses, narrative, narrative_source)"
                        + " VALUES (?, 1, ?, ?, 'template')",
                incidentId, json.writeValueAsString(List.of(hypothesis)), "Template narrative");
        return new Seeded(resourceId, incidentId, evidenceId);
    }
}
