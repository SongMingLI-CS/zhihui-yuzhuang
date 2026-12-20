package com.yuzhuang.order;

import com.yuzhuang.infrastructure.redis.RedisStreamConstants;
import com.yuzhuang.order.consumer.OrderEventStreamConsumer;
import com.yuzhuang.outbox.entity.OutboxEvent;
import com.yuzhuang.outbox.mapper.OutboxEventMapper;
import com.yuzhuang.outbox.publisher.OutboxSweeper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** H2 mapper and a synthetic Stream boundary. This does not start Redis or Spring. */
class OfflineOutboxTest {
    private static final String STREAM = RedisStreamConstants.STREAM_ORDER_EVENTS;
    private static final String GROUP = RedisStreamConstants.GROUP_ORDER_DISPATCH;
    private static final String QUARANTINE = "stream:order:quarantine";
    private static final RecordId ID = RecordId.of("20-0");
    private final OfflineCommerceTest fixture = new OfflineCommerceTest();
    private OutboxEventMapper events;
    private StringRedisTemplate redis;
    private StreamOperations<String, Object, Object> ops;
    private OrderEventStreamConsumer consumer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        fixture.setup();
        events = fixture.events;
        redis = mock(StringRedisTemplate.class);
        ops = mock(StreamOperations.class);
        when(redis.opsForStream()).thenReturn(ops);
        consumer = new OrderEventStreamConsumer(redis, events);
    }

    @AfterEach
    void close() throws Exception {
        fixture.close();
    }

    private OutboxEvent insert(String state) {
        String order = "ord-" + UUID.randomUUID();
        var event = OutboxEvent.builder().tenantId("shop-a").aggregateType("ORDER").aggregateId(order)
                .eventType("ORDER_CREATED").status(state).retryCount(0).createdAt(LocalDateTime.now())
                .payload("{\"tenantId\":\"shop-a\",\"eventType\":\"ORDER_CREATED\",\"orderNo\":\"" + order + "\"}")
                .build();
        events.insert(event);
        return event;
    }

    private MapRecord<String,String,Object> message(OutboxEvent event) {
        return MapRecord.create(STREAM, Map.<String,Object>of("eventId",event.getId().toString(),
                "payload",event.getPayload())).withId(ID);
    }

    @Test
    void pendingDeliveryCannotBeConsumedUntilPublished() {
        var row = insert("PENDING");
        consumer.onMessage(message(row));
        assertThat(events.selectById(row.getId()).getStatus()).isEqualTo("PENDING");
        verify(ops,never()).acknowledge(eq(STREAM),eq(GROUP),eq(ID));
        when(ops.add(eq(STREAM),anyMap())).thenReturn(ID);
        assertThat(new OutboxSweeper(redis,events).publishPendingBatch(5,3)).isEqualTo(1);
        when(ops.acknowledge(eq(STREAM),eq(GROUP),eq(ID))).thenReturn(1L);
        consumer.onMessage(message(row));
        assertThat(events.selectById(row.getId()).getStatus()).isEqualTo("PROCESSED");
        verify(ops).acknowledge(eq(STREAM),eq(GROUP),eq(ID));
    }

    @Test
    void missingStreamReceiptCountsAsAPublishFailure() {
        var row = insert("PENDING");
        var sweeper = new OutboxSweeper(redis,events);
        assertThat(sweeper.publishPendingBatch(5,2)).isZero();
        var delayed = events.selectById(row.getId());
        assertThat(delayed.getRetryCount()).isEqualTo(1);
        assertThat(delayed.getNextAttemptAt()).isNotNull();
        var early = delayed.getNextAttemptAt().minusSeconds(1);
        assertThat(events.selectClaimableBatch(5,2,early)).isEmpty();
        assertThat(events.claimById(row.getId(),early,early.plusSeconds(60),"early",2)).isZero();
        delayed.setNextAttemptAt(events.databaseNow().minusSeconds(1));
        events.updateById(delayed);
        assertThat(sweeper.publishPendingBatch(5,2)).isZero();
        assertThat(events.selectById(row.getId()).getStatus()).isEqualTo("FAILED");
        assertThat(sweeper.publishPendingBatch(5,2)).isZero();
        verify(ops,times(2)).add(eq(STREAM),anyMap());
    }

    @Test
    void inconsistentPayloadCannotConsumeAnUnrelatedRow() {
        var row = insert("PUBLISHED");
        row.setPayload(row.getPayload().replace("shop-a","shop-b"));
        consumer.onMessage(message(row));
        assertThat(events.selectById(row.getId()).getStatus()).isEqualTo("PUBLISHED");
        verify(ops).add(eq(QUARANTINE),argThat((Map<Object,Object> m) ->
                m.size()==2 && ID.getValue().equals(m.get("recordId")) && "payload_mismatch".equals(m.get("reason"))));
        verify(ops,never()).acknowledge(eq(STREAM),eq(GROUP),eq(ID));
    }

    @Test
    void malformedStreamInputNeedsAQuarantineReceiptBeforeAck() {
        var malformed=MapRecord.create(STREAM,Map.<String,Object>of("eventId","invalid")).withId(ID);
        when(ops.add(eq(QUARANTINE),anyMap())).thenReturn(null,RecordId.of("21-0"));
        consumer.onMessage(malformed);
        verify(ops,never()).acknowledge(eq(STREAM),eq(GROUP),eq(ID));
        consumer.onMessage(malformed);
        verify(ops).acknowledge(eq(STREAM),eq(GROUP),eq(ID));
    }

    @Test
    void failedAckCanBeRetriedAfterProcessingWithoutASecondTransition() {
        var row=insert("PUBLISHED");
        when(ops.acknowledge(eq(STREAM),eq(GROUP),eq(ID)))
                .thenThrow(new IllegalStateException("offline")).thenReturn(1L);
        consumer.onMessage(message(row));
        assertThat(events.selectById(row.getId()).getStatus()).isEqualTo("PROCESSED");
        consumer.onMessage(message(row));
        verify(ops,times(2)).acknowledge(eq(STREAM),eq(GROUP),eq(ID));
        assertThat(events.selectById(row.getId()).getStatus()).isEqualTo("PROCESSED");
    }

    @Test
    void emptyTenantCollectionReturnsNothing() {
        insert("PUBLISHED");
        assertThat(events.selectEventsAfter(List.of(),0L,20)).isEmpty();
        assertThat(events.selectEventsAfter(null,0L,20)).hasSize(1);
        assertThat(events.selectEventsAfter(List.of("shop-b"),0L,20)).isEmpty();
    }

    @Test
    void expiredLeaseCannotFinalizeOrSpendAnotherClaimantsRetryBudget() {
        var event = insert("PENDING");
        var t = LocalDateTime.of(2026,1,1,1,0);
        var id = event.getId();
        assertThat(events.claimById(id,t,t.plusSeconds(2),"first",3)).isEqualTo(1);
        assertThat(events.markPublished(id,"first",t.plusSeconds(2),"18-0")).isZero();
        assertThat(events.claimById(id,t.plusSeconds(2),t.plusSeconds(7),"second",3)).isEqualTo(1);
        assertThat(events.recordPublishFailure(id,3,"first",t.plusSeconds(3),t.plusSeconds(5))).isZero();
        assertThat(events.markPublished(id,"first",t.plusSeconds(3),"19-0")).isZero();
        assertThat(events.selectById(id).getInstanceId()).isEqualTo("second");
        assertThat(events.selectById(id).getRetryCount()).isZero();
        assertThat(events.markPublished(id,"second",t.plusSeconds(3),"20-0")).isEqualTo(1);
        assertThat(events.markProcessed(event)).isEqualTo(1);
        assertThat(events.markProcessed(event)).isZero();
    }

    @Test
    void claimSkipsFreshEntriesAndHandlesAbandonedDeliveries() {
        var event = insert("PUBLISHED");
        var abandoned = Consumer.from(GROUP,"old-worker");
        var pending = new PendingMessages(GROUP,List.of(
                new PendingMessage(RecordId.of("19-0"),abandoned,Duration.ofSeconds(1),1),
                new PendingMessage(ID,abandoned,Duration.ofSeconds(90),2)));
        assertThat(consumer.consumerName()).isNotEqualTo(new OrderEventStreamConsumer(redis,events).consumerName());
        when(ops.pending(eq(STREAM),eq(GROUP),any(Range.class),anyLong())).thenReturn(pending);
        when(ops.claim(eq(STREAM),eq(GROUP),eq(consumer.consumerName()),eq(Duration.ofSeconds(60)),eq(ID)))
                .thenReturn(List.of(MapRecord.create(STREAM,Map.<Object,Object>copyOf(message(event).getValue())).withId(ID)));
        when(ops.acknowledge(eq(STREAM),eq(GROUP),eq(ID))).thenReturn(1L);
        consumer.recoverPending();
        verify(ops).acknowledge(eq(STREAM),eq(GROUP),eq(ID));
        assertThat(events.selectById(event.getId()).getStatus()).isEqualTo("PROCESSED");
    }

    @Test
    void acknowledgementFailureIsNotRetriedAsAnXaddFailure() {
        var event = insert("PENDING");
        var unstable = spy(events);
        when(ops.add(eq(STREAM),anyMap())).thenReturn(ID);
        doThrow(new IllegalStateException("write outcome unknown")).when(unstable)
                .markPublished(eq(event.getId()),anyString(),any(LocalDateTime.class),anyString());
        assertThat(new OutboxSweeper(redis,unstable).publishPendingBatch(1,2)).isZero();
        assertThat(events.selectById(event.getId()).getRetryCount()).isZero();
        assertThat(events.selectById(event.getId()).getLeaseUntil()).isNotNull();
    }

    @Test
    void recoveryWalksPastAFreshPageAndWrapsAfterAShortPage() {
        var row = insert("PUBLISHED");
        var old = Consumer.from(GROUP, "old-worker");
        var first = new PendingMessages(GROUP, java.util.stream.IntStream.rangeClosed(1, 50)
                .mapToObj(seq -> new PendingMessage(RecordId.of("19-" + seq), old, Duration.ofSeconds(1), 1))
                .toList());
        var second = new PendingMessages(GROUP, List.of(
                new PendingMessage(RecordId.of("19-50"), old, Duration.ofSeconds(61), 1),
                new PendingMessage(ID, old, Duration.ofSeconds(60), 1)));
        when(ops.pending(STREAM, GROUP, Range.unbounded(), 50L)).thenReturn(first);
        when(ops.pending(STREAM, GROUP, Range.rightUnbounded(Range.Bound.inclusive("19-50")), 51L))
                .thenReturn(second);
        when(ops.claim(eq(STREAM), eq(GROUP), eq(consumer.consumerName()), eq(Duration.ofSeconds(60)), eq(ID)))
                .thenReturn(List.of(MapRecord.create(STREAM, Map.<Object,Object>copyOf(message(row).getValue())).withId(ID)));
        when(ops.acknowledge(eq(STREAM), eq(GROUP), eq(ID))).thenReturn(1L);
        consumer.recoverPending();
        assertThat(events.selectById(row.getId()).getStatus()).isEqualTo("PUBLISHED");
        consumer.recoverPending();
        consumer.recoverPending();
        verify(ops, times(2)).pending(STREAM, GROUP, Range.unbounded(), 50L);
        verify(ops).pending(STREAM, GROUP, Range.rightUnbounded(Range.Bound.inclusive("19-50")), 51L);
        verify(ops).acknowledge(eq(STREAM), eq(GROUP), eq(ID));
        assertThat(events.selectById(row.getId()).getStatus()).isEqualTo("PROCESSED");
    }

    @Test
    void matchingFailedEventRequiresReconciliationAndSuccessfulDuplicatesAreAcknowledged() {
        var failed = insert("FAILED");
        consumer.onMessage(message(failed));
        verify(ops, never()).acknowledge(eq(STREAM), eq(GROUP), eq(ID));
        assertThat(events.selectById(failed.getId()).getStatus()).isEqualTo("FAILED");
        var done = insert("PROCESSED");
        when(ops.acknowledge(eq(STREAM), eq(GROUP), eq(ID))).thenReturn(1L);
        consumer.onMessage(message(done));
        verify(ops).acknowledge(eq(STREAM), eq(GROUP), eq(ID));
        assertThat(events.selectById(done.getId()).getStatus()).isEqualTo("PROCESSED");
    }

    private long total(String table) throws Exception {
        try (var query = fixture.db.getConnection().createStatement();
             var rows = query.executeQuery("SELECT count(*) FROM " + table)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    @Test
    void sameBusinessEventWithTwoStreamIdsProducesOneDurableReceipt() throws Exception {
        var row = insert("PUBLISHED");
        when(ops.acknowledge(eq(STREAM),eq(GROUP),any(RecordId.class))).thenReturn(1L);
        consumer.onMessage(message(row));
        consumer.onMessage(message(row).withId(RecordId.of("25-0")));
        assertThat(total("t_event_inbox")).isOne();
        assertThat(total("t_event_quarantine")).isZero();
        verify(ops,times(2)).acknowledge(eq(STREAM),eq(GROUP),any(RecordId.class));
        try (var s = fixture.db.getConnection().createStatement();
             var rs = s.executeQuery("SELECT tenant_id, event_id, first_stream_id, result FROM t_event_inbox")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("shop-a");
            assertThat(rs.getLong(2)).isEqualTo(row.getId());
            assertThat(rs.getString(3)).isEqualTo("20-0");
            assertThat(rs.getString(4)).isEqualTo("VERIFIED");
        }
    }

    @Test
    void malformedDeliveryIsDurableAndRepeatSafeWithoutStoringTheBody() throws Exception {
        var row = insert("PUBLISHED");
        row.setPayload("fixture-invalid");
        when(ops.add(eq(QUARANTINE),anyMap())).thenReturn(RecordId.of("25-0"));
        consumer.onMessage(message(row));
        consumer.onMessage(message(row));
        assertThat(total("t_event_quarantine")).isOne();
        assertThat(total("t_event_inbox")).isZero();
        try (var s = fixture.db.getConnection().createStatement();
             var rs = s.executeQuery("SELECT event_id, reason, attempts FROM t_event_quarantine")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong(1)).isEqualTo(row.getId());
            assertThat(rs.getString(2)).isEqualTo("payload_mismatch");
            assertThat(rs.getInt(3)).isEqualTo(2);
        }
    }

    @Test
    void missingReceiptTablePreventsAcknowledgement() throws Exception {
        var row = insert("PUBLISHED");
        try (var s = fixture.db.getConnection().createStatement()) {
            s.execute("DROP TABLE t_event_inbox");
        }
        consumer.onMessage(message(row));
        verify(ops,never()).acknowledge(eq(STREAM),eq(GROUP),eq(ID));
        assertThat(events.selectById(row.getId()).getStatus()).isEqualTo("PUBLISHED");
    }

    @Test
    void timeOfPublicationAndConfirmedRecordAreBoundToTheLease() throws Exception {
        var row = insert("PENDING");
        when(ops.add(eq(STREAM),anyMap())).thenReturn(ID);
        assertThat(new OutboxSweeper(redis,events).publishPendingBatch(5,3)).isOne();
        try (var s = fixture.db.getConnection().createStatement();
             var rs = s.executeQuery("SELECT stream_id, published_at, delivery_generation FROM t_outbox_event")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("20-0");
            assertThat(rs.getTimestamp(2)).isNotNull();
            assertThat(rs.getLong(3)).isOne();
        }
        assertThat(events.selectById(row.getId()).getStatus()).isEqualTo("PUBLISHED");
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @org.springframework.transaction.annotation.EnableTransactionManagement
    static class TxConfig {}

    static org.springframework.context.annotation.AnnotationConfigApplicationContext deliveryContext(
            OfflineCommerceTest f) {
        var ds = f.factory.getConfiguration().getEnvironment().getDataSource();
        var config = new com.baomidou.mybatisplus.core.MybatisConfiguration(
                new org.apache.ibatis.mapping.Environment("receipts",
                        new org.mybatis.spring.transaction.SpringManagedTransactionFactory(), ds));
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(OutboxEventMapper.class);
        var template = new org.mybatis.spring.SqlSessionTemplate(
                new com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder().build(config));
        var ctx = new org.springframework.context.annotation.AnnotationConfigApplicationContext();
        ctx.register(TxConfig.class);
        ctx.registerBean(org.springframework.transaction.PlatformTransactionManager.class,
                () -> new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        ctx.registerBean(OutboxEventMapper.class, () -> template.getMapper(OutboxEventMapper.class));
        ctx.registerBean(com.yuzhuang.outbox.service.DeliveryLedger.class);
        ctx.refresh();
        return ctx;
    }

    @Test
    void sqlReceiptRollsBackWhenTheFinalTransitionFailsAndCommitsBeforeAck() {
        var event = insert("PUBLISHED");
        fixture.db.commit();
        try (var ctx = deliveryContext(fixture)) {
            var ledger = ctx.getBean(com.yuzhuang.outbox.service.DeliveryLedger.class);
            var sql = new org.springframework.jdbc.core.JdbcTemplate(
                    fixture.factory.getConfiguration().getEnvironment().getDataSource());
            var live = new OrderEventStreamConsumer(redis,ctx.getBean(OutboxEventMapper.class),
                    new com.fasterxml.jackson.databind.ObjectMapper(),ledger);
            sql.execute("ALTER TABLE t_outbox_event ADD CONSTRAINT fixture_receipt_fault CHECK (status <> 'PROCESSED')");
            live.onMessage(message(event));
            assertThat(sql.queryForObject("SELECT count(*) FROM t_event_inbox",Integer.class)).isZero();
            verify(ops,never()).acknowledge(eq(STREAM),eq(GROUP),eq(ID));
            sql.execute("ALTER TABLE t_outbox_event DROP CONSTRAINT fixture_receipt_fault");
            when(ops.acknowledge(eq(STREAM),eq(GROUP),eq(ID))).thenAnswer(invocation -> {
                assertThat(org.springframework.transaction.support.TransactionSynchronizationManager
                        .isActualTransactionActive()).isFalse();
                assertThat(sql.queryForObject("SELECT count(*) FROM t_event_inbox",Integer.class)).isOne();
                assertThat(sql.queryForObject("SELECT status FROM t_outbox_event",String.class)).isEqualTo("PROCESSED");
                return 1L;
            });
            live.onMessage(message(event));
            verify(ops).acknowledge(eq(STREAM),eq(GROUP),eq(ID));
        }
    }

    @Test
    void simultaneousConsumersShareOneReceiptUnderSpringTransactions() throws Exception {
        var event = insert("PUBLISHED");
        fixture.db.commit();
        try (var ctx = deliveryContext(fixture)) {
            var ledger = ctx.getBean(com.yuzhuang.outbox.service.DeliveryLedger.class);
            var start = new java.util.concurrent.CountDownLatch(1);
            var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
            try {
                var jobs = java.util.stream.IntStream.range(0,4).mapToObj(i -> pool.submit(() -> {
                    start.await();
                    return ledger.receive(event, "31-" + i);
                })).toList();
                start.countDown();
                for (var job : jobs) {
                    assertThat(job.get(12, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(total("t_event_inbox")).isOne();
            assertThat(events.selectById(event.getId()).getStatus()).isEqualTo("PROCESSED");
        }
    }
}
