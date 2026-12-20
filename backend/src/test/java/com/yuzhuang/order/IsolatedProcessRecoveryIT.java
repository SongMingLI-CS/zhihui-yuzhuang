package com.yuzhuang.order;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.yuzhuang.infrastructure.redis.RedisStreamConstants.GROUP_ORDER_DISPATCH;
import static com.yuzhuang.infrastructure.redis.RedisStreamConstants.STREAM_ORDER_EVENTS;
import static org.assertj.core.api.Assertions.assertThat;

/** Opt in with -Dtest=IsolatedProcessRecoveryIT and the two DeliveryLab executable paths. */
class IsolatedProcessRecoveryIT {
    private static final String STREAM = STREAM_ORDER_EVENTS;
    private static final String GROUP = GROUP_ORDER_DISPATCH;

    @Test
    void abruptWorkersLeaveRecoverableSqlAndStreamState(@TempDir Path root) throws Exception {
        var args = classPathFile(root);
        try (var lab = new DeliveryLab(root)) {
            lab.start();
            seed(lab);
            var sql = new JdbcTemplate(lab.database());
            StreamOperations<String, String, Object> stream = lab.redis().opsForStream();

            worker(args, lab, RestartWorker.Step.AFTER_APPEND);
            assertThat(stream.size(STREAM)).isEqualTo(1L);
            assertThat(sql.queryForObject("""
                    SELECT count(*) FROM t_outbox_event WHERE status='PENDING'
                      AND instance_id IS NOT NULL AND stream_id IS NULL AND delivery_generation=1
                      AND lease_until > LOCALTIMESTAMP AND lease_until - claimed_at = interval '60 seconds'
                    """, Integer.class)).isOne();
            assertThat(receipts(sql)).isZero();

            worker(args, lab, RestartWorker.Step.AFTER_READ);
            assertThat(stream.size(STREAM)).isEqualTo(3L);
            assertThat(stream.pending(STREAM, GROUP).getTotalPendingMessages()).isEqualTo(2);
            assertThat(states(sql)).containsExactly("PENDING", "PUBLISHED", "PUBLISHED");
            assertThat(receipts(sql)).isZero();

            worker(args, lab, RestartWorker.Step.BEFORE_ACK);
            var pending = stream.pending(STREAM, GROUP);
            assertThat(pending.getTotalPendingMessages()).isEqualTo(3);
            assertThat(pending.getPendingMessagesPerConsumer()).hasSize(2);
            assertThat(states(sql)).containsExactly("PENDING", "PUBLISHED", "PROCESSED");
            assertThat(receipts(sql)).isOne();
            var committed = sql.queryForMap("SELECT * FROM t_event_inbox");

            worker(args, lab, RestartWorker.Step.TAKE_OVER);
            assertThat(stream.pending(STREAM, GROUP).getTotalPendingMessages()).isZero();
            var records = stream.range(STREAM, Range.unbounded());
            assertThat(records).hasSize(4);
            assertThat(records.get(3).getValue()).isEqualTo(records.get(0).getValue());
            assertThat(records.get(3).getId()).isNotEqualTo(records.get(0).getId());
            var ids = sql.queryForList("SELECT id::text FROM t_outbox_event ORDER BY id", String.class);
            assertThat(ids).hasSize(3);
            assertThat(records).extracting(r -> r.getValue().get("eventId"))
                    .containsExactly(ids.get(0), ids.get(1), ids.get(2), ids.get(0));
            assertThat(states(sql)).containsExactly("PROCESSED", "PROCESSED", "PROCESSED");
            assertThat(sql.queryForList("SELECT delivery_generation FROM t_outbox_event ORDER BY id",
                    Long.class)).containsExactly(2L, 1L, 1L);
            assertThat(receipts(sql)).isEqualTo(3);
            assertThat(sql.queryForList("SELECT * FROM t_event_inbox")).contains(committed);
            assertThat(sql.queryForList("SELECT first_stream_id FROM t_event_inbox ORDER BY event_id",
                    String.class)).containsExactly(records.get(3).getId().getValue(),
                    records.get(1).getId().getValue(), records.get(2).getId().getValue());
            assertThat(sql.queryForObject("""
                    SELECT count(*) FROM t_event_inbox i JOIN t_outbox_event e
                      ON i.event_id=e.id AND i.tenant_id=e.tenant_id AND i.aggregate_id=e.aggregate_id
                      AND i.event_type=e.event_type AND i.first_stream_id=e.stream_id
                    WHERE i.subscriber=? AND i.result='VERIFIED' AND e.retry_count=0 AND e.instance_id IS NULL
                      AND e.claimed_at IS NULL AND e.lease_until IS NULL AND e.next_attempt_at IS NULL
                    """, Integer.class, GROUP)).isEqualTo(3);
            assertThat(sql.queryForObject("SELECT count(*) FROM t_event_quarantine", Integer.class)).isZero();
            assertThat(sql.queryForObject("SELECT count(*) FROM t_order", Integer.class)).isEqualTo(3);
            assertThat(sql.queryForObject("SELECT count(*) FROM t_order_item", Integer.class)).isEqualTo(3);
            assertThat(sql.queryForObject("SELECT stock FROM t_product_sku", Integer.class)).isOne();
            System.out.println("RESTART09 stream=4 pending=0 generations=2,1,1 verified=3 orders=3 items=3 stock=1");
        }
    }

    private static void seed(DeliveryLab lab) throws Exception {
        var fixture = new OfflineCommerceTest();
        try {
            fixture.setupWith(lab.database());
            for (int n = 0; n < 3; n++) {
                fixture.checkout.checkout(OfflineCommerceTest.request(fixture.id), "restart-order-" + n);
                fixture.db.commit();
            }
        } finally {
            fixture.close();
        }
    }

    private static int receipts(JdbcTemplate sql) {
        return sql.queryForObject("SELECT count(*) FROM t_event_inbox", Integer.class);
    }

    private static List<String> states(JdbcTemplate sql) {
        return sql.queryForList("SELECT status FROM t_outbox_event ORDER BY id", String.class);
    }

    private static Path classPathFile(Path root) throws IOException {
        // A normal Maven test class path can exceed the Windows command line limit.
        var raw = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var cp = Arrays.stream(raw.split(Pattern.quote(File.pathSeparator)))
                .map(p -> Path.of(p).toAbsolutePath().normalize().toString().replace('\\', '/'))
                .collect(Collectors.joining(File.pathSeparator));
        if (cp.matches("(?s).*[\"\r\n].*")) throw new IOException("Invalid fixture class path");
        return Files.writeString(root.resolve("worker.args"), "-cp\n\"" + cp + "\"\n");
    }

    private static void worker(Path args, DeliveryLab lab, RestartWorker.Step step) throws Exception {
        var root = args.getParent();
        var java = Path.of(System.getProperty("java.home"), "bin",
                File.separatorChar == '\\' ? "java.exe" : "java");
        var builder = new ProcessBuilder(java.toString(), "-Djava.io.tmpdir=" + root,
                "-Duser.home=" + root, "@" + args, RestartWorker.class.getName(), step.name())
                .directory(root.toFile()).redirectErrorStream(true);
        var env = builder.environment();
        env.keySet().removeIf(k -> !k.equalsIgnoreCase("SystemRoot") && !k.equalsIgnoreCase("WINDIR")
                && !k.equalsIgnoreCase("SystemDrive") && !k.equalsIgnoreCase("COMSPEC"));
        for (String key : List.of("HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "TEMP", "TMP", "TMPDIR")) {
            env.put(key, root.toString());
        }
        var process = builder.start();
        try {
            // Drain concurrently. A verbose logging profile must never fill the pipe and freeze the child.
            var output = CompletableFuture.runAsync(() -> {
                try (var lines = process.inputReader()) {
                    lines.lines().filter(line -> line.startsWith("RESTART09 ")).forEach(System.out::println);
                } catch (IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
            // These transient proofs belong to DeliveryLab alone. Keep them off disk and argv.
            try (var out = new DataOutputStream(process.getOutputStream())) {
                var db = lab.database();
                var settings = ((LettuceConnectionFactory) lab.redis().getRequiredConnectionFactory())
                        .getStandaloneConfiguration();
                var sql = new JdbcTemplate(db);
                out.writeLong(ProcessHandle.current().pid());
                out.writeInt(sql.queryForObject("SELECT inet_server_port()", Integer.class));
                out.writeUTF(sql.queryForObject("SHOW data_directory", String.class));
                out.writeUTF(db.getPassword());
                out.writeInt(settings.getPort());
                try (var connection = lab.redis().getRequiredConnectionFactory().getConnection()) {
                    out.writeUTF(connection.serverCommands().info("server").getProperty("process_id"));
                }
                out.writeUTF(new String(settings.getPassword().get()));
            }
            if (!process.waitFor(145, TimeUnit.SECONDS)) throw new AssertionError("Timeout in " + step);
            output.get(10, TimeUnit.SECONDS);
            System.out.printf("RESTART09 step=%s pid=%d exit=%d%n", step, process.pid(), process.exitValue());
            assertThat(process.exitValue()).as("worker %s", step).isEqualTo(step.exit);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            }
            process.getInputStream().close();
        }
    }
}
