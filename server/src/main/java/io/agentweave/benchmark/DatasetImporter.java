package io.agentweave.benchmark;

import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import io.agentweave.common.ResourceNotFoundException;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;

@Component
@ConfigurationProperties(prefix = "agentweave")
public class DatasetImporter {

    private final ObjectMapper objectMapper = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    // 自动绑定 application.yml 中的 agentweave.datasets
    private Map<String, String> datasets = new HashMap<>();

    public Map<String, String> getDatasets() {
        return datasets;
    }

    public void setDatasets(Map<String, String> datasets) {
        this.datasets = datasets;
    }

    /**
     * 解析后的单题结构：题干字段与 expectedAnswer 明确分离
     */
    public record DatasetItem(
            String externalId,
            String question,
            int level,
            String fileName,
            String expectedAnswer
    ) {}

    public record LoadedDataset(
            String datasetId,
            String versionHash,
            List<DatasetItem> items
    ) {}

    // 对应 GAIA JSONL 的原始字段命名
    private record RawGaiaRow(
            @JsonProperty("task_id") String taskId,
            @JsonProperty("Question") String question,
            @JsonProperty("Level") Integer level,
            @JsonProperty("Final answer") String finalAnswer,
            @JsonProperty("file_name") String fileName
    ) {}

    public LoadedDataset loadAndFilter(String datasetId, List<String> taskIds, Integer level) {
        String rawPath = datasets.get(datasetId);
        if (rawPath == null || rawPath.isBlank()) {
            throw new ResourceNotFoundException("未登记的数据集: " + datasetId);
        }
        Path path = Path.of(rawPath);
        if (!Files.exists(path)) {
            throw new ResourceNotFoundException("数据集文件不存在: " + path);
        }

        try {
            byte[] bytes = Files.readAllBytes(path);
            String versionHash = sha256(bytes);
            List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);

            Set<String> idFilter = (taskIds == null || taskIds.isEmpty())
                    ? Set.of()
                    : new LinkedHashSet<>(taskIds);

            List<DatasetItem> selected = new ArrayList<>();
            Set<String> seenIds = new HashSet<>();

            for (String line : lines) {
                if (line == null || line.isBlank()) continue;
                RawGaiaRow row = objectMapper.readValue(line, RawGaiaRow.class);
                if (row.taskId() == null || row.taskId().isBlank()
                        || row.question() == null || row.question().isBlank()
                        || row.finalAnswer() == null) {
                    throw new IllegalArgumentException("数据集存在缺失关键字段的题目: " + line);
                }
                if (!seenIds.add(row.taskId())) {
                    throw new IllegalArgumentException("数据集存在重复 task_id: " + row.taskId());
                }
                int itemLevel = row.level() == null ? 1 : row.level();
                if (!idFilter.isEmpty() && !idFilter.contains(row.taskId())) {
                    continue;
                }
                if (level != null && itemLevel != level) {
                    continue;
                }
                selected.add(new DatasetItem(
                        row.taskId().trim(),
                        row.question().trim(),
                        itemLevel,
                        row.fileName() == null ? "" : row.fileName().trim(),
                        row.finalAnswer().trim()
                ));
            }

            // 如果传了指定题号，检查是否有找不到的题号
            if (!idFilter.isEmpty() && selected.size() != idFilter.size()) {
                throw new IllegalArgumentException("部分请求的 taskIds 在数据集中不存在");
            }
            if (selected.isEmpty()) {
                throw new IllegalArgumentException("筛选结果为空，拒绝创建空评测批次");
            }
            return new LoadedDataset(datasetId, versionHash, List.copyOf(selected));
        } catch (IOException e) {
            throw new IllegalStateException("读取数据集失败: " + datasetId, e);
        }
    }

    private String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
