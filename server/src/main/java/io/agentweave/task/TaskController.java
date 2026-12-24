package io.agentweave.task;

import io.agentweave.common.ResourceNotFoundException;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Set;

@RestController
@Profile("api")
@RequestMapping("/api/v1/tasks")
public class TaskController {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;

    public TaskController(JdbcTemplate jdbc, TransactionTemplate txTemplate) {
        this.jdbc = jdbc;
        this.txTemplate = txTemplate;
    }

    public record TaskView(
            long taskId,
            String mode,
            Long sessionId,
            Long runId,
            String externalId,
            String state,
            int dispatchNo,
            long leaseVersion,
            long lastEvent,
            String outcome,
            String answer
    ) {}

    @GetMapping("/{id}")
    public TaskView getTask(
            @RequestHeader(value = "X-User-Id", defaultValue = "1") long ownerId,
            @PathVariable("id") long taskId
    ) {
        var rows = jdbc.query("""
                SELECT t.id, t.mode, t.session_id, t.run_id, t.external_id,
                       t.state, t.dispatch_no, t.lease_version, t.last_event,
                       r.outcome, r.answer
                FROM aw_task t
                LEFT JOIN aw_session s ON t.session_id = s.id
                LEFT JOIN aw_run b ON t.run_id = b.id
                LEFT JOIN aw_result r ON r.task_id = t.id
                WHERE t.id = ?
                  AND ((t.mode = 'CHAT' AND s.owner_id = ?)
                    OR (t.mode = 'BENCHMARK' AND b.owner_id = ?))
                """,
                (rs, i) -> new TaskView(
                        rs.getLong("id"),
                        rs.getString("mode"),
                        (Long) rs.getObject("session_id"),
                        (Long) rs.getObject("run_id"),
                        rs.getString("external_id"),
                        rs.getString("state"),
                        rs.getInt("dispatch_no"),
                        rs.getLong("lease_version"),
                        rs.getLong("last_event"),
                        rs.getString("outcome"),
                        rs.getString("answer")
                ),
                taskId, ownerId, ownerId);

        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("任务不存在或无权访问: " + taskId);
        }
        return rows.getFirst();
    }

    @PostMapping("/{id}/cancel")
    public Map<String, Object> cancelTask(
            @RequestHeader(value = "X-User-Id", defaultValue = "1") long ownerId,
            @PathVariable("id") long taskId
    ) {
        return txTemplate.execute(status -> {
            var rows = jdbc.query("""
                SELECT t.id, t.mode, t.session_id, t.run_id, t.state, t.lease_version
                FROM aw_task t
                LEFT JOIN aw_session s ON t.session_id = s.id
                LEFT JOIN aw_run b ON t.run_id = b.id
                WHERE t.id = ?
                  AND ((t.mode = 'CHAT' AND s.owner_id = ?)
                    OR (t.mode = 'BENCHMARK' AND b.owner_id = ?))
                """,
                    (rs, i) -> new Object[]{
                            rs.getString("mode"),
                            (Long) rs.getObject("session_id"),
                            (Long) rs.getObject("run_id"),
                            rs.getString("state"),
                            rs.getLong("lease_version")
                    }, taskId, ownerId, ownerId);

            if (rows.isEmpty()) {
                throw new ResourceNotFoundException("任务不存在或无权取消: " + taskId);
            }
            String mode = (String) rows.getFirst()[0];
            Long sessionId = (Long) rows.getFirst()[1];
            Long runId = (Long) rows.getFirst()[2];

            // 1. 严格按父 -> 子顺序加锁
            if ("CHAT".equals(mode)) {
                jdbc.queryForList("SELECT id FROM aw_session WHERE id = ? FOR UPDATE", sessionId);
            } else {
                jdbc.queryForList("SELECT id FROM aw_run WHERE id = ? FOR UPDATE", runId);
            }

            String curState = jdbc.queryForObject("SELECT state FROM aw_task WHERE id = ? FOR UPDATE", String.class, taskId);
            if (Set.of("COMPLETED", "ABSTAINED", "FAILED", "CANCELLED").contains(curState)) {
                // 已处于终态则幂等返回，绝不覆盖已有结果
                return Map.of("taskId", taskId, "state", curState);
            }

            // 2. 置为 CANCELLED 并递增 lease_version 使在途执行令牌立刻失效！
            jdbc.update("""
                UPDATE aw_task
                SET state = 'CANCELLED',
                    lease_version = lease_version + 1,
                    lease_owner = NULL,
                    lease_until = NULL,
                    last_event = last_event + 1
                WHERE id = ?
                """, taskId);

            // 3. 释放占用的槽位、关闭在途 attempt、写 cancelled 终态事件、释放会话在途锁
            jdbc.update("UPDATE aw_slot SET task_id = NULL, lease_version = NULL WHERE task_id = ?", taskId);
            jdbc.update("""
                UPDATE aw_attempt SET state = 'CANCELLED', ended_at = UTC_TIMESTAMP(3), reason = 'USER_CANCELLED'
                WHERE task_id = ? AND state = 'RUNNING'
                """, taskId);

            Long evNo = jdbc.queryForObject("SELECT last_event FROM aw_task WHERE id = ?", Long.class, taskId);
            Long lv = jdbc.queryForObject("SELECT lease_version FROM aw_task WHERE id = ?", Long.class, taskId);
            jdbc.update("""
                INSERT INTO aw_event (task_id, event_no, lease_version, kind, payload)
                VALUES (?, ?, ?, 'cancelled', JSON_OBJECT('reason', 'USER_CANCELLED'))
                """, taskId, evNo, lv);

            if ("CHAT".equals(mode)) {
                jdbc.update("""
                    UPDATE aw_session
                    SET active_task_id = CASE WHEN active_task_id = ? THEN NULL ELSE active_task_id END
                    WHERE id = ?
                    """, taskId, sessionId);
            }
            return Map.of("taskId", taskId, "state", "CANCELLED");
        });
    }
}
