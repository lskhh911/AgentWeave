package io.agentweave.task;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import io.agentweave.engine.EngineEvent;
import io.agentweave.engine.TaskRequest;
import io.agentweave.engine.TaskResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ResultWriter {

    private static final Logger log = LoggerFactory.getLogger(ResultWriter.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;
    private final ObjectMapper objectMapper = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    public ResultWriter(JdbcTemplate jdbc, TransactionTemplate txTemplate) {
        this.jdbc = jdbc;
        this.txTemplate = txTemplate;
    }

    public record ClaimedTask(
            long taskId,
            String mode,
            Long sessionId,
            Long runId,
            long leaseVersion,
            TaskRequest request
    ) {}

    public static class LeaseLostException extends RuntimeException {
        public LeaseLostException(String message) {
            super(message);
        }
    }

    // 用于反序列化 aw_task.input_json
    private record StoredTaskInput(
            String question,
            List<TaskRequest.MessageItem> history,
            List<String> attachments,
            String profileId,
            String strategyId,
            List<String> allowedTools,
            Integer maxRounds,
            Integer maxSteps,
            Integer timeoutSec
    ) {}

    private record TaskHeader(long id, String mode, Long sessionId, Long runId, String inputJson) {}

    /**
     * 第 4 幕（短事务 claim）：锁父表 -> 条件更新 aw_task (RUNNING, lease_version+1) -> 插入 aw_attempt
     * 若已被领走、已完成或派发版本过期，返回 null（调用方直接幂等 ACK）。
     */
    public ClaimedTask tryClaim(long taskId, int dispatchNo, String workerId) {
        return txTemplate.execute(status -> {
            var headers = jdbc.query("""
                    SELECT id, mode, session_id, run_id, input_json
                    FROM aw_task
                    WHERE id = ?
                    """,
                    (rs, i) -> new TaskHeader(
                            rs.getLong("id"),
                            rs.getString("mode"),
                            (Long) rs.getObject("session_id"),
                            (Long) rs.getObject("run_id"),
                            rs.getString("input_json")),
                    taskId);

            if (headers.isEmpty()) {
                log.warn("收到不存在的 taskId={}, 直接忽略", taskId);
                return null;
            }
            TaskHeader h = headers.getFirst();

            // 1. 严格按“先父表 -> 后任务表”顺序加行锁防死锁
            if ("CHAT".equals(h.mode())) {
                jdbc.queryForList("SELECT id FROM aw_session WHERE id = ? FOR UPDATE", h.sessionId());
            } else {
                var runStates = jdbc.queryForList(
                        "SELECT state FROM aw_run WHERE id = ? FOR UPDATE", String.class, h.runId());
                if (runStates.isEmpty() || !"ACTIVE".equals(runStates.getFirst())) {
                    // 批次已暂停或取消，暂不执行
                    return null;
                }
            }

            // 2. 条件抢占任务并递增租约版本号（Fencing Token）
            int updated = jdbc.update("""
                    UPDATE aw_task
                    SET state = 'RUNNING',
                        lease_version = lease_version + 1,
                        lease_owner = ?,
                        lease_until = UTC_TIMESTAMP(3) + INTERVAL 90 SECOND
                    WHERE id = ?
                      AND dispatch_no = ?
                      AND state = 'PENDING'
                      AND next_at <= UTC_TIMESTAMP(3)
                    """, workerId, taskId, dispatchNo);

            if (updated == 0) {
                log.info("任务不可领取（可能已完成/执行中/旧派发号），幂等跳过: taskId={}, dispatchNo={}", taskId, dispatchNo);
                return null;
            }

            Long newLeaseVersion = jdbc.queryForObject(
                    "SELECT lease_version FROM aw_task WHERE id = ?", Long.class, taskId);

            // 3. 记录本次执行尝试 aw_attempt
            jdbc.update("""
                    INSERT INTO aw_attempt (task_id, lease_version, worker_id, state)
                    VALUES (?, ?, ?, 'RUNNING')
                    """, taskId, newLeaseVersion, workerId);

            TaskRequest req = buildEngineRequest(h, newLeaseVersion);
            return new ClaimedTask(taskId, h.mode(), h.sessionId(), h.runId(), newLeaseVersion, req);
        });
    }

    /**
     * 第 5 幕（短事务 appendEvent）：核对有效租约 -> 幂等去重 -> 递增 last_event -> 写入 aw_event
     */
    public void appendEvent(ClaimedTask claimed, String workerId, EngineEvent event) {
        txTemplate.executeWithoutResult(status -> {
            // 检查同一次租约内是否已存过该 engine_seq
            var existing = jdbc.queryForList("""
                    SELECT payload FROM aw_event
                    WHERE task_id = ? AND lease_version = ? AND engine_seq = ?
                    """, String.class, claimed.taskId(), claimed.leaseVersion(), event.seq());
            if (!existing.isEmpty()) {
                return; // 已存在则幂等跳过
            }

            int touched = jdbc.update("""
                    UPDATE aw_task
                    SET last_event = last_event + 1
                    WHERE id = ?
                      AND state = 'RUNNING'
                      AND lease_version = ?
                      AND lease_owner = ?
                      AND lease_until > UTC_TIMESTAMP(3)
                    """, claimed.taskId(), claimed.leaseVersion(), workerId);

            if (touched == 0) {
                throw new LeaseLostException("租约已失效或被接管，中止写入事件: taskId=" + claimed.taskId());
            }

            Long eventNo = jdbc.queryForObject(
                    "SELECT last_event FROM aw_task WHERE id = ?", Long.class, claimed.taskId());

            jdbc.update("""
                    INSERT INTO aw_event (task_id, event_no, lease_version, engine_seq, kind, payload)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    claimed.taskId(), eventNo, claimed.leaseVersion(),
                    event.seq(), event.type(), toJson(event.raw()));
        });
    }

    /**
     * 第 6 幕（短事务 finish）：锁父表 -> 核验租约更新终态 -> 关闭 attempt -> 写 aw_result 与终态事件 -> Chat/Benchmark 分支收尾
     */
    public boolean finish(ClaimedTask claimed, String workerId, TaskResult result) {
        return Boolean.TRUE.equals(txTemplate.execute(status -> {
            // 1. 同样先锁父表
            if ("CHAT".equals(claimed.mode())) {
                jdbc.queryForList("SELECT id FROM aw_session WHERE id = ? FOR UPDATE", claimed.sessionId());
            } else {
                jdbc.queryForList("SELECT id FROM aw_run WHERE id = ? FOR UPDATE", claimed.runId());
            }

            String targetState = result.outcome().name(); // COMPLETED / ABSTAINED / FAILED

            // 2. 凭 lease_version 令牌交卷！旧 Worker 迟到写入在此处返回 0 被一刀拦截！
            int updated = jdbc.update("""
                    UPDATE aw_task
                    SET state = ?,
                        last_event = last_event + 1,
                        lease_owner = NULL,
                        lease_until = NULL
                    WHERE id = ?
                      AND state = 'RUNNING'
                      AND lease_version = ?
                      AND lease_owner = ?
                      AND lease_until > UTC_TIMESTAMP(3)
                    """, targetState, claimed.taskId(), claimed.leaseVersion(), workerId);

            if (updated == 0) {
                log.warn("拒绝迟到或失效租约的结果回写! taskId={}, leaseVersion={}, worker={}",
                        claimed.taskId(), claimed.leaseVersion(), workerId);
                return false;
            }

            Long finalEventNo = jdbc.queryForObject(
                    "SELECT last_event FROM aw_task WHERE id = ?", Long.class, claimed.taskId());

            // 3. 关闭本次 aw_attempt
            jdbc.update("""
                    UPDATE aw_attempt
                    SET state = ?, ended_at = UTC_TIMESTAMP(3), reason = ?
                    WHERE task_id = ? AND lease_version = ?
                    """, targetState, result.reason(), claimed.taskId(), claimed.leaseVersion());

            // 4. 写入唯一最终结果 aw_result
            Map<String, Object> detail = new LinkedHashMap<>();
            if (result.evidenceRound() != null) detail.put("evidenceRound", result.evidenceRound());
            if (result.reason() != null) detail.put("reason", result.reason());

            jdbc.update("""
                    INSERT INTO aw_result (task_id, lease_version, outcome, answer, detail)
                    VALUES (?, ?, ?, ?, ?)
                    """, claimed.taskId(), claimed.leaseVersion(), targetState, result.answer(), toJson(detail));

            // 5. 写入终态事件 aw_event
            EngineEvent term = result.terminalEvent();
            jdbc.update("""
                    INSERT INTO aw_event (task_id, event_no, lease_version, engine_seq, kind, payload)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    claimed.taskId(), finalEventNo, claimed.leaseVersion(),
                    term != null ? term.seq() : null,
                    term != null ? term.type() : targetState.toLowerCase(),
                    toJson(term != null ? term.raw() : detail));

            // 6. 双入口分支收尾
            if ("CHAT".equals(claimed.mode())) {
                Long nextSeq = jdbc.queryForObject(
                        "SELECT COALESCE(MAX(seq_no), 0) + 1 FROM aw_message WHERE session_id = ?",
                        Long.class, claimed.sessionId());
                String replyText = (result.answer() != null && !result.answer().isBlank())
                        ? result.answer()
                        : "本轮任务未生成完整回答（原因：" + (result.reason() == null ? targetState : result.reason()) + "）";

                jdbc.update("""
                        INSERT INTO aw_message (session_id, seq_no, task_id, speaker, content)
                        VALUES (?, ?, ?, 'assistant', ?)
                        """, claimed.sessionId(), nextSeq, claimed.taskId(), replyText);

                // 递增会话 revision，并摘除 active_task_id 在途锁，允许用户继续下一轮追问！
                jdbc.update("""
                        UPDATE aw_session
                        SET revision = revision + 1,
                            active_task_id = CASE WHEN active_task_id = ? THEN NULL ELSE active_task_id END
                        WHERE id = ?
                        """, claimed.taskId(), claimed.sessionId());
            } else {
                // Benchmark 分支：弃答直接记 0 分，正常完成置为 READY 交由独立评分器打分
                if (result.outcome() == TaskResult.Outcome.ABSTAINED) {
                    jdbc.update("""
                            UPDATE aw_score
                            SET state = 'SCORED', strict_score = 0, project_score = 0,
                                audit_json = JSON_OBJECT('rule', 'abstained_zero')
                            WHERE task_id = ?
                            """, claimed.taskId());
                } else if (result.outcome() == TaskResult.Outcome.COMPLETED) {
                    jdbc.update("UPDATE aw_score SET state = 'READY' WHERE task_id = ?", claimed.taskId());
                }
            }
            return true;
        }));
    }

    /**
     * 引擎断流等基础设施中断：转入 RETRY_WAIT 待后续恢复扫描器处理，不误判为答错
     */
    public void markInterrupted(ClaimedTask claimed, String workerId, String reason) {
        txTemplate.executeWithoutResult(status -> {
            String shortReason = reason != null && reason.length() > 120 ? reason.substring(0, 120) : reason;
            int updated = jdbc.update("""
                    UPDATE aw_task
                    SET state = 'RETRY_WAIT',
                        lease_owner = NULL,
                        lease_until = NULL,
                        next_at = UTC_TIMESTAMP(3) + INTERVAL 15 SECOND
                    WHERE id = ? AND state = 'RUNNING' AND lease_version = ? AND lease_owner = ?
                    """, claimed.taskId(), claimed.leaseVersion(), workerId);
            if (updated > 0) {
                jdbc.update("""
                        UPDATE aw_attempt
                        SET state = 'INTERRUPTED', ended_at = UTC_TIMESTAMP(3), reason = ?
                        WHERE task_id = ? AND lease_version = ?
                        """, shortReason, claimed.taskId(), claimed.leaseVersion());
            }
        });
    }

    private TaskRequest buildEngineRequest(TaskHeader h, long leaseVersion) {
        try {
            StoredTaskInput in = objectMapper.readValue(h.inputJson(), StoredTaskInput.class);
            return new TaskRequest(
                    1,
                    String.valueOf(h.id()),
                    leaseVersion,
                    h.mode(),
                    in.question(),
                    in.history() == null ? List.of() : in.history(),
                    in.attachments() == null ? List.of() : in.attachments(),
                    in.profileId() == null ? "demo-v1" : in.profileId(),
                    in.strategyId() == null ? "default-v1" : in.strategyId(),
                    in.allowedTools() == null ? List.of() : in.allowedTools(),
                    in.maxRounds() == null ? 4 : in.maxRounds(),
                    in.maxSteps() == null ? 8 : in.maxSteps(),
                    in.timeoutSec() == null ? 120 : in.timeoutSec()
            );
        } catch (Exception e) {
            throw new IllegalStateException("解析 aw_task.input_json 失败: taskId=" + h.id(), e);
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
