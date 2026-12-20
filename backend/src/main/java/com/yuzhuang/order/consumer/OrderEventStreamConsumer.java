package com.yuzhuang.order.consumer;

import com.yuzhuang.outbox.entity.OutboxEvent;
import com.yuzhuang.outbox.service.DeliveryLedger;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.infrastructure.redis.RedisStreamConstants;
import com.yuzhuang.outbox.mapper.OutboxEventMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.stream.StreamListener;
import org.springframework.stereotype.Component;

import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.yuzhuang.infrastructure.redis.RedisStreamConstants.GROUP_ORDER_DISPATCH;
import static com.yuzhuang.infrastructure.redis.RedisStreamConstants.STREAM_ORDER_EVENTS;

/** Verifies the Outbox receipt. No shipping, billing or other downstream effect is implied. */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "yuzhuang.outbox", name = "enabled", havingValue = "true", matchIfMissing = false)
public class OrderEventStreamConsumer implements StreamListener<String, MapRecord<String, String, Object>> {

    private final StringRedisTemplate redisTemplate;
    private final OutboxEventMapper outboxEventMapper;
    private final ObjectMapper objectMapper;
    private final DeliveryLedger ledger;

    @Autowired
    public OrderEventStreamConsumer(StringRedisTemplate redisTemplate,
                                    OutboxEventMapper outboxEventMapper,
                                    ObjectMapper objectMapper, DeliveryLedger ledger) {
        this.ledger = ledger;
        this.redisTemplate = redisTemplate;
        this.outboxEventMapper = outboxEventMapper;
        this.objectMapper = objectMapper;
    }

    /** 测试/手动触发便捷构造：使用默认 ObjectMapper。 */
    public OrderEventStreamConsumer(StringRedisTemplate redisTemplate, OutboxEventMapper outboxEventMapper) {
        this(redisTemplate, outboxEventMapper, new ObjectMapper(), new DeliveryLedger(outboxEventMapper));
    }

    private static final Set<String> TYPES = Set.of("ORDER_CREATED", "ORDER_PAID", "ORDER_CANCELLED");
    private static final int PAGE_SIZE = 50;
    private static final Duration MIN_IDLE = Duration.ofSeconds(60);
    private final String name = RedisStreamConstants.CONSUMER_PREFIX + UUID.randomUUID();
    private String pendingCursor;

    public String consumerName() {
        return name;
    }

    @Override
    public void onMessage(MapRecord<String, String, Object> message) {
        if (message == null || message.getId() == null || !STREAM_ORDER_EVENTS.equals(message.getStream())) {
            log.warn("[order-consumer] unexpected stream or missing record id");
            return;
        }
        RecordId record = message.getId();
        try {
            var fields = message.getValue();
            var value = fields == null ? null : fields.get(RedisStreamConstants.FIELD_EVENT_ID);
            long eventId;
            try {
                eventId = Long.parseLong(String.valueOf(value));
                if (eventId <= 0) throw new NumberFormatException();
            } catch (NumberFormatException invalid) {
                quarantine(record, null, "invalid_event_id");
                return;
            }
            OutboxEvent row = outboxEventMapper.selectById(eventId);
            if (row == null) {
                quarantine(record, eventId, "missing_outbox");
                return;
            }
            if (!matches(row, fields.get(RedisStreamConstants.FIELD_PAYLOAD))) {
                quarantine(record, eventId, "payload_mismatch");
                return;
            }
            if (!ledger.receive(row, record.getValue())) {
                log.warn("[order-consumer] not yet confirmed id={} state={}", eventId, row.getStatus());
                return;
            }
            acknowledge(record);
        } catch (RuntimeException error) {
            log.warn("[order-consumer] retain pending record={} type={}", record, error.getClass().getSimpleName());
        }
    }

    private boolean matches(OutboxEvent row, Object raw) {
        if (!"ORDER".equals(row.getAggregateType()) || row.getEventType() == null
                || !TYPES.contains(row.getEventType()) || !(raw instanceof String payload)
                || !payload.equals(row.getPayload())) {
            return false;
        }
        try {
            JsonNode data = objectMapper.readTree(payload);
            return data != null && data.isObject()
                    && row.getEventType().equals(data.path("eventType").textValue())
                    && row.getTenantId().equals(data.path("tenantId").textValue())
                    && row.getAggregateId().equals(data.path("orderNo").textValue());
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return false;
        }
    }

    private void quarantine(RecordId original, Long eventId, String reason) {
        ledger.quarantine(original.getValue(), eventId, reason);
        // Never copy untrusted payloads to the diagnostic stream. On XACK failure a
        // quarantine receipt may repeat. Its stable key is the original record id.
        var receipt = redisTemplate.opsForStream().add(RedisStreamConstants.QUARANTINE,
                Map.of("recordId", original.getValue(), "reason", reason));
        if (receipt != null) {
            log.warn("[order-consumer] quarantined record={} reason={}", original, reason);
            acknowledge(original);
        } else {
            log.error("[order-consumer] quarantine unconfirmed record={}", original);
        }
    }

    private void acknowledge(RecordId record) {
        Long count = redisTemplate.opsForStream().acknowledge(STREAM_ORDER_EVENTS, GROUP_ORDER_DISPATCH, record);
        if (!Long.valueOf(1L).equals(count)) {
            log.warn("[order-consumer] ACK unconfirmed record={}", record);
        }
    }

    /** Scan one bounded page per poll. A fresh or poisoned first page cannot starve later entries. */
    @Scheduled(fixedDelayString = "${yuzhuang.outbox.recovery-interval-ms:10000}")
    public synchronized void recoverPending() {
        try {
            StreamOperations<String, Object, Object> ops = redisTemplate.opsForStream();
            // Redis 5 accepts inclusive XPENDING boundaries. Fetch one extra item
            // because the previous boundary may still be pending or already ACKed.
            String previous = pendingCursor;
            Range<String> range = previous == null ? Range.unbounded()
                    : Range.rightUnbounded(Range.Bound.inclusive(previous));
            var pending = ops.pending(STREAM_ORDER_EVENTS, GROUP_ORDER_DISPATCH, range,
                    previous == null ? PAGE_SIZE : PAGE_SIZE + 1L);
            if (pending == null || pending.isEmpty()) {
                pendingCursor = null;
                return;
            }
            var page = pending.stream()
                    .filter(item -> !item.getIdAsString().equals(previous))
                    .limit(PAGE_SIZE).toList();
            pendingCursor = page.size() < PAGE_SIZE ? null : page.get(page.size() - 1).getIdAsString();
            RecordId[] abandoned = page.stream()
                    .filter(item -> item.getElapsedTimeSinceLastDelivery().compareTo(MIN_IDLE) >= 0)
                    .map(item -> item.getId()).toArray(RecordId[]::new);
            if (abandoned.length == 0) return;
            var records = ops.claim(STREAM_ORDER_EVENTS, GROUP_ORDER_DISPATCH, name, MIN_IDLE, abandoned);
            if (records == null) return;
            for (var record : records) {
                Map<String,Object> fields = new java.util.HashMap<>();
                record.getValue().forEach((key, val) -> fields.put(String.valueOf(key), val));
                onMessage(MapRecord.create(STREAM_ORDER_EVENTS, fields).withId(record.getId()));
            }
        } catch (RuntimeException failure) {
            log.warn("[order-consumer] recovery deferred type={}", failure.getClass().getSimpleName());
        }
    }
}
