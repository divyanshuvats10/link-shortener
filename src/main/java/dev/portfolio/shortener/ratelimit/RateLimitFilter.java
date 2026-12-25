package dev.portfolio.shortener.ratelimit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Limits /api/** per authenticated account, falling back to client IP for anonymous calls (login, register).
 * Runs inside the security filter chain after authentication (see SecurityConfig), so the account is
 * verified: an invented API key can't get a fresh bucket. Deliberately not a @Component, because Spring Boot
 * would also register it as a plain servlet filter.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    private final RedisTokenBucket bucket;
    private final RateLimitProperties props;

    public RateLimitFilter(RedisTokenBucket bucket, RateLimitProperties props) {
        this.bucket = bucket;
        this.props = props;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !props.enabled() || !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String accountId = request.getRemoteUser(); // null when anonymous
        String clientKey = accountId != null ? "account:" + accountId : "ip:" + request.getRemoteAddr();

        if (allowed(clientKey)) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader("Retry-After", "1");
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"rate_limited\",\"message\":\"Too many requests, retry shortly\"}");
    }

    /**
     * Fails open: if Redis is unreachable the request is allowed rather than rejected.
     * Availability wins over strict limiting here; the trade-off is that limits aren't
     * enforced during a Redis outage.
     */
    private boolean allowed(String clientKey) {
        try {
            return bucket.tryConsume(clientKey);
        } catch (RuntimeException e) {
            log.warn("Rate limiter unavailable, allowing request: {}", e.getMessage());
            return true;
        }
    }
}
