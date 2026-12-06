package dev.cloudpilot.identity;

import java.util.List;
import java.util.UUID;

public record UserAccount(UUID id, String email, String passwordHash, boolean enabled, List<String> roles) {}
