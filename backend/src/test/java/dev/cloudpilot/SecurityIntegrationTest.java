package dev.cloudpilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.nimbusds.jose.proc.SecurityContext;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Needs Docker. Covers auth, RBAC, privilege escalation, token forgery, lockout and audit tampering. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class SecurityIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("pgvector/pgvector:pg16");

    static final String PW = "correct-horse-battery";

    @Autowired MockMvc mvc;
    @Autowired dev.cloudpilot.identity.UserRepository users;
    @Autowired PasswordEncoder encoder;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtEncoder jwtEncoder;
    final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void seed() {
        seedUser("viewer@example.com", "VIEWER");
        seedUser("admin@example.com", "ADMIN");
        seedUser("lock@example.com", "VIEWER");
    }

    private void seedUser(String email, String role) {
        if (users.findByEmail(email).isEmpty()) {
            users.create(email, encoder.encode(PW), List.of(role));
        }
    }

    private String login(String email, String password) throws Exception {
        String body = json.writeValueAsString(Map.of("email", email, "password", password));
        String res = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(res).get("accessToken").asText();
    }

    private int loginStatus(String email, String password) throws Exception {
        String body = json.writeValueAsString(Map.of("email", email, "password", password));
        return mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn().getResponse().getStatus();
    }

    private long auditCount(String action) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE action = ?", Long.class, action);
        return n == null ? 0 : n;
    }

    @Test
    void protectedEndpointWithoutTokenIs401() throws Exception {
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized());
    }

    @Test
    void validLoginAllowsMeEndpoint() throws Exception {
        String token = login("viewer@example.com", PW);
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
    }

    @Test
    void wrongPasswordIs401AndIsAudited() throws Exception {
        long before = auditCount("LOGIN_FAILURE");
        assertThat(loginStatus("viewer@example.com", "wrong-password-123")).isEqualTo(401);
        assertThat(auditCount("LOGIN_FAILURE")).isEqualTo(before + 1);
    }

    @Test
    void unknownUserGetsSame401() throws Exception {
        assertThat(loginStatus("nobody@example.com", "whatever-password")).isEqualTo(401);
    }

    @Test
    void viewerCannotCreateUsers_privilegeEscalationBlocked() throws Exception {
        String token = login("viewer@example.com", PW);
        String body = json.writeValueAsString(Map.of("email", "evil@example.com", "password", PW, "roles", List.of("ADMIN")));
        mvc.perform(post("/api/admin/users").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
    }

    @Test
    void viewerCannotReadAuditLog() throws Exception {
        String token = login("viewer@example.com", PW);
        mvc.perform(get("/api/audit").header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
    }

    @Test
    void adminCanCreateUser_andWeakPasswordIsRejected() throws Exception {
        String token = login("admin@example.com", PW);
        String email = "new-" + UUID.randomUUID() + "@example.com";
        String ok = json.writeValueAsString(Map.of("email", email, "password", PW, "roles", List.of("ENGINEER")));
        mvc.perform(post("/api/admin/users").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(ok)).andExpect(status().isCreated());

        String weak = json.writeValueAsString(Map.of("email", "weak-" + UUID.randomUUID() + "@example.com",
                "password", "short", "roles", List.of("VIEWER")));
        mvc.perform(post("/api/admin/users").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(weak)).andExpect(status().isBadRequest());

        String badRole = json.writeValueAsString(Map.of("email", "role-" + UUID.randomUUID() + "@example.com",
                "password", PW, "roles", List.of("SUPERUSER")));
        mvc.perform(post("/api/admin/users").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(badRole)).andExpect(status().isBadRequest());
    }

    @Test
    void tokenSignedWithWrongKeyIsRejected() throws Exception {
        JwtEncoder other = new NimbusJwtEncoder(new ImmutableSecret<SecurityContext>(
                new SecretKeySpec("another-secret-another-secret-12345".getBytes(StandardCharsets.UTF_8), "HmacSHA256")));
        String forged = encode(other, Instant.now().minusSeconds(10), Instant.now().plusSeconds(600));
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + forged)).andExpect(status().isUnauthorized());
    }

    @Test
    void expiredTokenIsRejected() throws Exception {
        String expired = encode(jwtEncoder, Instant.now().minusSeconds(7200), Instant.now().minusSeconds(3600));
        mvc.perform(get("/api/me").header("Authorization", "Bearer " + expired)).andExpect(status().isUnauthorized());
    }

    private String encode(JwtEncoder enc, Instant iat, Instant exp) {
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("cloudpilot").subject("admin@example.com")
                .issuedAt(iat).expiresAt(exp).claim("roles", List.of("ADMIN")).build();
        return enc.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    @Test
    void repeatedFailuresLockTheAccount() throws Exception {
        for (int i = 0; i < 5; i++) {
            assertThat(loginStatus("lock@example.com", "wrong-password-123")).isEqualTo(401);
        }
        assertThat(loginStatus("lock@example.com", PW)).isEqualTo(429);
    }

    @Test
    void auditChainVerifies_andTamperingIsDetected() throws Exception {
        String token = login("admin@example.com", PW); // guarantees at least one audit row
        mvc.perform(get("/api/audit/verify").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        assertThat(json.readTree(mvc.perform(get("/api/audit/verify").header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getContentAsString()).get("valid").asBoolean()).isTrue();

        // Simulate an attacker with DB superuser rights who disables the trigger and edits a row.
        String originalActor = jdbc.queryForObject(
                "SELECT actor FROM audit_events WHERE id = (SELECT min(id) FROM audit_events)", String.class);
        jdbc.execute("ALTER TABLE audit_events DISABLE TRIGGER audit_events_no_update_delete");
        try {
            jdbc.update("UPDATE audit_events SET actor = 'tampered' WHERE id = (SELECT min(id) FROM audit_events)");
            boolean valid = json.readTree(mvc.perform(get("/api/audit/verify").header("Authorization", "Bearer " + token))
                    .andReturn().getResponse().getContentAsString()).get("valid").asBoolean();
            assertThat(valid).isFalse();
        } finally {
            jdbc.update("UPDATE audit_events SET actor = ? WHERE id = (SELECT min(id) FROM audit_events)", originalActor);
            jdbc.execute("ALTER TABLE audit_events ENABLE TRIGGER audit_events_no_update_delete");
        }
    }
}
