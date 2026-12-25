package io.agentweave.chat;

import tools.jackson.databind.ObjectMapper;
import io.agentweave.attachment.AttachmentService;
import io.agentweave.common.ConflictException;
import io.agentweave.common.IdempotencyService;
import io.agentweave.common.ResourceNotFoundException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ChatService {

    private static final int MAX_CONTEXT_MESSAGES = 12; // 最近 6 轮（一问一答共 12 条消息）

    private final JdbcTemplate jdbc;
    private final IdempotencyService idempotency;
    private final SessionContextCache contextCache;
    private final AttachmentService attachmentService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ChatService(JdbcTemplate jdbc, IdempotencyService idempotency,
                       SessionContextCache contextCache, AttachmentService attachmentService) {
        this.jdbc = jdbc;
        this.idempotency = idempotency;
        this.contextCache = contextCache;
        this.attachmentService = attachmentService;
    }

    public record CreateSessionReq(String title) {}
    public record CreateSessionResp(long sessionId, String title) {}

    public record SendMessageReq(
            String message,
            List<String> attachmentIds,
            String executionStyle,   // "SINGLE" | "ORCHESTRA"
            Long mainEndpointId,     // 本轮选定的单模型或主 Agent ID
            List<Long> subEndpointIds // Orchestra 模式下本轮勾选的子 Agent ID 列表
    ) {}
    public record SendMessageResp(long sessionId, long messageSeqNo, long taskId, String eventsUrl) {}

    public record MessageView(long seqNo, long taskId, String speaker, String content, String createdAt) {}

    /**
     * 第 1 幕：创建会话
     */
    public CreateSessionResp createSession(long ownerId, String idemKey, CreateSessionReq req) {
        String title = (req.title() == null || req.title().isBlank()) ? "新会话" : req.title().trim();
        Map<String, Object> norm = Map.of("title", title);

        return idempotency.execute(ownerId, "POST:/api/v1/sessions", idemKey, norm, CreateSessionResp.class, () -> {
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO aw_session (owner_id, title, created_at, updated_at) VALUES (?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setLong(1, ownerId);
                ps.setString(2, title);
                return ps;
            }, kh);
            long sessionId = kh.getKey().longValue();
            return new CreateSessionResp(sessionId, title);
        });
    }

    /**
     * 第 2 幕（Chat 分支）：锁会话 -> 冻结历史 -> 写 aw_task -> 写 aw_message -> 挂在途锁 -> 写 aw_outbox
     */
    public SendMessageResp sendMessage(long ownerId, long sessionId, String idemKey, SendMessageReq req) {
        if (req.message() == null || req.message().isBlank()) {
            throw new IllegalArgumentException("message 不能为空");
        }
        String cleanMsg = req.message().trim();
        List<String> attachments = req.attachmentIds() == null ? List.of() : List.copyOf(req.attachmentIds());
        // 在开启写事务前严格校验所有附件归属权与有效期，拒绝越权引用
        List<AttachmentService.VerifiedAttachment> verifiedFiles = attachmentService.verifyOwnership(ownerId, attachments);
        String engineQuestion = cleanMsg + attachmentService.buildSafePromptAugmentation(verifiedFiles);
        String displayMsg = verifiedFiles.isEmpty()
                ? cleanMsg
                : cleanMsg + "\n\n" + verifiedFiles.stream()
                        .map(f -> "[附件: " + f.originalName() + "]")
                        .reduce((a, b) -> a + " " + b).orElse("");

        String execStyle = "SINGLE".equalsIgnoreCase(req.executionStyle()) ? "SINGLE" : "ORCHESTRA";
        List<Long> subIds = req.subEndpointIds() == null ? List.of() : List.copyOf(req.subEndpointIds());

        Map<String, Object> norm = new LinkedHashMap<>();
        norm.put("sessionId", sessionId);
        norm.put("message", cleanMsg);
        norm.put("attachmentIds", attachments);
        norm.put("executionStyle", execStyle);
        norm.put("mainEndpointId", req.mainEndpointId());
        norm.put("subEndpointIds", subIds);

        String op = "POST:/api/v1/sessions/" + sessionId + "/messages";

        return idempotency.execute(ownerId, op, idemKey, norm, SendMessageResp.class, () -> {
            // 1. 按父->子顺序先锁住会话行 (FOR UPDATE)，同时校验归属权与在途任务
            var sessions = jdbc.query("""
                    SELECT id, revision, active_task_id
                    FROM aw_session
                    WHERE id = ? AND owner_id = ?
                    FOR UPDATE
                    """,
                    (rs, i) -> new LockedSession(
                            rs.getLong("id"),
                            rs.getLong("revision"),
                            (Long) rs.getObject("active_task_id")),
                    sessionId, ownerId);

            if (sessions.isEmpty()) {
                throw new ResourceNotFoundException("会话不存在或无权访问: " + sessionId);
            }
            LockedSession session = sessions.getFirst();
            if (session.activeTaskId() != null) {
                throw new ConflictException("当前会话已有正在执行的任务: " + session.activeTaskId());
            }

            // 2. 优先从 Redis 按 {ownerId}:{sessionId}:{revision} 读取最近 6 轮历史，未命中则回源 MySQL
            List<Map<String, String>> history = contextCache.getOrLoad(
                    ownerId, sessionId, session.revision(),
                    () -> loadRecentMessagesFromDb(sessionId, MAX_CONTEXT_MESSAGES)
            );

            Long maxSeq = jdbc.queryForObject(
                    "SELECT COALESCE(MAX(seq_no), 0) FROM aw_message WHERE session_id = ?",
                    Long.class, sessionId);
            long nextSeqNo = (maxSeq == null ? 0L : maxSeq) + 1L;

            // 3. 构造统一任务输入 input_json 并插入 aw_task
            List<String> localImageAttachments = verifiedFiles.stream()
                    .filter(f -> f.contentType().toLowerCase().startsWith("image/"))
                    .map(f -> f.localPath().toAbsolutePath().toString())
                    .toList();
            Map<String, Object> taskInput = new LinkedHashMap<>();
            taskInput.put("question", engineQuestion);
            taskInput.put("history", history);
            taskInput.put("attachments", localImageAttachments);
            taskInput.put("executionStyle", execStyle);
            taskInput.put("mainEndpointId", req.mainEndpointId());
            taskInput.put("subEndpointIds", subIds);
            taskInput.put("sessionRevision", session.revision());
            taskInput.put("profileId", "demo-v1");
            taskInput.put("strategyId", "chat-v1");
            taskInput.put("allowedTools", List.of("sum"));
            taskInput.put("maxRounds", 4);
            taskInput.put("maxSteps", 8);
            taskInput.put("timeoutSec", 300);

            String inputJson = toJson(taskInput);
            String externalId = UUID.randomUUID().toString();

            KeyHolder taskKh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("""
                        INSERT INTO aw_task (mode, session_id, external_id, input_json, state, dispatch_no)
                        VALUES ('CHAT', ?, ?, ?, 'PENDING', 1)
                        """, Statement.RETURN_GENERATED_KEYS);
                ps.setLong(1, sessionId);
                ps.setString(2, externalId);
                ps.setString(3, inputJson);
                return ps;
            }, taskKh);
            long taskId = taskKh.getKey().longValue();

            // 4. 插入本轮用户消息 aw_message，并更新 aw_session.active_task_id
            jdbc.update("""
                    INSERT INTO aw_message (session_id, seq_no, task_id, speaker, content)
                    VALUES (?, ?, ?, 'user', ?)
                    """, sessionId, nextSeqNo, taskId, displayMsg);

            jdbc.update("UPDATE aw_session SET active_task_id = ?, updated_at = UTC_TIMESTAMP(3) WHERE id = ?", taskId, sessionId);

            // 5. 同事务插入事务发件箱 aw_outbox
            jdbc.update("""
                    INSERT INTO aw_outbox (task_id, dispatch_no, state)
                    VALUES (?, 1, 'NEW')
                    """, taskId);

            return new SendMessageResp(sessionId, nextSeqNo, taskId, "/api/v1/tasks/" + taskId + "/events");
        });
    }

    /**
     * 按序号分页读取会话历史（严格校验 owner_id 防越权）
     */
    public List<MessageView> listMessages(long ownerId, long sessionId, long afterSeq, int limit) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM aw_session WHERE id = ? AND owner_id = ?",
                Integer.class, sessionId, ownerId);
        if (count == null || count == 0) {
            throw new ResourceNotFoundException("会话不存在或无权访问: " + sessionId);
        }
        int safeLimit = Math.clamp(limit, 1, 200);
        return jdbc.query("""
                SELECT m.seq_no, m.task_id, m.speaker, m.content,
                       DATE_FORMAT(
                           CASE WHEN m.speaker = 'assistant' THEN COALESCE(r.finished_at, t.created_at)
                                ELSE t.created_at
                           END,
                           '%Y-%m-%dT%H:%i:%sZ'
                       ) AS created_iso
                FROM aw_message m
                LEFT JOIN aw_task t ON t.id = m.task_id
                LEFT JOIN aw_result r ON r.task_id = m.task_id
                WHERE m.session_id = ? AND m.seq_no > ?
                ORDER BY m.seq_no ASC
                LIMIT ?
                """,
                (rs, i) -> {
                    String iso = rs.getString("created_iso");
                    return new MessageView(
                            rs.getLong("seq_no"),
                            rs.getLong("task_id"),
                            rs.getString("speaker"),
                            rs.getString("content"),
                            iso != null ? iso : Instant.now().toString());
                },
                sessionId, afterSeq, safeLimit);
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private record LockedSession(long id, long revision, Long activeTaskId) {}

    private List<Map<String, String>> loadRecentMessagesFromDb(long sessionId, int maxMessages) {
        return jdbc.query("""
            SELECT speaker, content
            FROM (
                SELECT seq_no, speaker, content
                FROM aw_message
                WHERE session_id = ?
                ORDER BY seq_no DESC
                LIMIT ?
            ) recent
            ORDER BY seq_no ASC
            """,
                (rs, i) -> Map.of("role", rs.getString("speaker"), "content", rs.getString("content")),
                sessionId, maxMessages);
    }

    public record SessionSummary(long sessionId, String title, long revision, Long activeTaskId, String createdAt, String updatedAt) {}

    public List<SessionSummary> listSessions(long ownerId) {
        return jdbc.query("""
            SELECT id, title, revision, active_task_id,
                   DATE_FORMAT(created_at, '%Y-%m-%dT%H:%i:%sZ') AS created_iso,
                   DATE_FORMAT(updated_at, '%Y-%m-%dT%H:%i:%sZ') AS updated_iso
            FROM aw_session
            WHERE owner_id = ?
            ORDER BY updated_at DESC, id DESC
            LIMIT 100
            """,
                (rs, i) -> {
                    String cIso = rs.getString("created_iso");
                    String uIso = rs.getString("updated_iso");
                    String fallback = Instant.now().toString();
                    return new SessionSummary(
                            rs.getLong("id"),
                            rs.getString("title"),
                            rs.getLong("revision"),
                            (Long) rs.getObject("active_task_id"),
                            cIso != null ? cIso : fallback,
                            uIso != null ? uIso : (cIso != null ? cIso : fallback));
                },
                ownerId);
    }
}