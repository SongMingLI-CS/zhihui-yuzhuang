package com.yuzhuang.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.infrastructure.redis.RedisStreamConfig;
import com.yuzhuang.order.consumer.OrderEventStreamConsumer;
import com.yuzhuang.outbox.mapper.OutboxEventMapper;
import com.yuzhuang.outbox.publisher.OutboxSweeper;
import com.yuzhuang.outbox.service.DeliveryLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.Map;

import static com.yuzhuang.infrastructure.redis.RedisStreamConstants.GROUP_ORDER_DISPATCH;
import static com.yuzhuang.infrastructure.redis.RedisStreamConstants.QUARANTINE;
import static com.yuzhuang.infrastructure.redis.RedisStreamConstants.STREAM_ORDER_EVENTS;
import static org.assertj.core.api.Assertions.assertThat;

/** Explicit opt-in IT. The test owns both empty loopback services, including their shutdown. */
class IsolatedDeliveryIT {
    private static final String STREAM = STREAM_ORDER_EVENTS;
    private static final String GROUP = GROUP_ORDER_DISPATCH;

    @Test
    void sqlLeaseAndRedisPendingRecovery(@TempDir Path root) throws Exception {
        try (var lab = new DeliveryLab(root)) {
            lab.start();
            var fixture = new OfflineCommerceTest();
            try {
                fixture.setupWith(lab.database());
                verifyRecovery(lab, fixture);
            } finally {
                fixture.close();
            }
        }
    }

    private void verifyRecovery(DeliveryLab lab, OfflineCommerceTest fixture) throws Exception {
        var redis = lab.redis();
        StreamOperations<String, String, Object> stream = redis.opsForStream();
        try (var ctx = OfflineOutboxTest.deliveryContext(fixture)) {
            var ledger = ctx.getBean(DeliveryLedger.class);
            var events = ctx.getBean(OutboxEventMapper.class);
            var consumer = new OrderEventStreamConsumer(redis, events, new ObjectMapper(), ledger);
            fixture.checkout.checkout(OfflineCommerceTest.request(fixture.id), "isolated-order");
            fixture.db.commit();
            var row = events.selectOne(null);

            // A first publisher wrote to the stream and stopped before committing its SQL receipt.
            var then = events.databaseNow().minusMinutes(4);
            assertThat(events.claimById(row.getId(), then, then.plusSeconds(5), "previous", 3)).isOne();
            var body = Map.<String, Object>of("eventId", row.getId().toString(), "payload", row.getPayload());
            assertThat(stream.add(STREAM, body)).isNotNull();
            var config = new RedisStreamConfig();
            ReflectionTestUtils.invokeMethod(config, "ensureConsumerGroup", redis);
            ReflectionTestUtils.invokeMethod(config, "ensureConsumerGroup", redis);
            var offset = StreamOffset.create(STREAM, ReadOffset.lastConsumed());
            var early = stream.read(Consumer.from(GROUP, "previous"), offset);
            assertThat(early).hasSize(1);
            consumer.onMessage(early.get(0));
            assertThat(stream.pending(STREAM, GROUP).getTotalPendingMessages()).isOne();

            // A successor owns the lease. A late failure from the old publisher must not revert it.
            assertThat(new OutboxSweeper(redis, events).publishPendingBatch(10, 3)).isOne();
            var now = events.databaseNow();
            assertThat(events.recordPublishFailure(row.getId(), 3, "previous", now, now.plusSeconds(1))).isZero();
            var later = stream.read(Consumer.from(GROUP, "successor"), offset);
            assertThat(later).hasSize(1);
            consumer.onMessage(later.get(0));
            assertThat(events.selectById(row.getId()).getStatus()).isEqualTo("PROCESSED");
            assertThat(stream.pending(STREAM, GROUP).getTotalPendingMessages()).isOne();
            consumer.onMessage(early.get(0));
            assertThat(stream.pending(STREAM, GROUP).getTotalPendingMessages()).isZero();

            // Force recovery to traverse a full page followed by a short page.
            for (int i = 0; i < 51; i++) {
                assertThat(stream.add(STREAM, body)).isNotNull();
            }
            stream.add(STREAM, Map.of("eventId", "bad"));
            stream.add(STREAM, Map.of("eventId", "98765", "payload", "unknown"));
            stream.add(STREAM, Map.of("eventId", row.getId().toString(), "payload", "wrong"));
            assertThat(stream.read(Consumer.from(GROUP, "interrupted"), offset)).hasSize(54);
            consumer.recoverPending();
            assertThat(stream.pending(STREAM, GROUP).getTotalPendingMessages()).isEqualTo(54);
            Thread.sleep(61_100); // Exercise the actual 60 second minimum idle time.
            var restart = new OrderEventStreamConsumer(redis, events, new ObjectMapper(), ledger);
            restart.recoverPending();
            assertThat(stream.pending(STREAM, GROUP).getTotalPendingMessages()).isEqualTo(4);
            restart.recoverPending();
            assertThat(stream.pending(STREAM, GROUP).getTotalPendingMessages()).isZero();
            assertThat(stream.size(QUARANTINE)).isEqualTo(3L);
            assertThat(stream.size(STREAM)).isEqualTo(56L);

            var sql = new JdbcTemplate(lab.database());
            assertThat(sql.queryForObject("SELECT count(*) FROM t_event_inbox WHERE result='VERIFIED'",
                    Integer.class)).isOne();
            assertThat(sql.queryForObject("SELECT count(*) FROM t_event_quarantine", Integer.class)).isEqualTo(3);
            assertThat(sql.queryForObject("SELECT count(*) FROM t_outbox_event", Integer.class)).isOne();
            assertThat(sql.queryForObject("SELECT count(*) FROM t_order", Integer.class)).isOne();
            assertThat(sql.queryForObject("SELECT stock FROM t_product_sku WHERE id=?", Integer.class,
                    fixture.id)).isEqualTo(3);
        }
    }
}
