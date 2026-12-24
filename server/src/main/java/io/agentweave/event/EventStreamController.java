package io.agentweave.event;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import io.agentweave.common.ResourceNotFoundException;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@Profile("api")
@RequestMapping("/api/v1/tasks")
public class EventStreamController {

    private static final Set<String> TERMINAL_STATES = Set.of("COMPLETED", "ABSTAINED", "FAILED", "CANCELLED");
    private static final long HEARTBEAT_NANOS = 15_000_000_000L; // 15 秒心跳

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper = new ObjectMapper();
    // Java 21 虚拟线程执行器：承载高并发 SSE 游标拉取，不阻塞 Tomcat 请求线程
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public EventStreamController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private record EventRow(long eventNo, long leaseVersion, String kind, String payloadJson) {}
    private record TaskProgress(String state, long lastEvent) {}

    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(
            @PathVariable("id") long taskId,
            @RequestHeader(value = "X-User-Id", required = false) Long headerUserId,
            @RequestParam(value = "userId", defaultValue = "1") long paramUserId,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventIdHeader,
            @RequestParam(value = "after", defaultValue = "0") long afterParam
    ) {
        long ownerId = (headerUserId != null) ? headerUserId : paramUserId;

        // 1. 建立流之前先严格校验任务归属权（越权直接返回 404）
        Integer authorized = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM aw_task t
                LEFT JOIN aw_session s ON t.session_id = s.id
                LEFT JOIN aw_run b ON t.run_id = b.id
                WHERE t.id = ?
                  AND ((t.mode = 'CHAT' AND s.owner_id = ?)
                    OR (t.mode = 'BENCHMARK' AND b.owner_id = ?))
                """, Integer.class, taskId, ownerId, ownerId);

        if (authorized == null || authorized == 0) {
            throw new ResourceNotFoundException("任务不存在或无权订阅: " + taskId);
        }

        // 2. 解析断线续传游标：优先取标准 Last-Event-ID 请求头，其次取 ?after= 参数
        long initialCursor = parseCursor(lastEventIdHeader, afterParam);

        SseEmitter emitter = new SseEmitter(300_000L);
        AtomicBoolean active = new AtomicBoolean(true);
        emitter.onCompletion(() -> active.set(false));
        emitter.onTimeout(() -> {
            active.set(false);
            emitter.complete();
        });
        emitter.onError(e -> active.set(false));

        // 3. 交由 Java 21 虚拟线程增量推送，终态补齐后自动关闭
        virtualExecutor.submit(() -> pollAndPush(taskId, initialCursor, emitter, active));
        return emitter;
    }

    private void pollAndPush(long taskId, long startCursor, SseEmitter emitter, AtomicBoolean active) {
        long cursor = startCursor;
        long lastSentNanos = System.nanoTime();

        try {
            while (active.get()) {
                List<EventRow> batch = jdbc.query("""
                        SELECT event_no, lease_version, kind, payload
                        FROM aw_event
                        WHERE task_id = ? AND event_no > ?
                        ORDER BY event_no ASC
                        LIMIT 50
                        """,
                        (rs, i) -> new EventRow(
                                rs.getLong("event_no"),
                                rs.getLong("lease_version"),
                                rs.getString("kind"),
                                rs.getString("payload")),
                        taskId, cursor);

                for (EventRow row : batch) {
                    String json = formatPublicEvent(taskId, row);
                    emitter.send(SseEmitter.event()
                            .id(String.valueOf(row.eventNo()))
                            .data(json, MediaType.APPLICATION_JSON));
                    cursor = row.eventNo();
                    lastSentNanos = System.nanoTime();
                }

                // 查询任务当前状态：若已进入终态且所有已提交事件均已推完，立即优雅结束本次订阅
                var states = jdbc.query(
                        "SELECT state, last_event FROM aw_task WHERE id = ?",
                        (rs, i) -> new TaskProgress(rs.getString("state"), rs.getLong("last_event")),
                        taskId);

                if (states.isEmpty()) {
                    emitter.complete();
                    return;
                }
                TaskProgress progress = states.getFirst();
                if (TERMINAL_STATES.contains(progress.state()) && cursor >= progress.lastEvent()) {
                    emitter.complete();
                    return;
                }

                // 每 15 秒空闲发送一次 SSE 注释心跳保活
                if (System.nanoTime() - lastSentNanos >= HEARTBEAT_NANOS) {
                    emitter.send(SseEmitter.event().comment("hb"));
                    lastSentNanos = System.nanoTime();
                }

                Thread.sleep(200);
            }
        } catch (IOException clientClosed) {
            // 浏览器主动关闭标签页或断开连接，静默退出
            active.set(false);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            if (active.get()) {
                emitter.completeWithError(ex);
            }
        }
    }

    private String formatPublicEvent(long taskId, EventRow row) throws Exception {
        Map<String, Object> raw = objectMapper.readValue(row.payloadJson(), new TypeReference<>() {});
        // 脱敏输出：只暴露步骤展示所需的公开字段，不含内部密钥或服务器路径
        Map<String, Object> safe = new LinkedHashMap<>();
        safe.put("taskId", taskId);
        safe.put("eventNo", row.eventNo());
        safe.put("leaseVersion", row.leaseVersion());
        safe.put("kind", row.kind());
        for (String allowedKey : List.of("round", "step", "model", "tool", "output", "answer", "reason", "failures", "evidenceRound")) {
            if (raw.containsKey(allowedKey) && raw.get(allowedKey) != null) {
                safe.put(allowedKey, raw.get(allowedKey));
            }
        }
        return objectMapper.writeValueAsString(safe);
    }

    private long parseCursor(String lastEventId, long afterParam) {
        long fromHeader = 0L;
        if (lastEventId != null && !lastEventId.isBlank()) {
            try {
                fromHeader = Long.parseLong(lastEventId.trim());
            } catch (NumberFormatException ignored) {}
        }
        return Math.max(0L, Math.max(fromHeader, afterParam));
    }
}