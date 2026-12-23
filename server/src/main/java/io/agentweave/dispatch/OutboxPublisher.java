package io.agentweave.dispatch;

import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
@Profile("worker")
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public OutboxPublisher(JdbcTemplate jdbc, TransactionTemplate txTemplate, RabbitTemplate rabbitTemplate) {
        this.jdbc = jdbc;
        this.txTemplate = txTemplate;
        this.rabbitTemplate = rabbitTemplate;
    }

    private record ClaimedOutbox(long outboxId, long taskId, int dispatchNo, String claimToken) {}

    /**
     * 每 500ms 轮询一次待发件；单次轮询最多连续排空 50 条（加速大批量 Benchmark 派发）
     */
    @Scheduled(fixedDelay = 500)
    public void publishBatch() {
        for (int i = 0; i < 50; i++) {
            ClaimedOutbox claimed = claimNext();
            if (claimed == null) {
                return; // 当前没有待发送记录，立刻结束本轮
            }
            sendToBroker(claimed);
        }
    }

    /**
     * 每 15s 回收一次因进程崩溃卡在 SENDING 超过 30s 的超时记录，重置回 NEW 重新投递
     */
    @Scheduled(fixedDelay = 15000)
    public void recoverStuckSending() {
        int recovered = jdbc.update("""
                UPDATE aw_outbox
                SET state = 'NEW', claim_token = NULL
                WHERE state = 'SENDING' AND available_at <= UTC_TIMESTAMP(3)
                """);
        if (recovered > 0) {
            log.warn("回收了 {} 条超时卡在 SENDING 状态的 Outbox 记录", recovered);
        }
    }

    /**
     * 短事务 3a：SKIP LOCKED 锁定读抢占 1 条待发记录，标记 SENDING 并推迟 30 秒可见时间
     */
    private ClaimedOutbox claimNext() {
        return txTemplate.execute(status -> {
            var rows = jdbc.query("""
                    SELECT id, task_id, dispatch_no
                    FROM aw_outbox
                    WHERE state = 'NEW' AND available_at <= UTC_TIMESTAMP(3)
                    ORDER BY available_at, id
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                    """,
                    (rs, rowNum) -> new long[]{
                            rs.getLong("id"),
                            rs.getLong("task_id"),
                            rs.getInt("dispatch_no")
                    });

            if (rows.isEmpty()) {
                return null;
            }
            long[] row = rows.getFirst();
            long outboxId = row[0];
            long taskId = row[1];
            int dispatchNo = (int) row[2];
            String token = UUID.randomUUID().toString();

            jdbc.update("""
                    UPDATE aw_outbox
                    SET state = 'SENDING',
                        claim_token = ?,
                        available_at = UTC_TIMESTAMP(3) + INTERVAL 30 SECOND
                    WHERE id = ?
                    """, token, outboxId);

            return new ClaimedOutbox(outboxId, taskId, dispatchNo, token);
        });
    }

    /**
     * 事务外投递至 RabbitMQ，等待 Publisher Confirm 与路由检查后更新终态
     */
    private void sendToBroker(ClaimedOutbox item) {
        try {
            String mode = jdbc.queryForObject(
                    "SELECT mode FROM aw_task WHERE id = ?",
                    String.class, item.taskId());

            String routingKey = switch (mode) {
                case "CHAT" -> RabbitMqConfig.ROUTING_CHAT;
                case "BENCHMARK" -> RabbitMqConfig.ROUTING_BENCHMARK;
                default -> throw new IllegalStateException("未知任务模式: " + mode);
            };

            TaskDispatchMessage payload = new TaskDispatchMessage(
                    1, item.outboxId(), String.valueOf(item.taskId()), item.dispatchNo(), mode);
            byte[] body = objectMapper.writeValueAsBytes(payload);

            MessageProperties props = new MessageProperties();
            props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            props.setContentEncoding("UTF-8");
            props.setDeliveryMode(MessageDeliveryMode.PERSISTENT); // 消息落盘持久化
            props.setMessageId("outbox-" + item.outboxId() + "-" + item.claimToken());
            Message message = new Message(body, props);

            CorrelationData correlation = new CorrelationData(
                    item.outboxId() + ":" + item.claimToken());

            rabbitTemplate.send(RabbitMqConfig.TASK_EXCHANGE, routingKey, message, correlation);

            // 等待 Broker 确认（最多等 5 秒）
            CorrelationData.Confirm confirm = correlation.getFuture().get(5, TimeUnit.SECONDS);

            if (confirm != null && confirm.isAck() && correlation.getReturned() == null) {
                // 短事务 3b：确认投递且未退件，凭 claim_token 安全标记 SENT
                jdbc.update("""
                        UPDATE aw_outbox
                        SET state = 'SENT'
                        WHERE id = ? AND state = 'SENDING' AND claim_token = ?
                        """, item.outboxId(), item.claimToken());
                log.info("Outbox 投递成功: outboxId={}, taskId={}, queueKey={}",
                        item.outboxId(), item.taskId(), routingKey);
            } else {
                String reason = (correlation.getReturned() != null)
                        ? "unroutable:" + correlation.getReturned().getReplyText()
                        : (confirm == null ? "null-confirm" : confirm.getReason());
                backoffRetry(item, reason);
            }
        } catch (Exception ex) {
            backoffRetry(item, ex.getMessage());
        }
    }

    private void backoffRetry(ClaimedOutbox item, String reason) {
        log.warn("Outbox 投递未成功，5秒后退避重投: outboxId={}, taskId={}, reason={}",
                item.outboxId(), item.taskId(), reason);
        jdbc.update("""
                UPDATE aw_outbox
                SET state = 'NEW',
                    claim_token = NULL,
                    available_at = UTC_TIMESTAMP(3) + INTERVAL 5 SECOND
                WHERE id = ? AND state = 'SENDING' AND claim_token = ?
                """, item.outboxId(), item.claimToken());
    }
}