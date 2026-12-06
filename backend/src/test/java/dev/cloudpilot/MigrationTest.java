package dev.cloudpilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Needs Docker running. Uses a real PostgreSQL, not an in-memory substitute. */
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class MigrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("pgvector/pgvector:pg16");

    @Autowired JdbcTemplate jdbc;

    @Test
    void baselineMigrationCreatesSeedRoles() {
        Integer roles = jdbc.queryForObject("SELECT count(*) FROM roles", Integer.class);
        assertThat(roles).isEqualTo(5);
    }

    @Test
    void auditEventsCannotBeUpdatedOrDeleted() {
        jdbc.update("""
            INSERT INTO audit_events (actor, action, hash)
            VALUES ('test', 'TEST_ACTION', repeat('a', 64))
            """);

        assertThatThrownBy(() -> jdbc.update("UPDATE audit_events SET actor = 'x'"))
            .isInstanceOf(DataAccessException.class)
            .hasMessageContaining("append-only");

        assertThatThrownBy(() -> jdbc.update("DELETE FROM audit_events"))
            .isInstanceOf(DataAccessException.class)
            .hasMessageContaining("append-only");
    }
}
