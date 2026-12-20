package com.yuzhuang.infrastructure.redis;

import com.yuzhuang.order.consumer.OrderEventStreamConsumer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.util.ErrorHandler;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.annotation.Qualifier;

/**
 * Redis Streams 基础设施装配（订单域 Outbox 可靠投递）。
 *
 * <p>职责：
 * <ul>
 *   <li>启动时以 {@code XGROUP CREATE ... MKSTREAM} 幂等创建 Stream + 消费者组
 *       （容忍 {@code BUSYGROUP} 已存在）；</li>
 *   <li>装配 {@link StreamMessageListenerContainer}（异步拉取，自动注册
 *       {@link OrderEventStreamConsumer}），随应用生命周期 start/stop。</li>
 * </ul>
 *
 * <p>仅当 {@code yuzhuang.outbox.enabled=true} 时装配；测试 profile 关闭，
 * 保证既有 {@code @SpringBootTest} 不触碰真实 Redis。
 */
@Slf4j
@Configuration
@ConditionalOnProperty(prefix = "yuzhuang.outbox", name = "enabled", havingValue = "true", matchIfMissing = false)
public class RedisStreamConfig {

    @Bean(destroyMethod = "shutdownNow")
    public ExecutorService orderStreamExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "outbox-stream-consumer");
            t.setDaemon(true);
            return t;
        });
    }
    @SuppressWarnings("unchecked")
    @Bean(destroyMethod = "stop")
    public StreamMessageListenerContainer<String, MapRecord<String, String, Object>> orderEventStreamContainer(
            RedisConnectionFactory connectionFactory,
            StringRedisTemplate stringRedisTemplate,
            @Qualifier("orderStreamExecutor") ExecutorService consumerExecutor,
            OrderEventStreamConsumer orderEventStreamConsumer) {

        ensureConsumerGroup(stringRedisTemplate);

        // 值序列化统一为 String：Stream hash 字段（eventId / payload）本就是字符串。
        // MapRecord<String,String,Object> 仅声明类型，运行时值仍为 String。
        @SuppressWarnings("unchecked")
        RedisSerializer<Object> stringValueSerializer = (RedisSerializer<Object>) (RedisSerializer<?>) StringRedisSerializer.UTF_8;


        // 说明：OptionsBuilder 的 keySerializer/hashKeySerializer/hashValueSerializer 各自
        // 重建泛型（重定型），javac 对长链的 target-type 推导不稳定，此处经 raw 中转 + 一次性
        // 转型为声明类型 MapRecord<String,String,Object>（运行时 hash 值本就是 String）。
        StreamMessageListenerContainer.StreamMessageListenerContainerOptions<String, MapRecord<String, String, Object>> options =
                (StreamMessageListenerContainer.StreamMessageListenerContainerOptions<String, MapRecord<String, String, Object>>)
                        (StreamMessageListenerContainer.StreamMessageListenerContainerOptions) StreamMessageListenerContainer
                                .StreamMessageListenerContainerOptions
                                .builder()
                                .keySerializer(RedisSerializer.string())
                                .hashKeySerializer(RedisSerializer.string())
                                .hashValueSerializer(stringValueSerializer)
                                .pollTimeout(Duration.ofMillis(200))
                                .batchSize(10)
                                .executor(consumerExecutor)
                                .errorHandler(streamErrorHandler())
                                .build();

        StreamMessageListenerContainer<String, MapRecord<String, String, Object>> container =
                StreamMessageListenerContainer.create(connectionFactory, options);

        var request = StreamMessageListenerContainer.StreamReadRequest.builder(
                        StreamOffset.create(RedisStreamConstants.STREAM_ORDER_EVENTS, ReadOffset.lastConsumed()))
                .consumer(Consumer.from(RedisStreamConstants.GROUP_ORDER_DISPATCH,
                        orderEventStreamConsumer.consumerName()))
                .autoAcknowledge(false)
                .cancelOnError(error -> false)
                .errorHandler(streamErrorHandler())
                .build();
        container.register(request, orderEventStreamConsumer);

        container.start();
        log.info("[redis-stream] listener container started: stream={}, group={}, consumer={}",
                RedisStreamConstants.STREAM_ORDER_EVENTS,
                RedisStreamConstants.GROUP_ORDER_DISPATCH,
                orderEventStreamConsumer.consumerName());
        return container;
    }

    /** 消费者轮询循环兜底错误处理（不影响消息本身，防止未知异常终止线程）。 */
    private ErrorHandler streamErrorHandler() {
        return t -> {
            log.error("[redis-stream] listener error type={}", t.getClass().getSimpleName());
            // Avoid a hot retry loop on an unavailable broker.
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        };
    }

    /** New groups replay the retained backlog. Existing group offsets are never changed. */
    private void ensureConsumerGroup(StringRedisTemplate stringRedisTemplate) {
        try {
            String result = stringRedisTemplate.execute((RedisCallback<String>) connection ->
                    connection.streamCommands().xGroupCreate(
                            RedisSerializer.string().serialize(RedisStreamConstants.STREAM_ORDER_EVENTS),
                            RedisStreamConstants.GROUP_ORDER_DISPATCH,
                            ReadOffset.from("0-0"),
                            true));
            if (!"OK".equals(result)) {
                throw new IllegalStateException("Missing group creation receipt");
            }
        } catch (RuntimeException error) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause.getMessage() != null && cause.getMessage().contains("BUSYGROUP")) {
                    return;
                }
            }
            throw new IllegalStateException("Order stream group unavailable (" + error.getClass().getSimpleName() + ")");
        }
    }
}
