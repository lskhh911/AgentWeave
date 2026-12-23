package io.agentweave.common;

import tools.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.function.Supplier;

@Service
public class IdempotencyService {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public IdempotencyService(JdbcTemplate jdbc, TransactionTemplate txTemplate) {
        this.jdbc = jdbc;
        this.txTemplate = txTemplate;
    }

    /**
     * 在单个短事务内执行幂等操作：预占 aw_request -> 执行业务逻辑 -> 保存响应 JSON。
     */
    public <T> T execute(long ownerId, String operation, String idemKey,
                         Object normalizedBody, Class<T> responseType,
                         Supplier<T> action) {
        if (idemKey == null || idemKey.isBlank() || idemKey.length() > 80) {
            throw new IllegalArgumentException("Idempotency-Key 不能为空且长度不超过 80");
        }
        String bodyHash = sha256(toJson(normalizedBody));

        try {
            return txTemplate.execute(status -> {
                // 1. 预占幂等键（若并发相同键正在执行，InnoDB 会在此阻塞等待对方提交）
                jdbc.update("""
                        INSERT INTO aw_request (owner_id, operation, idem_key, body_hash)
                        VALUES (?, ?, ?, ?)
                        """, ownerId, operation, idemKey, bodyHash);

                // 2. 执行真正的建单业务（仍在同一个本地事务内！）
                T response = action.get();

                // 3. 回填成功响应 JSON
                jdbc.update("""
                        UPDATE aw_request
                        SET response_json = ?
                        WHERE owner_id = ? AND operation = ? AND idem_key = ?
                        """, toJson(response), ownerId, operation, idemKey);

                return response;
            });
        } catch (DuplicateKeyException dup) {
            // 4. 唯一键冲突：已自动回滚并退出原事务，现用全新连接读取已提交的原记录
            return loadExistingResponse(ownerId, operation, idemKey, bodyHash, responseType);
        }
    }

    private <T> T loadExistingResponse(long ownerId, String operation, String idemKey,
                                       String currentHash, Class<T> responseType) {
        var rows = jdbc.query("""
                SELECT body_hash, response_json
                FROM aw_request
                WHERE owner_id = ? AND operation = ? AND idem_key = ?
                """,
                (rs, rowNum) -> new StoredRequest(rs.getString("body_hash"), rs.getString("response_json")),
                ownerId, operation, idemKey);

        if (rows.isEmpty() || rows.getFirst().responseJson() == null) {
            throw new ConflictException("相同幂等键的请求正在处理或未完成，请稍后重试");
        }
        StoredRequest stored = rows.getFirst();
        if (!stored.bodyHash().equals(currentHash)) {
            throw new ConflictException("幂等键已被使用，且本次请求内容与原请求不一致");
        }
        try {
            return objectMapper.readValue(stored.responseJson(), responseType);
        } catch (Exception e) {
            throw new IllegalStateException("反序列化幂等响应失败", e);
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalArgumentException("序列化 JSON 失败", e);
        }
    }

    private String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private record StoredRequest(String bodyHash, String responseJson) {}
}