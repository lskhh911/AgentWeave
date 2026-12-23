package io.agentweave.benchmark;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Locale;

@Service
@Profile("worker")
public class ScoreService {

    private static final Logger log = LoggerFactory.getLogger(ScoreService.class);
    private final JdbcTemplate jdbc;

    public ScoreService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private record PendingScore(long taskId, String expected, String actualAnswer) {}

    public void scoreTaskIfReady(long taskId) {
        var rows = jdbc.query("""
                SELECT s.task_id, s.expected, r.answer
                FROM aw_score s
                JOIN aw_result r ON r.task_id = s.task_id
                WHERE s.task_id = ? AND s.state = 'READY'
                """,
                (rs, i) -> new PendingScore(
                        rs.getLong("task_id"),
                        rs.getString("expected"),
                        rs.getString("answer")),
                taskId);

        if (rows.isEmpty()) return;
        applyScore(rows.getFirst());
    }

    /**
     * 定时兜底补评：若 Worker 在 finish 提交后、打分完成前崩溃，重启后自动补评分而不重跑题目
     */
    @Scheduled(fixedDelay = 5000)
    public void sweepReadyScores() {
        var ids = jdbc.queryForList(
                "SELECT task_id FROM aw_score WHERE state = 'READY' ORDER BY task_id LIMIT 20",
                Long.class);
        for (Long id : ids) {
            scoreTaskIfReady(id);
        }
    }

    private void applyScore(PendingScore item) {
        String normExpected = normalizeGaia(item.expected());
        String normActual = normalizeGaia(item.actualAnswer());
        int strict = normExpected.equals(normActual) ? 1 : 0;
        // 首版项目分与严格匹配对齐，后续可扩展可选语义复核策略
        int project = strict;

        int updated = jdbc.update("""
                UPDATE aw_score
                SET state = 'SCORED',
                        strict_score = ?,
                        project_score = ?,
                        audit_json = JSON_OBJECT('normalizedExpected', ?, 'normalizedActual', ?)
                WHERE task_id = ? AND state = 'READY'
                """, strict, project, normExpected, normActual, item.taskId());

        if (updated > 0) {
            log.info("评测打分完成: taskId={}, expected='{}', actual='{}', strictScore={}",
                    item.taskId(), item.expected(), item.actualAnswer(), strict);
        }
    }

    /**
     * GAIA 基础规范化：去首尾空白、统一小写、折叠连续空格、去除末尾句号
     */
    static String normalizeGaia(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (s.endsWith(".") || s.endsWith("。")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }
}