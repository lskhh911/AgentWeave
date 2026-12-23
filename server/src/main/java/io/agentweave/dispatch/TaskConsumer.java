package io.agentweave.dispatch;

import tools.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import io.agentweave.benchmark.ScoreService;
import io.agentweave.engine.EngineClient;
import io.agentweave.engine.EngineProtocolException;
import io.agentweave.engine.TaskResult;
import io.agentweave.task.ResultWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

@Component
@Profile("worker")
public class TaskConsumer {

    private static final Logger log = LoggerFactory.getLogger(TaskConsumer.class);

    // 每次进程启动生成唯一实例标识（多 Worker 时区分是谁领走了任务）
    private final String workerId = "worker-" + UUID.randomUUID().toString().substring(0, 8);

    private final ResultWriter resultWriter;
    private final EngineClient engineClient;
    private final ScoreService scoreService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public TaskConsumer(ResultWriter resultWriter, EngineClient engineClient, ScoreService scoreService) {
        this.resultWriter = resultWriter;
        this.engineClient = engineClient;
        this.scoreService = scoreService;
        log.info("TaskConsumer 初始化就绪, workerId={}", workerId);
    }

    @RabbitListener(queues = {RabbitMqConfig.CHAT_QUEUE, RabbitMqConfig.BENCHMARK_QUEUE})
    public void onMessage(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();

        // 1. 解析并校验消息协议：损坏或未知版本直接拒收进死信队列 aw.dlq (requeue=false)
        final TaskDispatchMessage payload;
        final long taskId;
        try {
            payload = objectMapper.readValue(message.getBody(), TaskDispatchMessage.class);
            if (payload.schemaVersion() != 1 || payload.taskId() == null || payload.dispatchNo() < 1) {
                throw new IllegalArgumentException("非法的派发消息协议字段");
            }
            taskId = Long.parseLong(payload.taskId());
        } catch (Exception badMsg) {
            log.error("收到损坏或未知协议的 MQ 消息，移入死信队列 aw.dlq: {}", badMsg.getMessage());
            channel.basicReject(tag, false);
            return;
        }

        try {
            // 2. 短事务抢单：若已完成、已被别人领走或旧派发号，返回 null -> 直接幂等 ACK
            ResultWriter.ClaimedTask claimed = resultWriter.tryClaim(taskId, payload.dispatchNo(), workerId);
            if (claimed == null) {
                channel.basicAck(tag, false);
                return;
            }

            log.info("Worker [{}] 成功领取任务: taskId={}, mode={}, leaseVersion={}",
                    workerId, taskId, claimed.mode(), claimed.leaseVersion());

            // 3. 无数据库事务阶段：调用执行引擎，每收到一步事件开 2ms 短事务落库
            try {
                TaskResult result = engineClient.execute(
                        claimed.request(),
                        event -> resultWriter.appendEvent(claimed, workerId, event)
                );

                // 4. 短事务交卷
                boolean committed = resultWriter.finish(claimed, workerId, result);
                if (committed && "BENCHMARK".equals(claimed.mode())) {
                    scoreService.scoreTaskIfReady(taskId);
                }
            } catch (ResultWriter.LeaseLostException lost) {
                log.warn("执行中途失去租约，放弃后续提交: {}", lost.getMessage());
            } catch (EngineProtocolException engineErr) {
                log.warn("引擎执行中断，转入 RETRY_WAIT: taskId={}, err={}", taskId, engineErr.getMessage());
                resultWriter.markInterrupted(claimed, workerId, engineErr.getMessage());
            }

            // 5. 状态已安全持久化进 MySQL，向 RabbitMQ 发送手动确认 ACK
            channel.basicAck(tag, false);

        } catch (DataAccessException dbErr) {
            // 数据库本身不可达时绝不能 ACK，退回队列等待恢复
            log.error("数据库访问异常，消息退回队列重投: taskId={}", taskId, dbErr);
            channel.basicNack(tag, false, true);
        }
    }
}
