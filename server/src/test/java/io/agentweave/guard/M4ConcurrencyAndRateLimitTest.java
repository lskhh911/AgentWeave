package io.agentweave.guard;

import io.agentweave.engine.EngineEvent;
import io.agentweave.engine.TaskResult;
import io.agentweave.task.ResultWriter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("api")
class M4ConcurrencyAndRateLimitTest {

    @Autowired
    private RedisRateLimiter rateLimiter;

    @Autowired
    private ResultWriter resultWriter;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void luaScriptShouldAllowTwoThenRejectThirdWithinWindow() throws InterruptedException {
        String key = "test-pool:" + UUID.randomUUID();
        // 1.2 秒窗口内限额 2 次：预期依次为 放行、放行、拒绝！
        assertTrue(rateLimiter.tryAcquire(key, 2, 1200).allowed());
        assertTrue(rateLimiter.tryAcquire(key, 2, 1200).allowed());

        var third = rateLimiter.tryAcquire(key, 2, 1200);
        assertFalse(third.allowed());
        assertTrue(third.remainingTtlMs() > 0);

        // 等待窗口过期后自动恢复放行
        Thread.sleep(1250);
        assertTrue(rateLimiter.tryAcquire(key, 2, 1200).allowed());
    }

    @Test
    void staleWorkerWriteShouldBeRejectedAfterTakeover() {
        // 1. 准备一个会话与任务
        jdbc.update("INSERT INTO aw_session (owner_id, title) VALUES (1, 'fencing-test')");
        Long sid = jdbc.queryForObject("SELECT MAX(id) FROM aw_session", Long.class);
        jdbc.update("""
                INSERT INTO aw_task (mode, session_id, external_id, input_json, state, dispatch_no)
                VALUES ('CHAT', ?, ?, '{"question":"test"}', 'PENDING', 1)
                """, sid, UUID.randomUUID().toString());
        Long tid = jdbc.queryForObject("SELECT MAX(id) FROM aw_task", Long.class);

        // 2. Worker A 首次领取 (获得 lease_version = 1)
        ResultWriter.ClaimedTask claimA = resultWriter.tryClaim(tid, 1, "worker-A");
        assertNotNull(claimA);
        assertEquals(1L, claimA.leaseVersion());

        // 3. 模拟 Worker A 假死租约过期，被回收重派发后由 Worker B 接管 (升至 lease_version = 2)
        jdbc.update("UPDATE aw_slot SET task_id = NULL, lease_version = NULL WHERE task_id = ?", tid);
        jdbc.update("UPDATE aw_attempt SET state = 'EXPIRED' WHERE task_id = ? AND lease_version = 1", tid);
        jdbc.update("UPDATE aw_task SET state = 'PENDING', dispatch_no = 2, lease_owner = NULL, lease_until = NULL WHERE id = ?", tid);

        ResultWriter.ClaimedTask claimB = resultWriter.tryClaim(tid, 2, "worker-B");
        assertNotNull(claimB);
        assertEquals(2L, claimB.leaseVersion());

        // 4. 此时假死的旧 Worker A 突然醒过来试图拿着旧令牌 (v1) 交卷 —— 必须被一刀拒绝！
        EngineEvent fakeTerm = new EngineEvent(1, "completed", 1, null, null, null, null, "旧脏答案", null, null, 1, Map.of("answer", "旧脏答案"));
        TaskResult staleResult = new TaskResult(TaskResult.Outcome.COMPLETED, "旧脏答案", null, 1, fakeTerm);
        boolean acceptedStale = resultWriter.finish(claimA, "worker-A", staleResult);
        assertFalse(acceptedStale, "旧版本 Worker A 的迟到写入必须被拒绝");

        // 5. 合法的新 Worker B 拿着 v2 令牌交卷 —— 成功写入唯一真实结果！
        EngineEvent validTerm = new EngineEvent(1, "completed", 1, null, null, null, null, "新正确结果", null, null, 1, Map.of("answer", "新正确结果"));
        TaskResult validResult = new TaskResult(TaskResult.Outcome.COMPLETED, "新正确结果", null, 1, validTerm);
        boolean acceptedValid = resultWriter.finish(claimB, "worker-B", validResult);
        assertTrue(acceptedValid);

        String savedAnswer = jdbc.queryForObject("SELECT answer FROM aw_result WHERE task_id = ?", String.class, tid);
        assertEquals("新正确结果", savedAnswer);
    }
}