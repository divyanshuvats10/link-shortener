package dev.portfolio.shortener.link;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Cache behaviour with Redis mocked: hits, misses, negative caching and Redis outages. */
class LinkServiceTest {

    private LinkRepository repository;
    private ValueOperations<String, String> ops;
    private LinkService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        repository = mock(LinkRepository.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        service = new LinkService(repository, new CodeGenerator(), redis, true);
    }

    @Test
    void cacheHitDoesNotTouchPostgres() {
        when(ops.get("link:abc1234")).thenReturn("https://example.com");

        assertThat(service.resolve("abc1234")).contains("https://example.com");
        verify(repository, never()).findByCode(anyString());
    }

    @Test
    void cacheMissLoadsFromPostgresAndCaches() {
        when(repository.findByCode("abc1234")).thenReturn(Optional.of(new Link("abc1234", "https://example.com", 1L)));

        assertThat(service.resolve("abc1234")).contains("https://example.com");
        verify(ops).set("link:abc1234", "https://example.com", Duration.ofHours(1));
    }

    @Test
    void unknownCodeIsNegativelyCached() {
        when(repository.findByCode("zzzzzzz")).thenReturn(Optional.empty());

        assertThat(service.resolve("zzzzzzz")).isEmpty();
        verify(ops).set("link:zzzzzzz", LinkService.NOT_FOUND_MARKER, Duration.ofSeconds(60));
    }

    @Test
    void negativeCacheHitSkipsPostgres() {
        when(ops.get("link:zzzzzzz")).thenReturn(LinkService.NOT_FOUND_MARKER);

        assertThat(service.resolve("zzzzzzz")).isEmpty();
        verify(repository, never()).findByCode(anyString());
    }

    @Test
    void redisDownFallsBackToPostgres() {
        when(ops.get(anyString())).thenThrow(new RedisConnectionFailureException("Connection refused"));
        org.mockito.Mockito.doThrow(new RedisConnectionFailureException("Connection refused"))
                .when(ops).set(anyString(), anyString(), any(Duration.class));
        when(repository.findByCode("abc1234")).thenReturn(Optional.of(new Link("abc1234", "https://example.com", 1L)));

        assertThat(service.resolve("abc1234")).contains("https://example.com");
    }

    @Test
    void createStillWorksWhenRedisIsDown() {
        org.mockito.Mockito.doThrow(new RedisConnectionFailureException("Connection refused"))
                .when(ops).set(anyString(), anyString(), any(Duration.class));
        when(repository.saveAndFlush(any(Link.class))).thenAnswer(inv -> inv.getArgument(0));

        Link link = service.create("https://example.com", 1L);

        assertThat(link.getTargetUrl()).isEqualTo("https://example.com");
        verify(repository).saveAndFlush(any(Link.class));
        verify(ops).set(eq("link:" + link.getCode()), eq("https://example.com"), any(Duration.class));
    }
}
