package io.agentweave.task;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import io.agentweave.engine.EngineEvent;
import io.agentweave.engine.TaskRequest;
import io.agentweave.engine.TaskResult;
import io.agentweave.settings.RuntimeSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class ResultWriter {

    private static final Logger log = LoggerFactory.getLogger(ResultWriter.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;
    private final RuntimeSettingsService runtimeSettingsService;
    private final int leaseDurationSec;
    private final ObjectMapper objectMapper = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    public ResultWriter(
            JdbcTemplate jdbc,
            TransactionTemplate txTemplate,
            RuntimeSettingsService runtimeSettingsService,
            @Value("${agentweave.lease.duration-sec:90}") int leaseDurationSec
    ) {
        this.jdbc = jdbc;
        this.txTemplate = txTemplate;
        this.runtimeSettingsService = runtimeSettingsService;
        this.leaseDurationSec = leaseDurationSec;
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

    private record StoredTaskInput(
            String question,
            List<TaskRequest.MessageItem> history,
            List<String> attachments,
            String executionStyle,
            Long mainEndpointId,
            List<Long> subEndpointIds,
            String profileId,
            String strategyId,
            List<String> allowedTools,
            Integer maxRounds,
            Integer maxSteps,
            Integer timeoutSec
    ) {}

    private record TaskHeader(
            long id, String mode, Long sessionId, Long runId,
            String state, int dispatchNo, boolean due, String inputJson
    ) {}

    /**
     * 短事务 claim：锁父表 -> 锁任务表 -> 申请全局槽与批次槽（不足则转 RETRY_WAIT 退避）-> 递增 lease_version 并写 aw_attempt
     */
    public ClaimedTask tryClaim(long taskId, int dispatchNo, String workerId) {
        return txTemplate.execute(status -> {
            var modes = jdbc.query(
                    "SELECT mode, session_id, run_id FROM aw_task WHERE id = ?",
                    (rs, i) -> new Object[]{rs.getString("mode"), (Long) rs.getObject("session_id"), (Long) rs.getObject("run_id")},
                    taskId);
            if (modes.isEmpty()) return null;

            String preMode = (String) modes.getFirst()[0];
            Long preSessionId = (Long) modes.getFirst()[1];
            Long preRunId = (Long) modes.getFirst()[2];

            // 1. 严格先锁父表并获取任务所属 owner_id
            long ownerId;
            if ("CHAT".equals(preMode)) {
                var owners = jdbc.queryForList("SELECT owner_id FROM aw_session WHERE id = ? FOR UPDATE", Long.class, preSessionId);
                if (owners.isEmpty()) return null;
                ownerId = owners.getFirst();
            } else {
                var runRows = jdbc.query(
                        "SELECT owner_id, state FROM aw_run WHERE id = ? FOR UPDATE",
                        (rs, i) -> new Object[]{rs.getLong("owner_id"), rs.getString("state")},
                        preRunId);
                if (runRows.isEmpty() || !"ACTIVE".equals(runRows.getFirst()[1])) {
                    return null;
                }
                ownerId = (Long) runRows.getFirst()[0];
            }

            // 2. 再锁任务行并核验派发号与状态
            var headers = jdbc.query("""
                    SELECT id, mode, session_id, run_id, state, dispatch_no,
                           (next_at <= UTC_TIMESTAMP(3)) AS is_due, input_json
                    FROM aw_task
                    WHERE id = ?
                    FOR UPDATE
                    """,
                    (rs, i) -> new TaskHeader(
                            rs.getLong("id"), rs.getString("mode"),
                            (Long) rs.getObject("session_id"), (Long) rs.getObject("run_id"),
                            rs.getString("state"), rs.getInt("dispatch_no"),
                            rs.getBoolean("is_due"), rs.getString("input_json")),
                    taskId);

            if (headers.isEmpty()) return null;
            TaskHeader h = headers.getFirst();
            if (!"PENDING".equals(h.state()) || h.dispatchNo() != dispatchNo || !h.due()) {
                log.info("任务不可领取（已完成/执行中/旧派发号），幂等跳过: taskId={}, dispatchNo={}", taskId, dispatchNo);
                return null;
            }

            // 3. 按固定顺序检查共享并发槽位：先全局槽，再批次槽
            String globalScope = "CHAT".equals(h.mode()) ? "CHAT:GLOBAL" : "BENCHMARK:GLOBAL";
            Integer globalSlot = findFreeSlotForUpdate(globalScope);
            Integer runSlot = null;
            if ("BENCHMARK".equals(h.mode())) {
                runSlot = findFreeSlotForUpdate("RUN:" + h.runId());
            }

            boolean slotsAvailable = (globalSlot != null) && (!"BENCHMARK".equals(h.mode()) || runSlot != null);
            if (!slotsAvailable) {
                // 槽位已满：持久化为 RETRY_WAIT 延迟 2 秒等待空槽，然后让消费者安全 ACK，绝不在 MQ 死循环！
                jdbc.update("""
                        UPDATE aw_task
                        SET state = 'RETRY_WAIT',
                            next_at = TIMESTAMPADD(SECOND, 2, UTC_TIMESTAMP(3))
                        WHERE id = ?
                        """, taskId);
                log.info("并发槽位已满，任务转入持久化等待队列 RETRY_WAIT: taskId={}", taskId);
                return null;
            }

            // 4. 槽位充足：递增 lease_version，绑定槽位，写入 aw_attempt
            jdbc.update("""
                    UPDATE aw_task
                    SET state = 'RUNNING',
                        lease_version = lease_version + 1,
                        lease_owner = ?,
                        lease_until = TIMESTAMPADD(SECOND, ?, UTC_TIMESTAMP(3))
                    WHERE id = ?
                    """, workerId, leaseDurationSec, taskId);

            Long newLeaseVersion = jdbc.queryForObject(
                    "SELECT lease_version FROM aw_task WHERE id = ?", Long.class, taskId);

            bindSlot(globalScope, globalSlot, taskId, newLeaseVersion);
            if ("BENCHMARK".equals(h.mode())) {
                bindSlot("RUN:" + h.runId(), runSlot, taskId, newLeaseVersion);
            }

            jdbc.update("""
                    INSERT INTO aw_attempt (task_id, lease_version, worker_id, state)
                    VALUES (?, ?, ?, 'RUNNING')
                    """, taskId, newLeaseVersion, workerId);

            return new ClaimedTask(taskId, h.mode(), h.sessionId(), h.runId(), newLeaseVersion,
                    buildEngineRequest(h, newLeaseVersion, ownerId));
        });
    }

    /**
     * 独立线程定时心跳续租：必须匹配 taskId、RUNNING、owner、leaseVersion 且旧租约尚未过期
     */
    public boolean renewLease(ClaimedTask claimed, String workerId) {
        int updated = jdbc.update("""
                UPDATE aw_task
                SET lease_until = TIMESTAMPADD(SECOND, ?, UTC_TIMESTAMP(3))
                WHERE id = ?
                  AND state = 'RUNNING'
                  AND lease_version = ?
                  AND lease_owner = ?
                  AND lease_until > UTC_TIMESTAMP(3)
                """, leaseDurationSec, claimed.taskId(), claimed.leaseVersion(), workerId);
        if (updated > 0) {
            log.debug("租约续期成功: taskId={}, v={}, worker={}", claimed.taskId(), claimed.leaseVersion(), workerId);
            return true;
        }
        log.warn("租约续期失败（已过期或被取消/接管）: taskId={}, v={}, worker={}",
                claimed.taskId(), claimed.leaseVersion(), workerId);
        return false;
    }

    public void appendEvent(ClaimedTask claimed, String workerId, EngineEvent event) {
        txTemplate.executeWithoutResult(status -> {
            var existing = jdbc.queryForList("""
                    SELECT payload FROM aw_event
                    WHERE task_id = ? AND lease_version = ? AND engine_seq = ?
                    """, String.class, claimed.taskId(), claimed.leaseVersion(), event.seq());
            if (!existing.isEmpty()) return;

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

            Long eventNo = jdbc.queryForObject("SELECT last_event FROM aw_task WHERE id = ?", Long.class, claimed.taskId());
            jdbc.update("""
                    INSERT INTO aw_event (task_id, event_no, lease_version, engine_seq, kind, payload)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, claimed.taskId(), eventNo, claimed.leaseVersion(), event.seq(), event.type(), toJson(event.raw()));
        });
    }

    public boolean finish(ClaimedTask claimed, String workerId, TaskResult result) {
        return Boolean.TRUE.equals(txTemplate.execute(status -> {
            if ("CHAT".equals(claimed.mode())) {
                jdbc.queryForList("SELECT id FROM aw_session WHERE id = ? FOR UPDATE", claimed.sessionId());
            } else {
                jdbc.queryForList("SELECT id FROM aw_run WHERE id = ? FOR UPDATE", claimed.runId());
            }

            String targetState = result.outcome().name();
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

            // 仅释放属于当前 taskId + leaseVersion 的槽位，绝不误释放新接管者的槽位！
            releaseSlots(claimed.taskId(), claimed.leaseVersion());

            Long finalEventNo = jdbc.queryForObject("SELECT last_event FROM aw_task WHERE id = ?", Long.class, claimed.taskId());

            jdbc.update("""
                    UPDATE aw_attempt
                    SET state = ?, ended_at = UTC_TIMESTAMP(3), reason = ?
                    WHERE task_id = ? AND lease_version = ?
                    """, targetState, result.reason(), claimed.taskId(), claimed.leaseVersion());

            Map<String, Object> detail = new LinkedHashMap<>();
            if (result.evidenceRound() != null) detail.put("evidenceRound", result.evidenceRound());
            if (result.reason() != null) detail.put("reason", result.reason());

            jdbc.update("""
                    INSERT INTO aw_result (task_id, lease_version, outcome, answer, detail)
                    VALUES (?, ?, ?, ?, ?)
                    """, claimed.taskId(), claimed.leaseVersion(), targetState, result.answer(), toJson(detail));

            EngineEvent term = result.terminalEvent();
            jdbc.update("""
                    INSERT INTO aw_event (task_id, event_no, lease_version, engine_seq, kind, payload)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    claimed.taskId(), finalEventNo, claimed.leaseVersion(),
                    term != null ? term.seq() : null,
                    term != null ? term.type() : targetState.toLowerCase(),
                    toJson(term != null ? term.raw() : detail));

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

                jdbc.update("""
                        UPDATE aw_session
                        SET revision = revision + 1,
                            active_task_id = CASE WHEN active_task_id = ? THEN NULL ELSE active_task_id END
                        WHERE id = ?
                        """, claimed.taskId(), claimed.sessionId());
            } else {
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

    public void markInterrupted(ClaimedTask claimed, String workerId, String reason) {
        txTemplate.executeWithoutResult(status -> {
            if ("CHAT".equals(claimed.mode())) {
                jdbc.queryForList("SELECT id FROM aw_session WHERE id = ? FOR UPDATE", claimed.sessionId());
            } else {
                jdbc.queryForList("SELECT id FROM aw_run WHERE id = ? FOR UPDATE", claimed.runId());
            }
            String shortReason = reason != null && reason.length() > 120 ? reason.substring(0, 120) : reason;
            int updated = jdbc.update("""
                    UPDATE aw_task
                    SET state = 'RETRY_WAIT',
                        lease_owner = NULL,
                        lease_until = NULL,
                        next_at = TIMESTAMPADD(SECOND, 5, UTC_TIMESTAMP(3))
                    WHERE id = ? AND state = 'RUNNING' AND lease_version = ? AND lease_owner = ?
                    """, claimed.taskId(), claimed.leaseVersion(), workerId);
            if (updated > 0) {
                releaseSlots(claimed.taskId(), claimed.leaseVersion());
                jdbc.update("""
                        UPDATE aw_attempt
                        SET state = 'INTERRUPTED', ended_at = UTC_TIMESTAMP(3), reason = ?
                        WHERE task_id = ? AND lease_version = ?
                        """, shortReason, claimed.taskId(), claimed.leaseVersion());
            }
        });
    }

    private Integer findFreeSlotForUpdate(String scopeId) {
        var slots = jdbc.queryForList("""
                SELECT slot_no FROM aw_slot
                WHERE scope_id = ? AND task_id IS NULL
                ORDER BY slot_no ASC LIMIT 1
                FOR UPDATE
                """, Integer.class, scopeId);
        return slots.isEmpty() ? null : slots.getFirst();
    }

    private void bindSlot(String scopeId, int slotNo, long taskId, long leaseVersion) {
        jdbc.update("""
                UPDATE aw_slot
                SET task_id = ?, lease_version = ?, updated_at = UTC_TIMESTAMP(3)
                WHERE scope_id = ? AND slot_no = ?
                """, taskId, leaseVersion, scopeId, slotNo);
    }

    private void releaseSlots(long taskId, long leaseVersion) {
        jdbc.update("""
                UPDATE aw_slot
                SET task_id = NULL, lease_version = NULL, updated_at = UTC_TIMESTAMP(3)
                WHERE task_id = ? AND lease_version = ?
                """, taskId, leaseVersion);
    }

    private TaskRequest buildEngineRequest(TaskHeader h, long leaseVersion, long ownerId) {
        try {
            StoredTaskInput in = objectMapper.readValue(h.inputJson(), StoredTaskInput.class);
            TaskRequest.RuntimeConfigPayload runtimeCfg = runtimeSettingsService.resolveForExecution(
                    ownerId, in.executionStyle(), in.mainEndpointId(), in.subEndpointIds()
            );
            if (runtimeCfg != null && "CHAT".equals(h.mode()) && h.sessionId() != null) {
                boolean switched = detectModelSwitchInSession(h.sessionId(), h.id(), in);
                runtimeCfg = runtimeCfg.withModelSwitched(switched);
            }
            return new TaskRequest(
                    1, String.valueOf(h.id()), leaseVersion, h.mode(), in.question(),
                    in.history() == null ? List.of() : in.history(),
                    in.attachments() == null ? List.of() : in.attachments(),
                    in.profileId() == null ? "demo-v1" : in.profileId(),
                    in.strategyId() == null ? "default-v1" : in.strategyId(),
                    in.allowedTools() == null ? List.of() : in.allowedTools(),
                    in.maxRounds() == null ? 4 : in.maxRounds(),
                    in.maxSteps() == null ? 8 : in.maxSteps(),
                    in.timeoutSec() == null ? 120 : in.timeoutSec(),
                    runtimeCfg
            );
        } catch (Exception e) {
            throw new IllegalStateException("解析 aw_task.input_json 失败: taskId=" + h.id(), e);
        }
    }

    private boolean detectModelSwitchInSession(long sessionId, long currentTaskId, StoredTaskInput cur) {
        var prevJsonList = jdbc.queryForList("""
                SELECT input_json
                FROM aw_task
                WHERE session_id = ? AND id < ?
                ORDER BY id DESC
                LIMIT 1
                """, String.class, sessionId, currentTaskId);
        if (prevJsonList.isEmpty()) {
            return false;
        }
        try {
            StoredTaskInput prev = objectMapper.readValue(prevJsonList.getFirst(), StoredTaskInput.class);
            String curStyle = cur.executionStyle() == null ? "ORCHESTRA" : cur.executionStyle();
            String prevStyle = prev.executionStyle() == null ? "ORCHESTRA" : prev.executionStyle();
            return !Objects.equals(cur.mainEndpointId(), prev.mainEndpointId())
                    || !curStyle.equalsIgnoreCase(prevStyle);
        } catch (Exception ignored) {
            return false;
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
