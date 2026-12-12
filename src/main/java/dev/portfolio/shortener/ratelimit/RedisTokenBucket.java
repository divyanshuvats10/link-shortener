package dev.portfolio.shortener.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Token bucket stored in Redis. The Lua script runs atomically, so the limit
 * holds across any number of app instances.
 */
@Component
public class RedisTokenBucket {

    private static final String SCRIPT = """
            local key = KEYS[1]
            local capacity = tonumber(ARGV[1])
            local refill = tonumber(ARGV[2])
            local now = tonumber(ARGV[3])
            local data = redis.call('HMGET', key, 'tokens', 'ts')
            local tokens = tonumber(data[1]) or capacity
            local ts = tonumber(data[2]) or now
            tokens = math.min(capacity, tokens + ((now - ts) / 1000.0) * refill)
            local allowed = 0
            if tokens >= 1 then
              tokens = tokens - 1
              allowed = 1
            end
            redis.call('HSET', key, 'tokens', tostring(tokens), 'ts', tostring(now))
            redis.call('PEXPIRE', key, math.ceil(capacity / refill * 1000) + 1000)
            return allowed
            """;

    private final StringRedisTemplate redis;
    private final RateLimitProperties props;
    private final DefaultRedisScript<Long> script = new DefaultRedisScript<>(SCRIPT, Long.class);

    public RedisTokenBucket(StringRedisTemplate redis, RateLimitProperties props) {
        this.redis = redis;
        this.props = props;
    }

    public boolean tryConsume(String clientKey) {
        Long allowed = redis.execute(script, List.of("ratelimit:" + clientKey),
                String.valueOf(props.capacity()),
                String.valueOf(props.refillPerSecond()),
                String.valueOf(System.currentTimeMillis()));
        return allowed != null && allowed == 1L;
    }
}
