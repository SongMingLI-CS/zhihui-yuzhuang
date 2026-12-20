package com.yuzhuang.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.auth.controller.AuthController;
import com.yuzhuang.auth.filter.JwtAuthenticationFilter;
import com.yuzhuang.auth.mapper.UserMapper;
import com.yuzhuang.auth.security.JwtService;
import com.yuzhuang.auth.security.PasswordEncoder;
import com.yuzhuang.auth.security.SessionCookieService;
import com.yuzhuang.auth.service.impl.AuthServiceImpl;
import com.yuzhuang.config.AppEnvironment;
import com.yuzhuang.config.EventStreamConfig;
import com.yuzhuang.event.controller.EventStreamController;
import com.yuzhuang.event.service.EventStreamService;
import com.yuzhuang.gov.mapper.GovScopeMapper;
import com.yuzhuang.gov.service.GovScopeService;
import com.yuzhuang.tenant.mapper.TenantMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * One fresh cluster and one browser context span Java HTTP, FastAPI and a real SSE connection.
 * No app configuration, persistent browser profiles, credentials or existing services are accepted.
 */
class IsolatedSessionIT {
    private static final String HOST = "127.0.0.1";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String runId = UUID.randomUUID().toString();
    private final String initial = "A7" + UUID.randomUUID();
    private final String signing = UUID.randomUUID().toString();
    private final String proof = UUID.randomUUID().toString();
    private long village;
    private long government;

    @Test
    void browserAndBothServicesAgreeOnCurrentAuthority(@TempDir Path root) throws Exception {
        try (var lab = new DeliveryLab(root)) {
            lab.start();
            var sql = new JdbcTemplate(lab.database());
            long legacy = seed(sql);
            try (var context = start(lab, root, sql)) {
                String origin = "http://" + HOST + ":" + context.getWebServer().getPort();
                Process ai = child(root, local("python").toString(), "-I", "-B", "-X", "utf8",
                        local("aiDriver").toString(), local("aiSource").toString(), local("pythonSite").toString());
                try {
                    write(ai, Map.of("runId", runId, "signing", signing, "proof", proof, "legacy", legacy,
                            "dbPort", sql.queryForObject("SELECT inet_server_port()", Integer.class)));
                    String ready = line(ai, 88);
                    if (!ready.matches("READY [1-9][0-9]{0,4}")) {
                        if (ready.matches("STOP [a-zA-Z]+")) System.out.println("SESSION_" + ready);
                        fail("AI startup failed");
                    }
                    String aiOrigin = "http://" + HOST + ":" + ready.substring(6);
                    Process browser = child(root, local("node").toString(), local("browserDriver").toString(),
                            local("browserClient").toString(), local("playwright").toString(), local("chromium").toString());
                    try {
                        write(browser, Map.of("origin", origin, "runId", runId, "aiOrigin", aiOrigin,
                                "initial", initial, "replacement", "B8" + UUID.randomUUID()));
                        String result = line(browser, 135);
                        if (result.matches("BROWSER_STOP [a-z0-9-]+")) {
                            System.out.println(result);
                            fail(result);
                        }
                        assertThat(browser.waitFor(8, TimeUnit.SECONDS) && browser.exitValue() == 0).isTrue();
                        assertThat(result.matches("SESSION_OK closedMs=[0-9]+,[0-9]+,[0-9]+,[0-9]+")).isTrue();
                        System.out.println(result);
                    } finally {
                        stop(browser);
                    }
                } finally {
                    stop(ai);
                }
                assertThat(sql.queryForObject("SELECT count(*) FROM t_revoked_session", Integer.class)).isEqualTo(2);
                assertThat(sql.queryForObject("SELECT count(*) FROM t_revoked_session "
                        + "WHERE fingerprint ~ '^[a-f0-9]{64}$' AND expires_at_epoch > 0", Integer.class)).isEqualTo(2);
                assertThat(sql.queryForObject("SELECT security_revision FROM t_user WHERE id=?", Long.class, village))
                        .isEqualTo(3L);
                assertThat(sql.queryForObject("SELECT security_revision FROM t_user WHERE id=?", Long.class, government))
                        .isEqualTo(1L);
                assertThat(sql.queryForObject("SELECT count(*) FROM t_gov_scope", Integer.class)).isZero();
                System.out.println("SESSION_DB revoked=2 firstChange=1 disabled=1 reenabled=1 grantRemoved=1");
            }
        }
    }

    private long seed(JdbcTemplate sql) {
        sql.execute("CREATE ROLE fixture_ai LOGIN PASSWORD '" + proof + "'");
        sql.execute("GRANT SELECT ON v_active_session, t_revoked_session TO fixture_ai");
        sql.execute("INSERT INTO t_tenant(tenant_id,name) VALUES ('fixture-a','A'),('fixture-b','B')");
        String encoded = PasswordEncoder.encode(initial);
        String insert = """
                INSERT INTO t_user(tenant_id,username,password_hash,display_name,role,must_change_password)
                VALUES ('fixture-a',?,?,'Synthetic',?,?) RETURNING id""";
        village = sql.queryForObject(insert, Long.class, "village", encoded, "VILLAGE", true);
        government = sql.queryForObject(insert, Long.class, "government", encoded, "GOVERNMENT", false);
        long legacy = sql.queryForObject(insert, Long.class, "legacy", encoded, "VILLAGE", false);
        sql.update("INSERT INTO t_gov_scope(user_id,scope_type,scope_value) VALUES (?,'TENANT','fixture-a')", government);
        sql.execute("""
                INSERT INTO t_outbox_event(tenant_id,aggregate_type,aggregate_id,event_type) VALUES
                  ('fixture-a','ORDER','ORDBefore','ORDER_CREATED'),('fixture-b','ORDER','ORDOther','ORDER_CREATED')
                """);
        sql.execute("""
                CREATE FUNCTION fixture_deny() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'fixture unavailable'; END $$""");
        return legacy;
    }

    private AnnotationConfigServletWebServerApplicationContext start(DeliveryLab lab, Path root, JdbcTemplate sql)
            throws Exception {
        var context = new AnnotationConfigServletWebServerApplicationContext();
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(InetAddress.getByName(HOST));
        factory.setBaseDirectory(Files.createDirectory(root.resolve("tomcat")).toFile());
        factory.setDocumentRoot(Files.createDirectory(root.resolve("public")).toFile());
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
                    boolean ok = "POST".equals(request.getMethod()) && transition(request.getRequestURI(), context, sql);
                    response.setStatus(ok ? 204 : 400);
                } else {
                    next.doFilter(req, res);
                }
            };
            var registration = new FilterRegistrationBean<>(gate);
            registration.setAsyncSupported(true);
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
            return registration;
        });
        context.register(SessionSlice.class);
        try {
            context.refresh();
            return context;
        } catch (RuntimeException | Error failure) {
            context.close();
            throw failure;
        }
    }

    private boolean transition(String path, AnnotationConfigServletWebServerApplicationContext context, JdbcTemplate sql) {
        var users = context.getBean(UserMapper.class);
        switch (path) {
            case "/fixture/outage" -> {
                sql.execute("REVOKE SELECT ON t_revoked_session FROM fixture_ai");
                sql.execute("CREATE TRIGGER fixture_deny BEFORE INSERT ON t_revoked_session "
                        + "FOR EACH ROW EXECUTE FUNCTION fixture_deny()");
            }
            case "/fixture/restore" -> {
                sql.execute("DROP TRIGGER fixture_deny ON t_revoked_session");
                sql.execute("GRANT SELECT ON t_revoked_session TO fixture_ai");
            }
            case "/fixture/disable" -> {
                return users.reviseStatus(village, 1L, "DISABLED", LocalDateTime.now(), "fixture") == 1;
            }
            case "/fixture/enable" -> {
                return users.reviseStatus(village, 2L, "ACTIVE", LocalDateTime.now(), null) == 1;
            }
            case "/fixture/remove-grant" -> {
                var tx = new TransactionTemplate(context.getBean(DataSourceTransactionManager.class));
                tx.executeWithoutResult(status -> {
                    assertThat(users.reviseScope(government, 0L)).isOne();
                    assertThat(sql.update("DELETE FROM t_gov_scope WHERE user_id=?", government)).isOne();
                });
            }
            case "/fixture/after-exit", "/fixture/after-disable", "/fixture/after-grant", "/fixture/after-expiry" ->
                sql.update("INSERT INTO t_outbox_event(tenant_id,aggregate_type,aggregate_id,event_type) "
                        + "VALUES ('fixture-a','ORDER',?,'ORDER_CREATED')", "ORD" + path.substring(9));
            default -> { return false; }
        }
        return true;
    }

    private static Path local(String name) throws IOException {
        Path path = Path.of(System.getProperty("fixture." + name, ""));
        if (!path.isAbsolute()) throw new IOException("Provide an absolute path for fixture." + name);
        return path.toRealPath();
    }

    private static Process child(Path root, String... command) throws IOException {
        var builder = new ProcessBuilder(command).directory(root.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.keySet().removeIf(k -> !k.equalsIgnoreCase("SystemRoot") && !k.equalsIgnoreCase("WINDIR")
                && !k.equalsIgnoreCase("SystemDrive") && !k.equalsIgnoreCase("COMSPEC"));
        for (String key : List.of("TEMP", "TMP", "TMPDIR", "HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA")) {
            env.put(key, root.toString());
        }
        return builder.start();
    }

    private static String line(Process child, int seconds) throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return child.inputReader(StandardCharsets.UTF_8).readLine();
            } catch (IOException ignored) {
                return "";
            }
        }).thenApply(value -> value == null ? "" : value).get(seconds, TimeUnit.SECONDS);
    }

    private static void write(Process child, Map<String, ?> data) throws IOException {
        try (var input = child.getOutputStream()) {
            input.write(JSON.writeValueAsBytes(data));
        }
    }

    private static void stop(Process process) throws InterruptedException {
        if (!process.isAlive()) return;
        var descendants = process.descendants().toList();
        process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        descendants.forEach(ProcessHandle::destroyForcibly);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @Import({IsolatedCheckoutIT.CheckoutSlice.class, AuthController.class, AuthServiceImpl.class,
            JwtAuthenticationFilter.class, EventStreamController.class, EventStreamService.class, EventStreamConfig.class})
    static class SessionSlice {
        @Bean @Primary SessionCookieService browserCookies() {
            return new SessionCookieService(true, "yz_session", false, "Lax", "", true, "X-CSRF-Token", "yz_csrf");
        }

        @Bean GovScopeService scope(SqlSessionTemplate db) {
            db.getConfiguration().addMapper(GovScopeMapper.class);
            db.getConfiguration().addMapper(TenantMapper.class);
            return new GovScopeService(db.getMapper(GovScopeMapper.class), db.getMapper(TenantMapper.class));
        }
    }
}
