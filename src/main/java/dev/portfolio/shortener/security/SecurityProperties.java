package dev.portfolio.shortener.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * @param jwtSecret HMAC key for signing tokens, at least 32 bytes; empty means "generate one at startup"
 * @param tokenTtl  how long a login lasts
 */
@ConfigurationProperties(prefix = "app.security")
public record SecurityProperties(String jwtSecret, Duration tokenTtl) {
}
