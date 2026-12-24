package io.agentweave.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

@Component
@Profile("worker")
public class LeaseReaper {

    private static final Logger log = LoggerFactory.getLogger(LeaseReaper.class);
    private static final int MAX_ATTEMPTS = 5;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;

    public LeaseReaper(JdbcTemplate jdbc, TransactionTemplate txTemplate) {
        this.jdbc = jdbc;
        this.txTemplate = txTemplate;
    }

    /**
     * 1. 崩溃恢复：扫描租约过期的 RUNNING 任务，按固定锁顺序复查后关闭旧 attempt 为 EXPIRED、释放槽位、置 RETRY_WAIT
     */
    @Scheduled(fixedDelay = 2000)
    public void reapExpiredLeases() {
        List<Long> expiredIds = jdbc.queryForList("""
                SELECT id FROM aw_task
                WHERE state = 'RUNNING' AND lease_until <= UTC_TIMESTAMP(3)
                ORDER BY lease_until, id
                LIMIT 20
                """, Long.class);

        for (Long taskId : expiredIds) {
            reapSingleTask(taskId);
        }
    }

    /**
     * 2. 到期重新派发：将 RETRY_WAIT 且已到期的任务转为 PENDING、dispatch_no + 1 并新建 aw_outbox（同事务完成）
     */
    @Scheduled(fixedDelay = 1500)
    public void redispatchDueTasks() {
        List<Long> dueIds = jdbc.queryForList("""
                SELECT id FROM aw_task
                WHERE state = 'RETRY_WAIT' AND next_at <= UTC_TIMESTAMP(3)
                ORDER BY next_at, id
                LIMIT 20
                """, Long.class);

        for (Long taskId : dueIds) {
            redispatchSingleTask(taskId);
        }
    }

    private void reapSingleTask(long taskId) {
        txTemplate.executeWithoutResult(status -> {
            var meta = jdbc.query(
                    "SELECT mode, session_id, run_id FROM aw_task WHERE id = ?",
                    (rs, i) -> new Object[]{rs.getString("mode"), (Long) rs.getObject("session_id"), (Long) rs.getObject("run_id")},
                    taskId);
            if (meta.isEmpty()) return;

            String mode = (String) meta.getFirst()[0];
            Long sessionId = (Long) meta.getFirst()[1];
            Long runId = (Long) meta.getFirst()[2];

            // 先锁父表防死锁
            if ("CHAT".equals(mode)) {
                jdbc.queryForList("SELECT id FROM aw_session WHERE id = ? FOR UPDATE", sessionId);
            } else {
                jdbc.queryForList("SELECT id FROM aw_run WHERE id = ? FOR UPDATE", runId);
            }

            // 加锁复查该任务确实仍处于 RUNNING 且租约已过期
            var rows = jdbc.query("""
                    SELECT lease_version, lease_owner
                    FROM aw_task
                    WHERE id = ? AND state = 'RUNNING' AND lease_until <= UTC_TIMESTAMP(3)
                    FOR UPDATE
                    """,
                    (rs, i) -> new Object[]{rs.getLong("lease_version"), rs.getString("lease_owner")},
                    taskId);

            if (rows.isEmpty()) return;
            long expiredVersion = (Long) rows.getFirst()[0];
            String deadOwner = (String) rows.getFirst()[1];

            jdbc.update("""
                    UPDATE aw_task
                    SET state = 'RETRY_WAIT',
                        lease_owner = NULL,
                        lease_until = NULL,
                        next_at = TIMESTAMPADD(SECOND, 1, UTC_TIMESTAMP(3))
                    WHERE id = ?
                    """, taskId);

            // 仅释放该过期版本占用的槽位
            jdbc.update("""
                    UPDATE aw_slot
                    SET task_id = NULL, lease_version = NULL, updated_at = UTC_TIMESTAMP(3)
                    WHERE task_id = ? AND lease_version = ?
                    """, taskId, expiredVersion);

            jdbc.update("""
                    UPDATE aw_attempt
                    SET state = 'EXPIRED', ended_at = UTC_TIMESTAMP(3), reason = 'LEASE_EXPIRED'
                    WHERE task_id = ? AND lease_version = ?
                    """, taskId, expiredVersion);

            log.warn("检测到 Worker [{}] 租约过期! 已回收槽位并将任务置为 RETRY_WAIT: taskId={}, expiredVersion={}",
                    deadOwner, taskId, expiredVersion);
        });
    }

    private void redispatchSingleTask(long taskId) {
        txTemplate.executeWithoutResult(status -> {
            var meta = jdbc.query(
                    "SELECT mode, session_id, run_id FROM aw_task WHERE id = ?",
                    (rs, i) -> new Object[]{rs.getString("mode"), (Long) rs.getObject("session_id"), (Long) rs.getObject("run_id")},
                    taskId);
            if (meta.isEmpty()) return;

            String mode = (String) meta.getFirst()[0];
            Long sessionId = (Long) meta.getFirst()[1];
            Long runId = (Long) meta.getFirst()[2];

            if ("CHAT".equals(mode)) {
                jdbc.queryForList("SELECT id FROM aw_session WHERE id = ? FOR UPDATE", sessionId);
            } else {
                var runStates = jdbc.queryForList("SELECT state FROM aw_run WHERE id = ? FOR UPDATE", String.class, runId);
                if (runStates.isEmpty() || !"ACTIVE".equals(runStates.getFirst())) {
                    return; // 批次处于暂停或取消态，跳过重派发
                }
            }

            var tasks = jdbc.queryForList("""
                    SELECT dispatch_no FROM aw_task
                    WHERE id = ? AND state = 'RETRY_WAIT' AND next_at <= UTC_TIMESTAMP(3)
                    FOR UPDATE
                    """, Integer.class, taskId);
            if (tasks.isEmpty()) return;

            // 检查历史尝试预算，防止无限崩溃重试
            Integer attempts = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM aw_attempt WHERE task_id = ?", Integer.class, taskId);
            if (attempts != null && attempts >= MAX_ATTEMPTS) {
                jdbc.update("UPDATE aw_task SET state = 'FAILED' WHERE id = ?", taskId);
                if ("CHAT".equals(mode)) {
                    jdbc.update("""
                            UPDATE aw_session
                            SET active_task_id = CASE WHEN active_task_id = ? THEN NULL ELSE active_task_id END
                            WHERE id = ?
                            """, taskId, sessionId);
                }
                log.error("任务超过最大尝试预算 ({}), 标记为 FAILED: taskId={}", MAX_ATTEMPTS, taskId);
                return;
            }

            // 若槽位当前仍然全满，顺延 2 秒再探测，避免产生无谓的 MQ 消息空转
            String globalScope = "CHAT".equals(mode) ? "CHAT:GLOBAL" : "BENCHMARK:GLOBAL";
            Integer freeGlobal = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM aw_slot WHERE scope_id = ? AND task_id IS NULL", Integer.class, globalScope);
            Integer freeRun = "BENCHMARK".equals(mode)
                    ? jdbc.queryForObject("SELECT COUNT(*) FROM aw_slot WHERE scope_id = ? AND task_id IS NULL", Integer.class, "RUN:" + runId)
                    : 1;

            if (freeGlobal == null || freeGlobal == 0 || freeRun == null || freeRun == 0) {
                jdbc.update("UPDATE aw_task SET next_at = TIMESTAMPADD(SECOND, 2, UTC_TIMESTAMP(3)) WHERE id = ?", taskId);
                return;
            }

            // 三动作同事务：转 PENDING + dispatch_no 加 1 + 新建 Outbox（注意此时 lease_version 不变！）
            jdbc.update("""
                    UPDATE aw_task
                    SET state = 'PENDING', dispatch_no = dispatch_no + 1
                    WHERE id = ?
                    """, taskId);

            Integer newDispatchNo = jdbc.queryForObject(
                    "SELECT dispatch_no FROM aw_task WHERE id = ?", Integer.class, taskId);

            jdbc.update("""
                    INSERT INTO aw_outbox (task_id, dispatch_no, state)
                    VALUES (?, ?, 'NEW')
                    """, taskId, newDispatchNo);

            log.info("任务恢复就绪，已递增派发号重新入队: taskId={}, newDispatchNo={}", taskId, newDispatchNo);
        });
    }
}