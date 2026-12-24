package io.agentweave.dispatch;

import tools.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import io.agentweave.benchmark.ScoreService;
import io.agentweave.engine.EngineClient;
import io.agentweave.engine.EngineProtocolException;
import io.agentweave.engine.TaskResult;
import io.agentweave.task.ResultWriter;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@Profile("worker")
public class TaskConsumer {

    private static final Logger log = LoggerFactory.getLogger(TaskConsumer.class);

    private final String workerId = "worker-" + UUID.randomUUID().toString().substring(0, 8);
    private final ResultWriter resultWriter;
    private final EngineClient engineClient;
    private final ScoreService scoreService;
    private final long renewIntervalMs;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ScheduledExecutorService heartbeatPool = Executors.newScheduledThreadPool(2);

    public TaskConsumer(
            ResultWriter resultWriter,
            EngineClient engineClient,
            ScoreService scoreService,
            @Value("${agentweave.lease.renew-interval-ms:20000}") long renewIntervalMs
    ) {
        this.resultWriter = resultWriter;
        this.engineClient = engineClient;
        this.scoreService = scoreService;
        this.renewIntervalMs = renewIntervalMs;
        log.info("TaskConsumer 初始化就绪, workerId={}, renewIntervalMs={}", workerId, renewIntervalMs);
    }

    @PreDestroy
    public void shutdown() {
        heartbeatPool.shutdownNow();
    }

    // Chat 独立消费线程：不被大批量评测跑批阻塞
    @RabbitListener(queues = RabbitMqConfig.CHAT_QUEUE, concurrency = "1")
    public void onChatMessage(Message message, Channel channel) throws IOException {
        handleMessage(message, channel);
    }

    // Benchmark 消费线程：单实例开 2 个并发消费者，多实例总并发由 MySQL aw_slot 严格约束！
    @RabbitListener(queues = RabbitMqConfig.BENCHMARK_QUEUE, concurrency = "2")
    public void onBenchmarkMessage(Message message, Channel channel) throws IOException {
        handleMessage(message, channel);
    }

    private void handleMessage(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();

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
            ResultWriter.ClaimedTask claimed = resultWriter.tryClaim(taskId, payload.dispatchNo(), workerId);
            if (claimed == null) {
                channel.basicAck(tag, false);
                return;
            }

            log.info("Worker [{}] 成功领取任务: taskId={}, mode={}, leaseVersion={}",
                    workerId, taskId, claimed.mode(), claimed.leaseVersion());

            AtomicBoolean leaseAlive = new AtomicBoolean(true);
            ScheduledFuture<?> hbFuture = heartbeatPool.scheduleAtFixedRate(() -> {
                if (!resultWriter.renewLease(claimed, workerId)) {
                    leaseAlive.set(false);
                }
            }, renewIntervalMs, renewIntervalMs, TimeUnit.MILLISECONDS);

            try {
                TaskResult result = engineClient.execute(claimed.request(), event -> {
                    if (!leaseAlive.get()) {
                        throw new ResultWriter.LeaseLostException("心跳续租失败，主动停止事件写入: taskId=" + taskId);
                    }
                    resultWriter.appendEvent(claimed, workerId, event);
                });

                boolean committed = resultWriter.finish(claimed, workerId, result);
                if (committed && "BENCHMARK".equals(claimed.mode())) {
                    scoreService.scoreTaskIfReady(taskId);
                }
            } catch (ResultWriter.LeaseLostException lost) {
                log.warn("执行中途失去租约，放弃后续提交: {}", lost.getMessage());
            } catch (EngineProtocolException engineErr) {
                log.warn("引擎执行中断，转入 RETRY_WAIT: taskId={}, err={}", taskId, engineErr.getMessage());
                resultWriter.markInterrupted(claimed, workerId, engineErr.getMessage());
            } finally {
                hbFuture.cancel(false);
            }

            channel.basicAck(tag, false);
        } catch (DataAccessException dbErr) {
            log.error("数据库访问异常，消息退回队列重投: taskId={}", taskId, dbErr);
            channel.basicNack(tag, false, true);
        }
    }
}