package dev.cloudpilot.mcp;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Identity extracted from the bearer token that authenticated the MCP request. MCP uses the same JWT and RBAC
 * model as the REST API: the servlet filter chain authenticates the request before any tool executes.
 */
final class McpCaller {

    private McpCaller() {
    }

    static String actor() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            throw new McpToolException("Authentication required: send a CloudPilot bearer token");
        }
        if (auth.getPrincipal() instanceof Jwt jwt) {
            return jwt.getSubject();
        }
        return auth.getName();
    }

    static Set<String> roles() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            return Set.of();
        }
        Set<String> roles = new LinkedHashSet<>();
        for (GrantedAuthority authority : auth.getAuthorities()) {
            roles.add(authority.getAuthority().replaceFirst("^ROLE_", ""));
        }
        return roles;
    }

    static boolean hasAnyRole(String... required) {
        Set<String> roles = roles();
        return Arrays.stream(required).anyMatch(roles::contains);
    }

    static void requireAnyRole(String... required) {
        if (!hasAnyRole(required)) {
            actor(); // fails with "authentication required" when there is no caller at all
            throw new McpToolException("Permission denied: this tool requires one of the roles "
                    + String.join(", ", required) + " (caller has " + roles() + ")");
        }
    }
}
