package io.agentweave.chat;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@Component
public class SessionContextCache {

    private static final Logger log = LoggerFactory.getLogger(SessionContextCache.class);
    private static final Duration CONTEXT_TTL = Duration.ofMinutes(30);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public SessionContextCache(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 按 aw:ctx:{ownerId}:{sessionId}:{revision} 读取会话历史快照。
     * 未命中或 Redis 故障时自动回源 MySQL，绝不丢失上下文。
     */
    public List<Map<String, String>> getOrLoad(
            long ownerId,
            long sessionId,
            long revision,
            Supplier<List<Map<String, String>>> dbLoader
    ) {
        // 第 0 版（新会话首轮提问）天然无历史，无需查缓存和数据库
        if (revision <= 0) {
            return List.of();
        }

        String key = buildKey(ownerId, sessionId, revision);

        // 1. 尝试从 Redis 读取
        try {
            String cachedJson = redis.opsForValue().get(key);
            if (cachedJson != null && !cachedJson.isBlank()) {
                log.info("命中 Redis 会话上下文缓存: key={}", key);
                return objectMapper.readValue(cachedJson, new TypeReference<>() {});
            }
        } catch (Exception redisReadErr) {
            log.warn("Redis 读取异常，自动降级回源 MySQL: key={}, err={}", key, redisReadErr.getMessage());
            return dbLoader.get();
        }

        // 2. 缓存未命中：从 MySQL 真相源加载最近上下文
        List<Map<String, String>> history = dbLoader.get();

        // 3. 回填 Redis 并设置 30 分钟 TTL
        try {
            String json = objectMapper.writeValueAsString(history);
            redis.opsForValue().set(key, json, CONTEXT_TTL);
            log.info("回填 Redis 会话上下文缓存: key={}, turns={} 条消息, ttl=30m", key, history.size());
        } catch (Exception redisWriteErr) {
            log.warn("Redis 写入异常（不影响主流程）: key={}, err={}", key, redisWriteErr.getMessage());
        }

        return history;
    }

    public static String buildKey(long ownerId, long sessionId, long revision) {
        return "aw:ctx:" + ownerId + ":" + sessionId + ":" + revision;
    }
}