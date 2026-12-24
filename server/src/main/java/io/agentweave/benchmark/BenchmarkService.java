package io.agentweave.benchmark;

import tools.jackson.databind.ObjectMapper;
import io.agentweave.common.IdempotencyService;
import io.agentweave.common.ResourceNotFoundException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class BenchmarkService {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;
    private final IdempotencyService idempotency;
    private final DatasetImporter importer;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public BenchmarkService(JdbcTemplate jdbc, IdempotencyService idempotency,
                            DatasetImporter importer, TransactionTemplate txTemplate) {
        this.jdbc = jdbc;
        this.txTemplate = txTemplate;
        this.idempotency = idempotency;
        this.importer = importer;
    }

    public record CreateRunReq(
            String datasetId,
            List<String> taskIds,
            Integer level,
            String profileId,
            String strategyId,
            Integer maxConcurrency
    ) {}

    public record CreateRunResp(long runId, String datasetId, int totalTasks, String state) {}

    public record RunStatusResp(
            long runId,
            String datasetId,
            String state,
            int concurrencyLimit,
            int totalTasks,
            int scoredTasks,
            int abstainedTasks,
            int interruptedTasks,
            int strictCorrect,
            int projectCorrect,
            double coverage,
            Double accuracy // 尚未评分时为 null，绝不误算为 0%
    ) {}

    /**
     * 第 2 幕（Benchmark 分支）：写 aw_run -> 逐题写 aw_task (无答案) + aw_score (存答案) + aw_outbox
     */
    public CreateRunResp createRun(long ownerId, String idemKey, CreateRunReq req) {
        if (req.datasetId() == null || req.datasetId().isBlank()) {
            throw new IllegalArgumentException("datasetId 不能为空");
        }
        String profileId = (req.profileId() == null || req.profileId().isBlank()) ? "demo-v1" : req.profileId().trim();
        String strategyId = (req.strategyId() == null || req.strategyId().isBlank()) ? "gaia-v1" : req.strategyId().trim();
        int concurrency = (req.maxConcurrency() == null) ? 1 : req.maxConcurrency();
        if (concurrency < 1 || concurrency > 32) {
            throw new IllegalArgumentException("maxConcurrency 必须在 1~32 之间");
        }

        // 先在事务外加载并校验题集（避免文件磁盘 I/O 占用数据库事务时间！）
        DatasetImporter.LoadedDataset dataset = importer.loadAndFilter(
                req.datasetId().trim(), req.taskIds(), req.level());

        List<String> selectedIds = dataset.items().stream()
                .map(DatasetImporter.DatasetItem::externalId)
                .toList();

        Map<String, Object> norm = new LinkedHashMap<>();
        norm.put("datasetId", dataset.datasetId());
        norm.put("selectedIds", selectedIds);
        norm.put("profileId", profileId);
        norm.put("strategyId", strategyId);
        norm.put("maxConcurrency", concurrency);

        return idempotency.execute(ownerId, "POST:/api/v1/runs", idemKey, norm, CreateRunResp.class, () -> {
            // 1. 冻结实验快照写入 aw_run
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("datasetVersionHash", dataset.versionHash());
            snapshot.put("profileId", profileId);
            snapshot.put("strategyId", strategyId);
            snapshot.put("taskIds", selectedIds);

            KeyHolder runKh = new GeneratedKeyHolder();
            String snapshotJson = toJson(snapshot);
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("""
                        INSERT INTO aw_run (owner_id, dataset_id, snapshot, concurrency_limit, state)
                        VALUES (?, ?, ?, ?, 'ACTIVE')
                        """, Statement.RETURN_GENERATED_KEYS);
                ps.setLong(1, ownerId);
                ps.setString(2, dataset.datasetId());
                ps.setString(3, snapshotJson);
                ps.setInt(4, concurrency);
                return ps;
            }, runKh);
            long runId = runKh.getKey().longValue();

            // 为当前评测批次预建 concurrency 个共享并发槽位
            String runScope = "RUN:" + runId;
            for (int slotNo = 1; slotNo <= concurrency; slotNo++) {
                jdbc.update("INSERT INTO aw_slot (scope_id, slot_no) VALUES (?, ?)", runScope, slotNo);
            }

            // 2. 逐题拆分：题目进 aw_task，答案进 aw_score，通知进 aw_outbox
            for (DatasetImporter.DatasetItem item : dataset.items()) {
                Map<String, Object> taskInput = new LinkedHashMap<>();
                taskInput.put("question", item.question());
                taskInput.put("history", List.of());
                taskInput.put("attachments", item.fileName().isEmpty() ? List.of() : List.of(item.fileName()));
                taskInput.put("level", item.level());
                taskInput.put("profileId", profileId);
                taskInput.put("strategyId", strategyId);
                taskInput.put("allowedTools", List.of("sum"));
                taskInput.put("maxRounds", 4);
                taskInput.put("maxSteps", 8);
                taskInput.put("timeoutSec", 120);

                String inputJson = toJson(taskInput);
                KeyHolder taskKh = new GeneratedKeyHolder();
                jdbc.update(con -> {
                    PreparedStatement ps = con.prepareStatement("""
                            INSERT INTO aw_task (mode, run_id, external_id, input_json, state, dispatch_no)
                            VALUES ('BENCHMARK', ?, ?, ?, 'PENDING', 1)
                            """, Statement.RETURN_GENERATED_KEYS);
                    ps.setLong(1, runId);
                    ps.setString(2, item.externalId());
                    ps.setString(3, inputJson);
                    return ps;
                }, taskKh);
                long taskId = taskKh.getKey().longValue();

                // 标准答案物理隔离在 aw_score！
                jdbc.update("""
                        INSERT INTO aw_score (task_id, expected, state)
                        VALUES (?, ?, 'WAITING')
                        """, taskId, item.expectedAnswer());

                jdbc.update("""
                        INSERT INTO aw_outbox (task_id, dispatch_no, state)
                        VALUES (?, 1, 'NEW')
                        """, taskId);
            }

            return new CreateRunResp(runId, dataset.datasetId(), dataset.items().size(), "ACTIVE");
        });
    }

    /**
     * 查询批次汇总指标（严格遵守第 6.1 与 12.3 节统计口径）
     */
    public RunStatusResp getRunStatus(long ownerId, long runId) {
        var runs = jdbc.query("""
                SELECT id, dataset_id, state, concurrency_limit
                FROM aw_run
                WHERE id = ? AND owner_id = ?
                """,
                (rs, i) -> new RunHeader(
                        rs.getLong("id"),
                        rs.getString("dataset_id"),
                        rs.getString("state"),
                        rs.getInt("concurrency_limit")),
                runId, ownerId);

        if (runs.isEmpty()) {
            throw new ResourceNotFoundException("评测批次不存在或无权访问: " + runId);
        }
        RunHeader header = runs.getFirst();

        return jdbc.queryForObject("""
                SELECT
                  COUNT(*) AS total_tasks,
                  COALESCE(SUM(CASE WHEN s.state = 'SCORED' THEN 1 ELSE 0 END), 0) AS scored_tasks,
                  COALESCE(SUM(CASE WHEN t.state = 'ABSTAINED' THEN 1 ELSE 0 END), 0) AS abstained_tasks,
                  COALESCE(SUM(CASE WHEN t.state IN ('RETRY_WAIT', 'FAILED') THEN 1 ELSE 0 END), 0) AS interrupted_tasks,
                  COALESCE(SUM(CASE WHEN s.state = 'SCORED' THEN COALESCE(s.strict_score, 0) ELSE 0 END), 0) AS strict_correct,
                  COALESCE(SUM(CASE WHEN s.state = 'SCORED' THEN COALESCE(s.project_score, 0) ELSE 0 END), 0) AS project_correct
                FROM aw_task t
                JOIN aw_score s ON s.task_id = t.id
                WHERE t.run_id = ?
                """,
                (rs, i) -> {
                    int total = rs.getInt("total_tasks");
                    int scored = rs.getInt("scored_tasks");
                    int abstained = rs.getInt("abstained_tasks");
                    int interrupted = rs.getInt("interrupted_tasks");
                    int strictCorrect = rs.getInt("strict_correct");
                    int projectCorrect = rs.getInt("project_correct");
                    double coverage = total == 0 ? 0.0 : (double) scored / total;
                    Double accuracy = scored == 0 ? null : (double) projectCorrect / scored;
                    return new RunStatusResp(
                            header.id(), header.datasetId(), header.state(), header.concurrencyLimit(),
                            total, scored, abstained, interrupted,
                            strictCorrect, projectCorrect, coverage, accuracy
                    );
                }, runId);
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private record RunHeader(long id, String datasetId, String state, int concurrencyLimit) {}

    public record RunTaskItem(
            long taskId,
            String externalId,
            String state,
            long leaseVersion,
            String answer,
            String scoreState,
            Integer strictScore,
            Integer projectScore
    ) {}

    public List<RunTaskItem> listRunTasks(long ownerId, long runId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM aw_run WHERE id = ? AND owner_id = ?",
                Integer.class, runId, ownerId);
        if (count == null || count == 0) {
            throw new ResourceNotFoundException("评测批次不存在或无权访问: " + runId);
        }
        return jdbc.query("""
            SELECT t.id, t.external_id, t.state, t.lease_version,
                   r.answer, s.state AS score_state, s.strict_score, s.project_score
            FROM aw_task t
            JOIN aw_score s ON s.task_id = t.id
            LEFT JOIN aw_result r ON r.task_id = t.id
            WHERE t.run_id = ?
            ORDER BY t.id ASC
            """,
                (rs, i) -> new RunTaskItem(
                        rs.getLong("id"),
                        rs.getString("external_id"),
                        rs.getString("state"),
                        rs.getLong("lease_version"),
                        rs.getString("answer"),
                        rs.getString("score_state"),
                        (Integer) rs.getObject("strict_score"),
                        (Integer) rs.getObject("project_score")),
                runId);
    }

    public Map<String, Object> controlRun(long ownerId, long runId, String action) {
        return txTemplate.execute(status -> {
            var states = jdbc.queryForList(
                    "SELECT state FROM aw_run WHERE id = ? AND owner_id = ? FOR UPDATE",
                    String.class, runId, ownerId);
            if (states.isEmpty()) {
                throw new ResourceNotFoundException("评测批次不存在或无权操作: " + runId);
            }
            String cur = states.getFirst();

            switch (action) {
                case "PAUSE" -> {
                    if ("ACTIVE".equals(cur)) {
                        jdbc.update("UPDATE aw_run SET state = 'PAUSED' WHERE id = ?", runId);
                        cur = "PAUSED";
                    }
                }
                case "RESUME" -> {
                    // 人工取消的批次禁止复活；仅恢复 PAUSED 批次，且跳过有效终态与已取消的单题
                    if ("PAUSED".equals(cur)) {
                        jdbc.update("UPDATE aw_run SET state = 'ACTIVE' WHERE id = ?", runId);
                        // 将因暂停未被领取的 PENDING 题转入 RETRY_WAIT 交由 LeaseReaper 重新派发
                        jdbc.update("""
                            UPDATE aw_task
                            SET state = 'RETRY_WAIT', next_at = UTC_TIMESTAMP(3)
                            WHERE run_id = ? AND state IN ('PENDING', 'RETRY_WAIT')
                            """, runId);
                        cur = "ACTIVE";
                    }
                }
                case "CANCEL" -> {
                    if (!"CANCELLED".equals(cur)) {
                        jdbc.update("UPDATE aw_run SET state = 'CANCELLED' WHERE id = ?", runId);
                        jdbc.update("""
                            UPDATE aw_slot SET task_id = NULL, lease_version = NULL
                            WHERE task_id IN (SELECT id FROM aw_task WHERE run_id = ? AND state IN ('PENDING','RUNNING','RETRY_WAIT'))
                            """, runId);
                        jdbc.update("""
                            UPDATE aw_attempt SET state = 'CANCELLED', ended_at = UTC_TIMESTAMP(3), reason = 'RUN_CANCELLED'
                            WHERE state = 'RUNNING' AND task_id IN (SELECT id FROM aw_task WHERE run_id = ?)
                            """, runId);
                        jdbc.update("""
                            UPDATE aw_task
                            SET state = 'CANCELLED', lease_version = lease_version + 1, lease_owner = NULL, lease_until = NULL
                            WHERE run_id = ? AND state IN ('PENDING', 'RUNNING', 'RETRY_WAIT')
                            """, runId);
                        cur = "CANCELLED";
                    }
                }
                default -> throw new IllegalArgumentException("未知批次控制指令: " + action);
            }
            return Map.of("runId", runId, "state", cur);
        });
    }
}
