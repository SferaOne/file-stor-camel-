package com.example.filestorage.infrastructure;

import com.example.filestorage.config.StorageProperties;
import org.apache.camel.Exchange;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class RateLimiter {
    private final StringRedisTemplate redis;
    private final StorageProperties.RateLimit p;
    private final ConcurrentHashMap<String, TokenBucket> local = new ConcurrentHashMap<>();

    public RateLimiter(StringRedisTemplate redis, StorageProperties props) {
        this.redis = redis;
        p = props.rateLimit();
    }

    public boolean allow(String key) {
        var b = local.computeIfAbsent(key, k -> new TokenBucket(p.rps(), p.burst()));
        if (!b.tryTake()) return false;
        String redisKey = "rl:" + key;
        long now = System.currentTimeMillis();
        String member = now + ":" + UUID.randomUUID();
        var z = redis.opsForZSet();
        z.removeRangeByScore(redisKey, 0, now - p.windowSec() * 1000L);
        Long count = z.zCard(redisKey);
        if (count != null && count >= p.maxRequests()) return false;
        z.add(redisKey, member, now);
        redis.expire(redisKey, Duration.ofSeconds(p.windowSec() + 1));
        return true;
    }

    // Camel entry point used by the api-gateway route (direct:protected-upload).
    // Void method on purpose: a boolean result would overwrite the request body.
    public void check(Exchange exchange) {
        String key = exchange.getIn().getHeader("X-API-Key", String.class);
        if (key == null || key.isBlank()) {
            key = Objects.toString(exchange.getIn().getHeader("CamelHttpRemoteAddress"), "anonymous");
        }
        if (!allow(key)) {
            throw new ApiException(429, "rate limit exceeded");
        }
    }

    static class TokenBucket {
        final int rate, burst;
        double tokens;
        long last = System.nanoTime();

        TokenBucket(int r, int b) {
            rate = r;
            burst = b;
            tokens = b;
        }

        synchronized boolean tryTake() {
            long n = System.nanoTime();
            tokens = Math.min(burst, tokens + (n - last) / 1_000_000_000d * rate);
            last = n;
            if (tokens >= 1) {
                tokens--;
                return true;
            }
            return false;
        }
    }
}
