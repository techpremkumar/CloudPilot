package dev.cloudpilot.identity;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** The app refuses to start if the JWT secret is missing or shorter than 32 characters. */
@Validated
@ConfigurationProperties(prefix = "cloudpilot.security")
public record SecurityProperties(
        @NotBlank @Size(min = 32) String jwtSecret,
        @NotNull Duration accessTokenTtl,
        @Min(1) int maxFailedLogins,
        @NotNull Duration lockoutWindow,
        String bootstrapAdminEmail,
        String bootstrapAdminPassword) {}
