package io.agentweave.task;

import io.agentweave.common.ResourceNotFoundException;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("api")
@RequestMapping("/api/v1/tasks")
public class TaskController {

    private final JdbcTemplate jdbc;

    public TaskController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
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
}