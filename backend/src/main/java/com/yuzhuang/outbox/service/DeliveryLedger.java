package com.yuzhuang.outbox.service;

import com.yuzhuang.outbox.entity.OutboxEvent;
import com.yuzhuang.outbox.mapper.OutboxEventMapper;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static com.yuzhuang.infrastructure.redis.RedisStreamConstants.GROUP_ORDER_DISPATCH;
import static com.yuzhuang.infrastructure.redis.RedisStreamConstants.STREAM_ORDER_EVENTS;

/** One SQL receipt per business event. Never call the broker from these transactions. */
@Service
public class DeliveryLedger {
    private final OutboxEventMapper events;

    public DeliveryLedger(OutboxEventMapper events) {
        this.events = events;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean receive(OutboxEvent checked, String streamId) {
        var current = events.lockEvent(checked.getId());
        if (current == null || !Objects.equals(current.getTenantId(), checked.getTenantId())
                || !"ORDER".equals(current.getAggregateType())
                || !Objects.equals(current.getEventType(), checked.getEventType())
                || !Objects.equals(current.getAggregateId(), checked.getAggregateId())
                || !Objects.equals(current.getPayload(), checked.getPayload())) {
            return false;
        }
        boolean done = "PROCESSED".equals(current.getStatus());
        if (!done && !"PUBLISHED".equals(current.getStatus())) return false;
        if (events.hasReceipt(GROUP_ORDER_DISPATCH, current.getId()) != 0) {
            return done && events.receiptMatches(GROUP_ORDER_DISPATCH, current) == 1;
        }
        // A historical PROCESSED flag does not prove what the old consumer did.
        if (events.recordReceipt(GROUP_ORDER_DISPATCH, current, streamId,
                done ? "LEGACY_UNVERIFIED" : "VERIFIED") != 1) {
            throw new IllegalStateException("Missing delivery receipt");
        }
        if (!done && events.markProcessed(current) != 1) {
            throw new IllegalStateException("Concurrent event change");
        }
        return true;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void quarantine(String streamId, Long eventId, String reason) {
        if (events.repeatQuarantine(STREAM_ORDER_EVENTS, GROUP_ORDER_DISPATCH, streamId, reason, eventId) == 1) {
            return;
        }
        // A competing insert aborts this transaction and leaves the message pending.
        if (events.addQuarantine(STREAM_ORDER_EVENTS, GROUP_ORDER_DISPATCH, streamId, eventId, reason) != 1) {
            throw new IllegalStateException("Missing quarantine receipt");
        }
    }
}
