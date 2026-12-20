package com.yuzhuang.outbox.publisher;

import com.yuzhuang.infrastructure.redis.RedisStreamConstants;
import com.yuzhuang.outbox.entity.OutboxEvent;
import com.yuzhuang.outbox.enums.OutboxStatus;
import com.yuzhuang.outbox.mapper.OutboxEventMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Outbox 可靠投递器（发布端带租约认领，多实例安全）。
 *
 * <p>每 {@code scan-interval-ms} 扫描一批<b>可认领</b>事件（PENDING、retry&lt;max 且未认领/租约过期）：
 * <ol>
 *   <li>{@code claimById} 条件 UPDATE 原子认领 → 只有恰好一个实例获得租约；</li>
 *   <li>获得租约者 XADD → CAS 流转 PENDING → PUBLISHED 并清空租约（先入流、后确认）；</li>
 *   <li>发布失败 → retry_count+1 并清空租约（按退避时间续投），达上限置 FAILED；认领后实例崩溃 → 租约到期自动接管。</li>
 * </ol>
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "yuzhuang.outbox", name = "enabled", havingValue = "true", matchIfMissing = false)
public class OutboxSweeper {

    private final StringRedisTemplate redisTemplate;
    private final OutboxEventMapper outboxEventMapper;
    private final int batchSize;
    private final int maxRetry;
    private final long leaseSeconds;
    private final String instanceId;

    @Autowired
    public OutboxSweeper(StringRedisTemplate redisTemplate,
                         OutboxEventMapper outboxEventMapper,
                         @Value("${yuzhuang.outbox.batch-size:50}") int batchSize,
                         @Value("${yuzhuang.outbox.max-retry:5}") int maxRetry,
                         @Value("${yuzhuang.outbox.lease-seconds:60}") long leaseSeconds,
                         @Value("${yuzhuang.outbox.instance-id:}") String instanceId) {
        this.redisTemplate = redisTemplate;
        this.outboxEventMapper = outboxEventMapper;
        if (batchSize <= 0 || maxRetry <= 0 || leaseSeconds <= 0) {
            throw new IllegalArgumentException("Outbox limits must be positive");
        }
        this.batchSize = batchSize;
        this.maxRetry = maxRetry;
        this.leaseSeconds = leaseSeconds;
        this.instanceId = (instanceId == null || instanceId.isBlank())
                ? "instance-" + UUID.randomUUID() : instanceId.trim();
    }

    /** 测试/手动触发便捷构造：batch=50、maxRetry=5、lease=60s、实例标识随机。 */
    public OutboxSweeper(StringRedisTemplate redisTemplate, OutboxEventMapper outboxEventMapper) {
        this(redisTemplate, outboxEventMapper, 50, 5, 60, null);
    }

    /**
     * 定时扫描入口（@EnableScheduling 驱动；多实例由 DB 租约保证单事件仅一个实例发布）。
     */
    @Scheduled(fixedDelayString = "${yuzhuang.outbox.scan-interval-ms:2000}")
    public void scheduledSweep() {
        publishPendingBatch(batchSize, maxRetry);
    }
    /**
     * 扫描并投递一批待发事件，返回成功发布（流转为 PUBLISHED）的条数。
     * 公开纯函数式入口，便于定时任务与单元/集成测试复用。
     */
    public int publishPendingBatch(int batchSize, int maxRetry) {
        List<OutboxEvent> events;
        try {
            events = outboxEventMapper.selectClaimableBatch(batchSize, maxRetry, outboxEventMapper.databaseNow());
        } catch (Exception e) {
            log.error("[outbox-sweeper] scan failed type={}", e.getClass().getSimpleName());
            return 0;
        }
        if (events.isEmpty()) {
            return 0;
        }

        int published = 0;
        for (OutboxEvent event : events) {
            String owner = instanceId.substring(0, Math.min(24, instanceId.length())) + "-" + UUID.randomUUID();
            try {
                LocalDateTime now = outboxEventMapper.databaseNow();
                if (outboxEventMapper.claimById(event.getId(), now, now.plusSeconds(leaseSeconds),
                        owner, maxRetry) != 1) {
                    continue;
                }
                String streamId;
                try {
                    streamId = xadd(event);
                } catch (RuntimeException failure) {
                    handlePublishFailure(event, maxRetry, owner, failure);
                    continue;
                }
                if (outboxEventMapper.markPublished(event.getId(), owner, outboxEventMapper.databaseNow(), streamId) == 1) {
                    published++;
                } else {
                    log.warn("[outbox-sweeper] stale lease after XADD id={}", event.getId());
                }
            } catch (RuntimeException dbFailure) {
                // A missing DB result after a successful XADD has an unknown outcome.
                // Keep the lease and let the next scan reconcile it after expiry.
                log.error("[outbox-sweeper] DB result unknown id={} type={}",
                        event.getId(), dbFailure.getClass().getSimpleName());
            }
        }

        if (published > 0) {
            log.info("[outbox-sweeper] instance={} published {} outbox event(s) to stream: {}",
                    instanceId, published, RedisStreamConstants.STREAM_ORDER_EVENTS);
        }
        return published;
    }

    /** 将单条事件 XADD 写入订单事件 Stream（hash 字段：eventId / payload）。 */
    private String xadd(OutboxEvent event) {
        String id = String.valueOf(event.getId());
        String payload = event.getPayload() == null ? "" : event.getPayload();
        Map<String, String> fields = Map.of(
                RedisStreamConstants.FIELD_EVENT_ID, id,
                RedisStreamConstants.FIELD_PAYLOAD, payload);
        StreamOperations<String, Object, Object> streamOps = redisTemplate.opsForStream();
        var added = streamOps.add(RedisStreamConstants.STREAM_ORDER_EVENTS, fields);
        if (added == null || added.getValue() == null || !added.getValue().matches("[0-9]{1,20}-[0-9]{1,20}")) {
            throw new IllegalStateException("XADD returned no record id");
        }
        return added.getValue();
    }

    private void handlePublishFailure(OutboxEvent event, int maxRetry, String owner, RuntimeException cause) {
        var now = outboxEventMapper.databaseNow();
        int retry = Math.max(0, Math.min(8, event.getRetryCount()));
        long delayMillis = (1000L << retry) + java.util.concurrent.ThreadLocalRandom.current().nextInt(500);
        int updated = outboxEventMapper.recordPublishFailure(event.getId(), maxRetry, owner, now,
                now.plusNanos(delayMillis * 1_000_000L));
        if (updated != 1) {
            log.warn("[outbox-sweeper] stale failure ignored id={}", event.getId());
            return;
        }
        OutboxEvent row = outboxEventMapper.selectById(event.getId());
        if (row != null && OutboxStatus.FAILED.name().equals(row.getStatus())) {
            log.error("[outbox-sweeper] retry limit reached id={} retries={}", event.getId(), row.getRetryCount());
        } else {
            log.warn("[outbox-sweeper] XADD failed id={} type={}", event.getId(), cause.getClass().getSimpleName());
        }
    }
}
