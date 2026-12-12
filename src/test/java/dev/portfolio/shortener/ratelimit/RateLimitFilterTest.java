package dev.portfolio.shortener.ratelimit;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RateLimitFilterTest {

    private final RedisTokenBucket bucket = mock(RedisTokenBucket.class);
    private final RateLimitFilter filter = new RateLimitFilter(bucket, new RateLimitProperties(true, 20, 10));

    private MockHttpServletResponse call(String uri) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.addHeader("X-API-Key", "k1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }

    @Test
    void rejectsWith429WhenBucketIsEmpty() throws Exception {
        when(bucket.tryConsume("key:k1")).thenReturn(false);

        MockHttpServletResponse response = call("/api/links/abc/stats");

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("1");
        assertThat(response.getContentAsString()).contains("\"error\":\"rate_limited\"");
    }

    @Test
    void failsOpenWhenRedisIsDown() throws Exception {
        when(bucket.tryConsume(anyString())).thenThrow(new RedisConnectionFailureException("Connection refused"));

        assertThat(call("/api/links/abc/stats").getStatus()).isEqualTo(200);
    }

    @Test
    void redirectsAreNeverLimited() throws Exception {
        when(bucket.tryConsume(anyString())).thenReturn(false);

        assertThat(call("/abc1234").getStatus()).isEqualTo(200);
    }
}
