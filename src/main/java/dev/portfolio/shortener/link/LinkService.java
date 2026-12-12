package dev.portfolio.shortener.link;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Optional;

@Service
public class LinkService {

    private static final String CACHE_PREFIX = "link:";
    private static final Duration CACHE_TTL = Duration.ofHours(1);
    private static final int MAX_ATTEMPTS = 5;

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

    @Transactional
    public Link create(String targetUrl) {
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            String code = codeGenerator.next();
            if (!repository.existsByCode(code)) {
                Link link = repository.save(new Link(code, targetUrl));
                if (cacheEnabled) {
                    redis.opsForValue().set(CACHE_PREFIX + code, targetUrl, CACHE_TTL);
                }
                return link;
            }
        }
        throw new IllegalStateException("Could not generate a unique code");
    }

    /** Cache-aside lookup: Redis first, Postgres on a miss. */
    public Optional<String> resolve(String code) {
        if (!cacheEnabled) {
            return repository.findByCode(code).map(Link::getTargetUrl);
        }
        String cached = redis.opsForValue().get(CACHE_PREFIX + code);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<String> target = repository.findByCode(code).map(Link::getTargetUrl);
        target.ifPresent(url -> redis.opsForValue().set(CACHE_PREFIX + code, url, CACHE_TTL));
        return target;
    }
}
