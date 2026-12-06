package dev.cloudpilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.cloudpilot.identity.UserRepository;
import dev.cloudpilot.web.Hashing;
import java.nio.charset.StandardCharsets;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Exercises the real MCP endpoint over stateless Streamable HTTP: initialize, discovery, tool calls, resources,
 * prompts, RBAC denial, and an approval decision made through the MCP surface.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class McpServerIntegrationTest {

    static final String PW = "correct-horse-battery";
    static final String PROTOCOL = "2025-06-18";

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("pgvector/pgvector:pg16");

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcTemplate jdbc;
    final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void seedUsers() {
        seedUser("viewer@example.com", "VIEWER");
        seedUser("engineer@example.com", "ENGINEER");
        seedUser("approver@example.com", "APPROVER");
        seedUser("auditor@example.com", "AUDITOR");
        seedUser("admin@example.com", "ADMIN");
    }

    private void seedUser(String email, String role) {
        if (users.findByEmail(email).isEmpty()) {
            users.create(email, encoder.encode(PW), List.of(role));
        }
    }

    @Test
    void unauthenticatedInitializeIsRejected() throws Exception {
        MvcResult result = mvc.perform(rpcRequest(null, "initialize", Map.of(
                        "protocolVersion", PROTOCOL,
                        "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "test-client", "version", "1.0"))))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void initializeReturnsCloudPilotServerInfo() throws Exception {
        JsonNode r = rpc(token("viewer@example.com"), "initialize", Map.of(
                "protocolVersion", PROTOCOL,
                "capabilities", Map.of(),
                "clientInfo", Map.of("name", "test-client", "version", "1.0")));
        assertThat(r.path("result").path("serverInfo").path("name").asText()).isEqualTo("cloudpilot");
        assertThat(r.path("result").path("protocolVersion").asText()).isNotBlank();
    }

    @Test
    void toolsListExposesMonitoringInvestigationRecoveryAndAudit() throws Exception {
        JsonNode r = rpc(token("viewer@example.com"), "tools/list", Map.of());
        List<String> names = names(r.path("result").path("tools"), "name");
        assertThat(names).contains(
                "get_platform_overview",
                "list_resources",
                "get_metrics",
                "list_incidents",
                "get_incident",
                "investigate_incident",
                "list_recovery_plans",
                "get_recovery_plan",
                "approve_recovery_plan",
                "reject_recovery_plan",
                "get_audit_log",
                "verify_audit_chain");
    }

    @Test
    void viewerCanCallReadOnlyTool() throws Exception {
        JsonNode r = tool(token("viewer@example.com"), "list_resources", Map.of());
        assertThat(isError(r)).isFalse();
        assertThat(toolText(r)).startsWith("[");
    }

    @Test
    void engineerCannotVerifyAuditChainAndAuditorCan() throws Exception {
        assertThat(isError(tool(token("engineer@example.com"), "verify_audit_chain", Map.of()))).isTrue();

        JsonNode allowed = tool(token("auditor@example.com"), "verify_audit_chain", Map.of());
        assertThat(isError(allowed)).isFalse();
        assertThat(toolText(allowed)).contains("\"valid\":true");
    }

    @Test
    void approverCanRejectPlanButEngineerCannot() throws Exception {
        long plan = seedPlan();
        String engineer = token("engineer@example.com");

        JsonNode denied = tool(engineer, "reject_recovery_plan", Map.of("planId", plan, "confirmed", true));
        assertThat(isError(denied)).isTrue();
        assertThat(planStatus(plan)).isEqualTo("AWAITING_APPROVAL");

        JsonNode accepted = tool(token("approver@example.com"), "reject_recovery_plan",
                Map.of("planId", plan, "confirmed", true));
        assertThat(isError(accepted)).isFalse();
        assertThat(planStatus(plan)).isEqualTo("REJECTED");
    }

    @Test
    void approvalRequiresExplicitHumanConfirmation() throws Exception {
        long plan = seedPlan();
        JsonNode r = tool(token("approver@example.com"), "reject_recovery_plan", Map.of("planId", plan));
        assertThat(isError(r)).isTrue();
        assertThat(planStatus(plan)).isEqualTo("AWAITING_APPROVAL");
    }

    @Test
    void resourcesExposeRunbooksAndIncidentDetail() throws Exception {
        String viewer = token("viewer@example.com");

        JsonNode list = rpc(viewer, "resources/list", Map.of());
        List<String> uris = names(list.path("result").path("resources"), "uri");
        assertThat(uris).contains("cloudpilot://runbooks/incident-response", "cloudpilot://policies/recovery");

        JsonNode read = rpc(viewer, "resources/read", Map.of("uri", "cloudpilot://runbooks/incident-response"));
        assertThat(read.path("result").path("contents").get(0).path("text").asText()).contains("incident response");

        long incident = seedIncident();
        JsonNode detail = rpc(viewer, "resources/read", Map.of("uri", "cloudpilot://incidents/" + incident));
        assertThat(detail.path("result").path("contents").get(0).path("text").asText())
                .contains("\"incident\"");
    }

    @Test
    void promptsAreDiscoverableAndNeverGrantApproval() throws Exception {
        String viewer = token("viewer@example.com");
        JsonNode list = rpc(viewer, "prompts/list", Map.of());
        assertThat(names(list.path("result").path("prompts"), "name"))
                .contains("triage_incident", "recovery_review", "post_incident_review");

        JsonNode prompt = rpc(viewer, "prompts/get", Map.of(
                "name", "triage_incident", "arguments", Map.of("incidentId", "7")));
        String text = prompt.path("result").path("messages").get(0).path("content").path("text").asText();
        assertThat(text).contains("get_incident", "Do not call approve_recovery_plan");
    }

    private long seedIncident() {
        long resource = jdbc.queryForObject(
                "INSERT INTO cloud_resources (provider, external_id, name, type, state)"
                        + " VALUES ('local', ?, 'mcp-test', 'HOST', 'running') RETURNING id",
                Long.class, "mcp-" + UUID.randomUUID());
        return jdbc.queryForObject(
                "INSERT INTO incidents (resource_id, type, severity, status, title)"
                        + " VALUES (?, 'HIGH_CPU', 'HIGH', 'OPEN', 'MCP integration incident') RETURNING id",
                Long.class, resource);
    }

    private long seedPlan() {
        long incident = seedIncident();
        String action = "REBOOT_INSTANCE";
        String target = "mcp-target";
        return jdbc.queryForObject(
                "INSERT INTO recovery_plans (incident_id, action_type, target_id, risk, status, plan_hash,"
                        + " requested_by, rationale, expires_at, idempotency_key)"
                        + " VALUES (?, ?, ?, 'MEDIUM', 'AWAITING_APPROVAL', ?, 'cloudpilot-agent',"
                        + " 'integration test', now() + interval '30 minutes', ?) RETURNING id",
                Long.class, incident, action, target, Hashing.sha256(action + "|" + target),
                "mcp-test-" + UUID.randomUUID());
    }

    private String planStatus(long plan) {
        return jdbc.queryForObject("SELECT status FROM recovery_plans WHERE id = ?", String.class, plan);
    }

    private String token(String email) throws Exception {
        String body = json.writeValueAsString(Map.of("email", email, "password", PW));
        MvcResult r = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        return json.readTree(r.getResponse().getContentAsString()).get("accessToken").asText();
    }

    private JsonNode tool(String token, String name, Map<String, Object> arguments) throws Exception {
        return rpc(token, "tools/call", Map.of("name", name, "arguments", arguments));
    }

    private JsonNode rpc(String token, String method, Object params) throws Exception {
        MvcResult result = mvc.perform(rpcRequest(token, method, params)).andReturn();
        assertThat(result.getResponse().getStatus())
                .as("HTTP status for %s", method)
                .isEqualTo(200);
        String contentType = result.getResponse().getContentType();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        if (contentType != null && contentType.contains("text/event-stream")) {
            String data = null;
            for (String line : body.split("\n")) {
                if (line.startsWith("data:")) {
                    data = line.substring(5).trim();
                }
            }
            assertThat(data).as("SSE payload for %s", method).isNotNull();
            return json.readTree(data);
        }
        return json.readTree(body);
    }

    private MockHttpServletRequestBuilder rpcRequest(String token, String method, Object params) throws Exception {
        String body = json.writeValueAsString(Map.of(
                "jsonrpc", "2.0", "id", 1, "method", method,
                "params", params == null ? Map.of() : params));
        MockHttpServletRequestBuilder request = post("/mcp")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .header("MCP-Protocol-Version", PROTOCOL)
                .content(body);
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return request;
    }

    private List<String> names(JsonNode array, String field) {
        List<String> out = new java.util.ArrayList<>();
        array.forEach(node -> out.add(node.path(field).asText()));
        return out;
    }

    private boolean isError(JsonNode rpc) {
        return rpc.path("result").path("isError").asBoolean(false) || rpc.has("error");
    }

    private String toolText(JsonNode rpc) {
        return rpc.path("result").path("content").get(0).path("text").asText();
    }
}
