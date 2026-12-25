package dev.portfolio.shortener.link;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;

@Service
public class LinkService {

    private static final Logger log = LoggerFactory.getLogger(LinkService.class);

    static final String CACHE_PREFIX = "link:";
    static final String NOT_FOUND_MARKER = "\u0000none"; // cannot be a real URL (validated as http/https)
    private static final Duration CACHE_TTL = Duration.ofHours(1);
    private static final Duration NEGATIVE_CACHE_TTL = Duration.ofSeconds(60);
    static final int MAX_ATTEMPTS = 5;

    private final LinkRepository repository;
    private final CodeGenerator codeGenerator;
    private final StringRedisTemplate redis;
    private final boolean cacheEnabled;

    public LinkService(LinkRepository repository, CodeGenerator codeGenerator, StringRedisTemplate redis,
                       @Value("${app.cache.enabled:true}") boolean cacheEnabled) {
        this.repository = repository;
        this.codeGenerator = codeGenerator;
        this.redis = redis;
        this.cacheEnabled = cacheEnabled;
    }

    /**
     * Optimistic insert: try a random code and let the UNIQUE constraint on links.code decide.
     * A collision (including two concurrent requests drawing the same code) is retried with a new code.
     * Not @Transactional on purpose: each saveAndFlush runs in its own transaction, so a failed
     * insert doesn't leave a rollback-only transaction behind for the retry.
     */
    public Link create(String targetUrl, Long ownerId) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            String code = codeGenerator.next();
            try {
                Link link = repository.saveAndFlush(new Link(code, targetUrl, ownerId));
                cachePut(code, targetUrl, CACHE_TTL); // also overwrites a "not found" marker for this code
                return link;
            } catch (DataIntegrityViolationException e) {
                log.info("Short code collision on attempt {}/{}, retrying", attempt, MAX_ATTEMPTS);
            }
        }
        throw new IllegalStateException("Could not generate a unique code after " + MAX_ATTEMPTS + " attempts");
    }

    /**
     * Cache-aside lookup: Redis first, Postgres on a miss.
     * Unknown codes are cached briefly too (negative caching), so bots scanning random codes
     * don't reach Postgres on every request. If Redis is down, lookups go straight to Postgres.
     */
    public Optional<String> resolve(String code) {
        if (!cacheEnabled) {
            return repository.findByCode(code).map(Link::getTargetUrl);
        }
        String cached = cacheGet(code);
        if (NOT_FOUND_MARKER.equals(cached)) {
            return Optional.empty();
        }
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<String> target = repository.findByCode(code).map(Link::getTargetUrl);
        if (target.isPresent()) {
            cachePut(code, target.get(), CACHE_TTL);
        } else {
            cachePut(code, NOT_FOUND_MARKER, NEGATIVE_CACHE_TTL);
        }
        return target;
    }

    // Redis is an optimisation, not a dependency: any cache failure degrades to Postgres-only.

    private String cacheGet(String code) {
        try {
            return redis.opsForValue().get(CACHE_PREFIX + code);
        } catch (RuntimeException e) {
            log.warn("Redis read failed, falling back to Postgres: {}", e.getMessage());
            return null;
        }
    }

    private void cachePut(String code, String value, Duration ttl) {
        if (!cacheEnabled) {
            return;
        }
        try {
            redis.opsForValue().set(CACHE_PREFIX + code, value, ttl);
        } catch (RuntimeException e) {
            log.warn("Redis write failed, continuing without cache: {}", e.getMessage());
        }
    }
}
