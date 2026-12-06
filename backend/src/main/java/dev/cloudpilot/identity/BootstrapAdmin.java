package dev.cloudpilot.identity;

import dev.cloudpilot.audit.AuditService;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/** Creates the first ADMIN only when the users table is empty and both env values are set. */
@Component
class BootstrapAdmin implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BootstrapAdmin.class);

    private final SecurityProperties props;
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final AuditService audit;

    BootstrapAdmin(SecurityProperties props, UserRepository users, PasswordEncoder encoder, AuditService audit) {
        this.props = props;
        this.users = users;
        this.encoder = encoder;
        this.audit = audit;
    }

    @Override
    public void run(ApplicationArguments args) {
        String email = props.bootstrapAdminEmail();
        String password = props.bootstrapAdminPassword();
        if (email == null || email.isBlank() || password == null || password.isBlank() || users.count() > 0) {
            return;
        }
        if (password.length() < 12) {
            throw new IllegalStateException("BOOTSTRAP_ADMIN_PASSWORD must be at least 12 characters");
        }
        users.create(email, encoder.encode(password), List.of("ADMIN"));
        audit.record("system", "BOOTSTRAP_ADMIN_CREATED", "user", email.toLowerCase(), Map.of());
        log.info("Bootstrap admin created. Remove BOOTSTRAP_ADMIN_* from your environment now.");
    }
}
