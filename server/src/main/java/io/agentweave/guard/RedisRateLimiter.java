package io.agentweave.guard;

import io.agentweave.common.TooManyRequestsException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class RedisRateLimiter {

    // 指南 9.2 节原子固定窗口限流脚本：返回 {是否放行(1/0), 剩余毫秒数}
    private static final String LUA_WINDOW_LIMIT = """
            local limit = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            if not limit or not window or limit < 1 or window < 1 then
                return redis.error_reply("invalid rate settings")
            end
            local n = redis.call("INCR", KEYS[1])
            if n == 1 then redis.call("PEXPIRE", KEYS[1], window) end
            local ttl = redis.call("PTTL", KEYS[1])
            if n > limit then return {0, ttl} end
            return {1, ttl}
            """;

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<List> script;
    private final int userApiLimit;
    private final long userApiWindowMs;

    public RedisRateLimiter(
            StringRedisTemplate redis,
            @Value("${agentweave.rate-limit.user-limit:20}") int userApiLimit,
            @Value("${agentweave.rate-limit.user-window-ms:10000}") long userApiWindowMs
    ) {
        this.redis = redis;
        this.userApiLimit = userApiLimit;
        this.userApiWindowMs = userApiWindowMs;
        this.script = new DefaultRedisScript<>(LUA_WINDOW_LIMIT, List.class);
    }

    public record RateCheckResult(boolean allowed, long remainingTtlMs) {}

    /**
     * 通用原子检查：供 API 按用户限流，或供 Worker/引擎按模型账号池跨实例限流
     */
    public RateCheckResult tryAcquire(String scopeKey, int limit, long windowMs) {
        if (limit < 1 || windowMs < 1) {
            throw new IllegalArgumentException("limit 与 windowMs 必须为正整数");
        }
        List<?> result = redis.execute(
                script,
                List.of("aw:limit:" + scopeKey),
                String.valueOf(limit),
                String.valueOf(windowMs)
        );
        if (result == null || result.size() < 2) {
            throw new IllegalStateException("Redis Lua 限流脚本返回异常");
        }
        boolean allowed = ((Number) result.get(0)).intValue() == 1;
        long ttlMs = ((Number) result.get(1)).longValue();
        return new RateCheckResult(allowed, Math.max(0L, ttlMs));
    }

    /**
     * API 入口按用户限制提交频率（默认每 10 秒最多 20 次）
     */
    public void enforceUserSubmitLimit(long ownerId) {
        RateCheckResult res = tryAcquire("user:" + ownerId, userApiLimit, userApiWindowMs);
        if (!res.allowed()) {
            throw new TooManyRequestsException(
                    "请求过于频繁，请在 " + res.remainingTtlMs() + "ms 后重试", res.remainingTtlMs());
        }
    }
}