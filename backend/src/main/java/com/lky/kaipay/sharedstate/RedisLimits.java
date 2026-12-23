package com.lky.kaipay.sharedstate;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

/** Redis runs a script as one step and measures time itself, so two instances cannot both take the last attempt. */
final class RedisLimits implements SharedLimits {
    private static final RedisScript<Long> TAKE = new DefaultRedisScript<>("""
            for i, key in ipairs(KEYS) do
              if tonumber(redis.call('GET', key) or '0') >= tonumber(ARGV[i + 1]) then
                return math.max(redis.call('PTTL', key), 1)
              end
            end
            for _, key in ipairs(KEYS) do
              if redis.call('INCR', key) == 1 then redis.call('PEXPIRE', key, ARGV[1]) end
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate template;
    private final RedisAccess redis;

    RedisLimits(StringRedisTemplate template, RedisAccess redis) { this.template = template; this.redis = redis; }

    @Override public Duration take(Duration window, List<Budget> budgets) {
        List<String> keys = budgets.stream().map(budget -> "kaipay:limit:" + budget.name()).toList();
        Object[] arguments = Stream.concat(Stream.of(window.toMillis()), budgets.stream().map(Budget::limit))
                .map(Object::toString).toArray();
        return Duration.ofMillis(redis.call(() -> template.execute(TAKE, keys, arguments)));
    }
}
