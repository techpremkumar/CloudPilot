package dev.cloudpilot.identity;

import dev.cloudpilot.web.BadRequestException;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class UserRepository {

    private final JdbcTemplate jdbc;

    public UserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UserAccount> findByEmail(String email) {
        String normalized = email.toLowerCase(Locale.ROOT);
        List<UserAccount> found = jdbc.query(
                "SELECT id, email, password_hash, enabled FROM users WHERE email = ?",
                (rs, i) -> new UserAccount(
                        rs.getObject("id", UUID.class),
                        rs.getString("email"),
                        rs.getString("password_hash"),
                        rs.getBoolean("enabled"),
                        List.of()),
                normalized);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        UserAccount u = found.get(0);
        List<String> roles = jdbc.queryForList(
                "SELECT r.name FROM roles r JOIN user_roles ur ON ur.role_id = r.id WHERE ur.user_id = ?",
                String.class,
                u.id());
        return Optional.of(new UserAccount(u.id(), u.email(), u.passwordHash(), u.enabled(), roles));
    }

    public long count() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM users", Long.class);
        return n == null ? 0 : n;
    }

    @Transactional
    public UUID create(String email, String passwordHash, Collection<String> roles) {
        UUID id = jdbc.queryForObject(
                "INSERT INTO users (email, password_hash) VALUES (?, ?) RETURNING id",
                UUID.class,
                email.toLowerCase(Locale.ROOT),
                passwordHash);
        for (String role : roles) {
            int rows = jdbc.update(
                    "INSERT INTO user_roles (user_id, role_id) SELECT ?, id FROM roles WHERE name = ?", id, role);
            if (rows != 1) {
                throw new BadRequestException("Unknown role"); // rolls back the whole transaction
            }
        }
        return id;
    }
}
