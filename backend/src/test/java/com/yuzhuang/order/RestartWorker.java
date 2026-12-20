package com.yuzhuang.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.infrastructure.redis.RedisStreamConfig;
import com.yuzhuang.order.consumer.OrderEventStreamConsumer;
import com.yuzhuang.outbox.mapper.OutboxEventMapper;
import com.yuzhuang.outbox.publisher.OutboxSweeper;
import com.yuzhuang.outbox.service.DeliveryLedger;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.DataInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static com.yuzhuang.infrastructure.redis.RedisStreamConstants.GROUP_ORDER_DISPATCH;
import static com.yuzhuang.infrastructure.redis.RedisStreamConstants.STREAM_ORDER_EVENTS;
import static org.assertj.core.api.Assertions.assertThat;

/** Child JVM only. No application URL, config file, profile or connection string is accepted. */
final class RestartWorker {
    enum Step {
        AFTER_APPEND(71), AFTER_READ(72), BEFORE_ACK(73), TAKE_OVER(0);
        final int exit;
        Step(int exit) { this.exit = exit; }
    }

    private static final String STREAM = STREAM_ORDER_EVENTS;
    private static final String GROUP = GROUP_ORDER_DISPATCH;
    private static final String HOST = "127.0.0.1";

    public static void main(String[] args) {
        try (var input = new DataInputStream(System.in)) {
            var step = Step.valueOf(args[0]);
            long parent = input.readLong();
            assertThat(ProcessHandle.current().parent().orElseThrow().pid()).isEqualTo(parent);
            int port = input.readInt();
            Path cluster = Path.of(input.readUTF()).toRealPath();
            assertThat(cluster.startsWith(Path.of("").toRealPath())).isTrue();
            var db = new DriverManagerDataSource("jdbc:postgresql://" + HOST + ":" + port +
                    "/postgres?sslmode=disable&connectTimeout=4&socketTimeout=15", "fixture_owner", input.readUTF());
            var sql = new JdbcTemplate(db);
            assertThat(Files.isSameFile(cluster, Path.of(sql.queryForObject("SHOW data_directory", String.class))))
                    .isTrue();
            var settings = new RedisStandaloneConfiguration(HOST, input.readInt());
            String broker = input.readUTF();
            settings.setPassword(input.readUTF());
            var factory = new LettuceConnectionFactory(settings);
            try {
                factory.afterPropertiesSet();
                try (var connection = factory.getConnection()) {
                    assertThat(connection.serverCommands().info("server").getProperty("process_id")).isEqualTo(broker);
                }
                var fixture = new OfflineCommerceTest();
                // Reuse the transactional Spring ledger context without seeding another SKU per process.
                fixture.factory = new MybatisSqlSessionFactoryBuilder().build(new MybatisConfiguration(
                        new Environment("restart", new JdbcTransactionFactory(), db)));
                try (var ctx = OfflineOutboxTest.deliveryContext(fixture)) {
                    StringRedisTemplate redis = step == Step.BEFORE_ACK ? stopAtAck(factory) :
                            new StringRedisTemplate(factory);
                    exercise(step, redis, ctx.getBean(OutboxEventMapper.class), ctx.getBean(DeliveryLedger.class));
                }
            } finally {
                factory.destroy();
            }
            if (step != Step.TAKE_OVER) throw new AssertionError("Expected crash boundary was not reached");
        } catch (Throwable failure) {
            // Do not echo connection properties, event data or arbitrary driver errors.
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                System.out.println("RESTART09 failure=" + cause.getClass().getName());
                for (var frame : cause.getStackTrace()) {
                    if (frame.getClassName().startsWith(RestartWorker.class.getName())) {
                        System.out.println("RESTART09 frame=" + frame.getMethodName() + ":" + frame.getLineNumber());
                    }
                }
            }
            System.exit(1);
        }
    }

    private static void exercise(Step step, StringRedisTemplate redis, OutboxEventMapper events,
                                 DeliveryLedger ledger) throws Exception {
        var consumer = new OrderEventStreamConsumer(redis, events, new ObjectMapper(), ledger);
        StreamOperations<String, String, Object> stream = redis.opsForStream();
        var worker = Consumer.from(GROUP, consumer.consumerName());
        var offset = StreamOffset.create(STREAM, ReadOffset.lastConsumed());
        switch (step) {
            case AFTER_APPEND -> {
                var mapper = before(OutboxEventMapper.class, events, "markPublished", () -> halt(step));
                new OutboxSweeper(redis, mapper).publishPendingBatch(1, 3);
            }
            case AFTER_READ -> {
                assertThat(new OutboxSweeper(redis, events).publishPendingBatch(3, 3)).isEqualTo(2);
                ReflectionTestUtils.invokeMethod(new RedisStreamConfig(), "ensureConsumerGroup", redis);
                var early = stream.read(worker, StreamReadOptions.empty().count(1), offset);
                assertThat(early).hasSize(1);
                consumer.onMessage(early.get(0)); // Its publisher stopped before markPublished. Keep it pending.
                assertThat(stream.read(worker, StreamReadOptions.empty().count(1), offset)).hasSize(1);
                halt(step);
            }
            case BEFORE_ACK -> {
                var read = stream.read(worker, StreamReadOptions.empty().count(1), offset);
                assertThat(read).hasSize(1);
                consumer.onMessage(read.get(0)); // The template stops at the actual ACK call.
            }
            case TAKE_OVER -> {
                var abandoned = events.selectClaimableBatch(3, 3, events.databaseNow());
                assertThat(abandoned).isEmpty();
                var original = events.selectList(null).stream().filter(e -> "PENDING".equals(e.getStatus()))
                        .findFirst().orElseThrow();
                var oldRecord = stream.range(STREAM, Range.unbounded()).get(0).getId().getValue();
                assertThat(new OutboxSweeper(redis, events).publishPendingBatch(3, 3)).isZero();
                consumer.recoverPending();
                assertThat(stream.pending(STREAM, GROUP).getTotalPendingMessages()).isEqualTo(3);
                long start = System.nanoTime();
                while (events.databaseNow().isBefore(original.getLeaseUntil())) pause(start);
                var mapper = before(OutboxEventMapper.class, events, "markPublished", () -> {
                    // Replay the old owner's commands while the successor still holds a live lease.
                    var now = events.databaseNow();
                    assertThat(events.markPublished(original.getId(), original.getInstanceId(), now, oldRecord))
                            .isZero();
                    assertThat(events.recordPublishFailure(original.getId(), 3, original.getInstanceId(), now,
                            now.plusSeconds(1))).isZero();
                    System.out.println("RESTART09 staleSuccess=0 staleFailure=0");
                });
                assertThat(new OutboxSweeper(redis, mapper).publishPendingBatch(3, 3)).isOne();
                var duplicate = stream.read(worker, offset);
                assertThat(duplicate).hasSize(1);
                consumer.onMessage(duplicate.get(0)); // Newer copy finishes before abandoned XCLAIM.
                assertThat(events.selectById(original.getId()).getStatus()).isEqualTo("PROCESSED");
                assertThat(stream.pending(STREAM, GROUP).getTotalPendingMessages()).isEqualTo(3);
                for (;;) {
                    var page = stream.pending(STREAM, GROUP, Range.unbounded(), 4);
                    assertThat(page.size()).isEqualTo(3);
                    long minIdle = page.stream().mapToLong(p -> p.getElapsedTimeSinceLastDelivery().toMillis())
                            .min().orElseThrow();
                    if (minIdle >= 60_000) {
                        System.out.printf("RESTART09 youngestIdleMs=%d waitedMs=%d%n", minIdle,
                                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                        break;
                    }
                    pause(start);
                }
                consumer.recoverPending();
                assertThat(stream.pending(STREAM, GROUP).getTotalPendingMessages()).isZero();
                consumer.recoverPending();
                assertThat(new OutboxSweeper(redis, events).publishPendingBatch(3, 3)).isZero();
            }
        }
    }

    private static void pause(long start) throws InterruptedException {
        if (System.nanoTime() - start > Duration.ofSeconds(90).toNanos()) throw new AssertionError("Clock timeout");
        Thread.sleep(450);
    }

    private static void halt(Step step) {
        Runtime.getRuntime().halt(step.exit);
    }

    private static StringRedisTemplate stopAtAck(LettuceConnectionFactory factory) {
        return new StringRedisTemplate(factory) {
            @Override
            @SuppressWarnings("unchecked")
            public <HK, HV> StreamOperations<String, HK, HV> opsForStream() {
                return before(StreamOperations.class, super.opsForStream(), "acknowledge", () -> halt(Step.BEFORE_ACK));
            }
        };
    }

    /** Stop at a specific call site. All preceding SQL, Stream and transaction operations are real. */
    private static <T> T before(Class<T> type, T target, String operation, Runnable fault) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (operation.equals(method.getName())) fault.run();
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException error) {
                throw error.getCause();
            }
        }));
    }
}
