package dev.portfolio.shortener.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param capacity        bucket size (max burst)
 * @param refillPerSecond tokens added per second (sustained rate)
 */
@ConfigurationProperties(prefix = "app.rate-limit")
public record RateLimitProperties(boolean enabled, int capacity, double refillPerSecond) {
}
