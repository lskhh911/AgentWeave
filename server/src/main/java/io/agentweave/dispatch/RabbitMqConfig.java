package io.agentweave.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration
@EnableScheduling
public class RabbitMqConfig {

    private static final Logger log = LoggerFactory.getLogger(RabbitMqConfig.class);

    public static final String TASK_EXCHANGE = "aw.task";
    public static final String CHAT_QUEUE = "aw.chat.q";
    public static final String BENCHMARK_QUEUE = "aw.benchmark.q";
    public static final String ROUTING_CHAT = "chat";
    public static final String ROUTING_BENCHMARK = "benchmark";

    public static final String DLX_EXCHANGE = "aw.dlx";
    public static final String DLQ_QUEUE = "aw.dlq";
    public static final String ROUTING_DLQ = "dlq";

    // 1. 业务直连交换机 (durable=true 持久化)
    @Bean
    public DirectExchange taskExchange() {
        return new DirectExchange(TASK_EXCHANGE, true, false);
    }

    // 2. 死信交换机与死信排查队列
    @Bean
    public DirectExchange deadLetterExchange() {
        return new DirectExchange(DLX_EXCHANGE, true, false);
    }

    @Bean
    public Queue deadLetterQueue() {
        return QueueBuilder.durable(DLQ_QUEUE).build();
    }

    @Bean
    public Binding deadLetterBinding(Queue deadLetterQueue, DirectExchange deadLetterExchange) {
        return BindingBuilder.bind(deadLetterQueue).to(deadLetterExchange).with(ROUTING_DLQ);
    }

    // 3. Chat 专属持久化队列（拒收且不重入队时自动路由至死信交换机）
    @Bean
    public Queue chatQueue() {
        return QueueBuilder.durable(CHAT_QUEUE)
                .deadLetterExchange(DLX_EXCHANGE)
                .deadLetterRoutingKey(ROUTING_DLQ)
                .build();
    }

    @Bean
    public Binding chatBinding(Queue chatQueue, DirectExchange taskExchange) {
        return BindingBuilder.bind(chatQueue).to(taskExchange).with(ROUTING_CHAT);
    }

    // 4. Benchmark 专属持久化队列
    @Bean
    public Queue benchmarkQueue() {
        return QueueBuilder.durable(BENCHMARK_QUEUE)
                .deadLetterExchange(DLX_EXCHANGE)
                .deadLetterRoutingKey(ROUTING_DLQ)
                .build();
    }

    @Bean
    public Binding benchmarkBinding(Queue benchmarkQueue, DirectExchange taskExchange) {
        return BindingBuilder.bind(benchmarkQueue).to(taskExchange).with(ROUTING_BENCHMARK);
    }

    /**
     * Worker 启动就绪时主动初始化队列拓扑，并挂载退件告警日志
     */
    @ComponentInitializer
    @Configuration
    @Profile("worker")
    static class WorkerMqInitializer {
        private final AmqpAdmin amqpAdmin;

        WorkerMqInitializer(AmqpAdmin amqpAdmin, RabbitTemplate rabbitTemplate) {
            this.amqpAdmin = amqpAdmin;
            rabbitTemplate.setReturnsCallback(returned -> log.error(
                    "RabbitMQ 消息无法路由被退回! exchange={}, routingKey={}, replyText={}",
                    returned.getExchange(), returned.getRoutingKey(), returned.getReplyText()));
        }

        @EventListener(ApplicationReadyEvent.class)
        public void declareOnStartup() {
            amqpAdmin.initialize();
            log.info("RabbitMQ 交换机与队列拓扑初始化完成 ({}, {}, {})", CHAT_QUEUE, BENCHMARK_QUEUE, DLQ_QUEUE);
        }
    }

    private @interface ComponentInitializer {}
}