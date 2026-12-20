package com.yuzhuang.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.auth.context.AuthPrincipal;
import com.yuzhuang.auth.security.JwtService;
import com.yuzhuang.config.AppEnvironment;
import com.yuzhuang.event.controller.EventStreamController;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/** Real HTTP, two application contexts, one isolated database, one loopback proxy and native EventSource. */
class IsolatedEventStreamIT {
    private static final String HOST = "127.0.0.1";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String runId = UUID.randomUUID().toString();
    private final String signing = UUID.randomUUID().toString();
    private final AuthPrincipal actor = AuthPrincipal.builder().userId(81L).username("fixture")
            .tenantId("stream-a").role("GOVERNMENT").securityRevision(0L).build();

    @Test
    void reconnectAcrossInstancesAndReconcileAuthorizedWindow(@TempDir Path root) throws Exception {
        try (var lab = new DeliveryLab(root)) {
            lab.start();
            var sql = new JdbcTemplate(lab.database());
            sql.execute("INSERT INTO t_tenant(tenant_id,name) VALUES ('stream-a','A'),('stream-b','B'),('stream-c','C')");
            sql.execute("""
                    INSERT INTO t_user(id,tenant_id,username,password_hash,display_name,role,must_change_password)
                    VALUES (81,'stream-a','fixture','unused','Synthetic','GOVERNMENT',false)
                    """);
            sql.execute("INSERT INTO t_gov_scope(user_id,scope_type,scope_value) "
                    + "VALUES (81,'TENANT','stream-a'),(81,'TENANT','stream-b')");
            sql.execute("TRUNCATE t_outbox_event RESTART IDENTITY CASCADE");
            many(sql, 105);
            try (Connection late = lab.database().getConnection()) {
                late.setAutoCommit(false);
                try {
                    try (var hold = late.createStatement()) {
                        hold.executeUpdate("INSERT INTO t_outbox_event(tenant_id,aggregate_type,aggregate_id,event_type) "
                                + "VALUES ('stream-a','ORDER','ORDLate','ORDER_CREATED')");
                    }
                    assertThat(add(sql, "stream-b", "ORDHigh")).isEqualTo(107L);
                    assertThat(add(sql, "stream-c", "ORDPrivate")).isEqualTo(108L);
                    try (var a = start(lab, root, sql, late, "a"); var b = start(lab, root, sql, late, "b")) {
                        assertThat(a.getWebServer().getPort()).isNotEqualTo(b.getWebServer().getPort());
                        runBrowser(root, a, b);
                        assertThat(sql.queryForObject("SELECT count(*) FROM t_gov_scope WHERE user_id=81",
                                Integer.class)).isOne();
                        assertThat(sql.queryForObject("SELECT count(*) FROM t_outbox_event WHERE id=106",
                                Integer.class)).isOne();
                        verifyReleased(a, b);
                    }
                } finally {
                    late.rollback();
                }
            }
        }
    }

    private void verifyReleased(AnnotationConfigServletWebServerApplicationContext a,
                                AnnotationConfigServletWebServerApplicationContext b) throws Exception {
        var first = a.getBean(EventStreamController.class);
        var second = b.getBean(EventStreamController.class);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (first.streamStats().active() + second.streamStats().active() > 0 && System.nanoTime() < until) {
            Thread.sleep(80);
        }
        var left = first.streamStats();
        var right = second.streamStats();
        assertThat(left.opened()).isOne();
        assertThat(right.opened()).isGreaterThanOrEqualTo(6);
        for (var stats : List.of(left, right)) {
            assertThat(stats.active()).isZero();
            assertThat(stats.closed().values().stream().mapToLong(Long::longValue).sum()).isEqualTo(stats.opened());
        }
        assertThat(right.closed()).containsEntry("scope", 1L).containsEntry("window", 3L);
        assertThat(left.closed()).doesNotContainKeys("dependency", "scheduler", "session");
        assertThat(right.closed()).doesNotContainKeys("dependency", "scheduler", "session");
        System.out.println("STREAM_RELEASE opened=" + (left.opened() + right.opened())
                + " active=0 window=3 scope=1");
    }

    private void many(JdbcTemplate sql, int count) {
        sql.update("""
                INSERT INTO t_outbox_event (tenant_id,aggregate_type,aggregate_id,event_type)
                SELECT CASE WHEN seq%2=0 THEN 'stream-b' ELSE 'stream-a' END, 'ORDER',
                       'ORD'||seq, 'ORDER_CREATED' FROM generate_series(1,?) seq
                """, count);
    }

    private long add(JdbcTemplate sql, String tenant, String ref) {
        return sql.queryForObject("INSERT INTO t_outbox_event(tenant_id,aggregate_type,aggregate_id,event_type,payload) "
                + "VALUES (?,'ORDER',?,'ORDER_CREATED','{\"private\":\"fixture-redaction-marker\"}') RETURNING id",
                Long.class, tenant, ref);
    }

    private AnnotationConfigServletWebServerApplicationContext start(
            DeliveryLab lab, Path root, JdbcTemplate sql, Connection late, String name) throws Exception {
        var context = new AnnotationConfigServletWebServerApplicationContext();
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(InetAddress.getByName(HOST));
        factory.setBaseDirectory(Files.createDirectory(root.resolve("tomcat-" + name)).toFile());
        factory.setDocumentRoot(Files.createDirectory(root.resolve("public-" + name)).toFile());
        context.registerBean("server", TomcatServletWebServerFactory.class, () -> factory);
        context.registerBean("dataSource", DataSource.class, lab::database);
        context.registerBean("jwt", JwtService.class, () ->
                new JwtService(signing, 20, new AppEnvironment("test", false), JSON));
        context.registerBean("runFilter", FilterRegistrationBean.class, () -> {
            Filter gate = (req, res, next) -> {
                var request = (HttpServletRequest) req;
                var response = (HttpServletResponse) res;
                if (!HOST.equals(request.getRemoteAddr()) || !runId.equals(request.getHeader("X-Fixture-Run"))) {
                    response.setStatus(403);
                } else if (request.getRequestURI().startsWith("/fixture/")) {
                    if (!"POST".equals(request.getMethod())) {
                        response.setStatus(405);
                        return;
                    }
                    transitions(request.getRequestURI(), sql, late, response);
                } else {
                    next.doFilter(req, res);
                }
            };
            var registration = new FilterRegistrationBean<>(gate);
            registration.setAsyncSupported(true);
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
            return registration;
        });
        context.register(IsolatedSessionIT.SessionSlice.class);
        try {
            context.refresh();
            return context;
        } catch (RuntimeException | Error failure) {
            context.close();
            throw failure;
        }
    }

    private synchronized void transitions(String path, JdbcTemplate sql, Connection late, HttpServletResponse response)
            throws IOException {
        switch (path) {
            case "/fixture/late" -> {
                try {
                    late.commit();
                } catch (java.sql.SQLException e) {
                    throw new IOException("Fixture transaction unavailable", e);
                }
                assertThat(sql.update("UPDATE t_outbox_event SET status='PUBLISHED' WHERE id=107")).isOne();
            }
            case "/fixture/new" -> assertThat(add(sql, "stream-b", "ORDReplay")).isEqualTo(109L);
            case "/fixture/gap" -> many(sql, 80);
            case "/fixture/shrink" -> {
                // Restrict the data range without invalidating this session. Session revocation is a separate gate.
                assertThat(sql.update("DELETE FROM t_gov_scope WHERE user_id=81 AND scope_value='stream-b'")).isOne();
                assertThat(add(sql, "stream-b", "ORDHidden")).isEqualTo(190L);
                assertThat(add(sql, "stream-a", "ORDVisible")).isEqualTo(191L);
            }
            case "/fixture/oracle" -> { }
            default -> {
                response.setStatus(400);
                return;
            }
        }
        // Deliberately independent of the application's mapper and its ordering logic.
        var expected = sql.queryForList("""
                SELECT id, tenant_id AS tenant, status FROM t_outbox_event
                WHERE tenant_id IN (SELECT scope_value FROM t_gov_scope WHERE user_id=81 AND scope_type='TENANT')
                ORDER BY id DESC LIMIT 20
                """);
        response.setContentType("application/json");
        response.getOutputStream().write(JSON.writeValueAsBytes(expected));
    }

    private static Path local(String name) throws IOException {
        Path path = Path.of(System.getProperty("fixture." + name, ""));
        if (!path.isAbsolute()) throw new IOException("Provide an absolute path for fixture." + name);
        return path.toRealPath();
    }

    private void runBrowser(Path root, AnnotationConfigServletWebServerApplicationContext a,
                            AnnotationConfigServletWebServerApplicationContext b) throws Exception {
        var builder = new ProcessBuilder(local("node").toString(), local("streamDriver").toString(),
                local("streamClient").toString(), local("playwright").toString(), local("chromium").toString());
        builder.directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.keySet().removeIf(k -> !k.equalsIgnoreCase("SystemRoot") && !k.equalsIgnoreCase("WINDIR")
                && !k.equalsIgnoreCase("SystemDrive") && !k.equalsIgnoreCase("COMSPEC"));
        for (String key : List.of("TEMP", "TMP", "TMPDIR", "HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA")) {
            env.put(key, root.toString());
        }
        Path output = root.resolve("stream-status");
        Process child = builder.redirectOutput(output.toFile()).start();
        try {
            try (var input = child.getOutputStream()) {
                input.write(JSON.writeValueAsBytes(Map.of("ports", List.of(a.getWebServer().getPort(),
                        b.getWebServer().getPort()), "runId", runId,
                        "cookie", a.getBean(JwtService.class).generateToken(actor))));
            }
            if (!child.waitFor(140, TimeUnit.SECONDS)) fail("Browser timeout");
            String result = Files.readString(output).strip();
            for (String line : result.split("\\R")) {
                if (line.matches("STREAM_[A-Z_]+ [a-zA-Z0-9=_, -]{1,165}")) System.out.println(line);
            }
            assertThat(child.exitValue()).as("event stream browser").isZero();
            assertThat(result.endsWith("STREAM_DONE checks=passed")).isTrue();
        } finally {
            if (child.isAlive()) {
                var descendants = child.descendants().toList();
                child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
                descendants.forEach(ProcessHandle::destroyForcibly);
            }
        }
    }
}
