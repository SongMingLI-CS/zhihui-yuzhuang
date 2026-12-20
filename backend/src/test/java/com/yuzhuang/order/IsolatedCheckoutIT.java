package com.yuzhuang.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.auth.filter.CsrfProtectionFilter;
import com.yuzhuang.auth.mapper.UserMapper;
import com.yuzhuang.auth.security.SessionAccess;
import com.yuzhuang.auth.security.SessionCookieService;
import com.yuzhuang.config.AppEnvironment;
import com.yuzhuang.inventory.mapper.ProductSkuMapper;
import com.yuzhuang.inventory.service.impl.InventoryServiceImpl;
import com.yuzhuang.order.controller.GuestOrderController;
import com.yuzhuang.order.controller.OrderController;
import com.yuzhuang.order.dto.OrderCheckoutRequest;
import com.yuzhuang.order.dto.OrderItemRequest;
import com.yuzhuang.order.dto.ReceiverAddress;
import com.yuzhuang.order.enums.OrderSource;
import com.yuzhuang.order.mapper.OrderItemMapper;
import com.yuzhuang.order.mapper.OrderMapper;
import com.yuzhuang.order.service.GuestOrderService;
import com.yuzhuang.order.service.impl.OrderPaymentClosureServiceImpl;
import com.yuzhuang.order.service.impl.OrderServiceImpl;
import com.yuzhuang.order.support.PaymentWindow;
import com.yuzhuang.order.support.QueryTokens;
import com.yuzhuang.outbox.mapper.OutboxEventMapper;
import com.yuzhuang.product.ProductController;
import com.yuzhuang.product.service.impl.ProductQueryServiceImpl;
import com.yuzhuang.web.exception.GlobalExceptionHandler;
import com.yuzhuang.web.filter.TenantContextFilter;
import com.yuzhuang.web.filter.TraceIdFilter;
import com.yuzhuang.web.security.AuthGuardInterceptor;
import com.yuzhuang.web.security.EndpointSecurityPolicy;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.sql.DataSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A real loopback HTTP and SQL slice. Only the temporary database from DeliveryLab is admitted.
 * The browser child cannot provide a server address, database, credentials or existing profile.
 */
class IsolatedCheckoutIT {
    private static final String HOST = "127.0.0.1";
    private static final String TENANT = "tenant_yuzhuang_001";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String BROWSER_OK =
            "BROWSER_OK submitted=1 dropped=1 pages=3 recovered=1 rejected=8 replayed=1";
    private static final String MOBILE_OK =
            "MOBILE_OK pagehide=1 blocked=4 repriced=1 created=2 recoveries=3 cancellations=0";
    private final String runId = UUID.randomUUID().toString();
    private final HttpClient client = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofSeconds(4)).version(HttpClient.Version.HTTP_1_1).build();

    @Test
    void browserRecoversAfterTheFirstCommittedResponseIsLost(@TempDir Path root) throws Exception {
        try (var lab = new DeliveryLab(root)) {
            lab.start();
            var sql = new JdbcTemplate(lab.database());
            long sku = seed(sql, "browser");
            try (var context = start(lab, root)) {
                String origin = "http://" + HOST + ":" + context.getWebServer().getPort();
                runBrowser(root, origin, false);
                assertLedger(sql, sku, 1);
                System.out.println("CHECKOUT_BROWSER unique=1 quantity=1 stock=3 outbox=1");
            }
        }
    }

    @Test
    void mobileStorageAndRecoveryFailuresDoNotRepeatCheckout(@TempDir Path root) throws Exception {
        try (var lab = new DeliveryLab(root)) {
            lab.start();
            var sql = new JdbcTemplate(lab.database());
            long sku = seed(sql, "mobile");
            try (var context = start(lab, root)) {
                runBrowser(root, "http://" + HOST + ":" + context.getWebServer().getPort(), true);
                assertLedger(sql, sku, 2);
                System.out.println("MOBILE_LEDGER unique=2 quantity=2 stock=2 outbox=2");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4})
    void overlappingRequestsReturnTheSameCommittedOrder(int stock, @TempDir Path root) throws Exception {
        try (var lab = new DeliveryLab(root)) {
            lab.start();
            var sql = new JdbcTemplate(lab.database());
            long sku = seed(sql, "races");
            assertThat(sql.update("UPDATE t_product_sku SET stock=? WHERE id=?", stock, sku)).isOne();
            try (var context = start(lab, root)) {
                URI url = URI.create("http://" + HOST + ":" + context.getWebServer().getPort()
                        + "/api/v1/orders/checkout");
                var body = new OrderCheckoutRequest(OrderSource.H5_PRIVATE, "fixture",
                        List.of(new OrderItemRequest(sku, 1, new BigDecimal("8.50"))),
                        new ReceiverAddress("Fixture", "13" + "0".repeat(9), "synthetic only"),
                        QueryTokens.generate());
                var request = checkout(url, "h5r-simultaneous", body);
                var pair = overlap(lab.database(), sql, sku, request);
                System.out.println("CHECKOUT_STATUSES " + pair.stream().map(HttpResponse::statusCode).sorted().toList());
                var a = verified(pair.get(0), 200, "00000");
                var b = verified(pair.get(1), 200, "00000");
                assertThat(a.path("replayed").isBoolean() && b.path("replayed").isBoolean()).isTrue();
                assertThat(a.get("replayed").asBoolean() != b.get("replayed").asBoolean()).isTrue();
                checkSameOrder(a, b, body);
                assertLedger(sql, sku, 1, stock);
                System.out.println("CHECKOUT_OVERLAP blocked=2 created=1 replayed=1 stock=" + (stock - 1) + " outbox=1");
            }
        }
    }

    @Test
    void numberCollisionRollsBackWithoutLeakingTheOriginalOrder(@TempDir Path root) throws Exception {
        try (var lab = new DeliveryLab(root)) {
            lab.start();
            var sql = new JdbcTemplate(lab.database());
            long sku = seed(sql, "collision");
            try (var context = start(lab, root)) {
                URI url = URI.create("http://" + HOST + ":" + context.getWebServer().getPort()
                        + "/api/v1/orders/checkout");
                var body = new OrderCheckoutRequest(OrderSource.H5_PRIVATE, "fixture",
                        List.of(new OrderItemRequest(sku, 1, new BigDecimal("8.50"))),
                        new ReceiverAddress("Fixture", "13" + "0".repeat(9), "synthetic only"),
                        QueryTokens.generate());
                var request = checkout(url, "h5r-simultaneous", body);
                var a = verified(client.send(request, HttpResponse.BodyHandlers.ofByteArray()), 200, "00000");
                assertLedger(sql, sku, 1);
                // Force an order_no uniqueness error despite a different purchase intent.
                // PostgreSQL rolls back the whole statement. No row is edited after the error.
                sql.execute("CREATE SEQUENCE fixture_attempts");
                sql.execute("""
                        CREATE FUNCTION fixture_number() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN
                          PERFORM nextval('fixture_attempts');
                          NEW.order_no := (SELECT order_no FROM t_order WHERE idempotency_key='h5r-simultaneous');
                          RETURN NEW;
                        END $$""");
                sql.execute("CREATE TRIGGER collide BEFORE INSERT ON t_order FOR EACH ROW "
                        + "EXECUTE FUNCTION fixture_number()");
                body.setRecoveryToken(QueryTokens.generate());
                var collision = checkout(url, "h5r-unrelated", body);
                try {
                    var failed = client.send(collision, HttpResponse.BodyHandlers.ofByteArray());
                    assertLedger(sql, sku, 1);
                    verified(failed, 409, "B2008");
                    assertThat(sql.queryForObject("SELECT last_value FROM fixture_attempts",
                            Integer.class)).isEqualTo(3);
                    assertThat(new String(failed.body(), StandardCharsets.UTF_8)
                            .contains(a.get("orderNo").asText())).isFalse();
                } finally {
                    sql.execute("DROP TRIGGER collide ON t_order");
                    sql.execute("DROP FUNCTION fixture_number()");
                    sql.execute("DROP SEQUENCE fixture_attempts");
                }
                var retry = verified(client.send(collision, HttpResponse.BodyHandlers.ofByteArray()), 200, "00000");
                assertThat(retry.path("replayed").asBoolean(true)).isFalse();
                assertThat(!retry.path("orderNo").asText().equals(a.path("orderNo").asText())).isTrue();
                assertLedger(sql, sku, 2);

                body.setRecoveryToken(null);
                var legacy = checkout(url, "legacy-intent", body);
                var initial = verified(client.send(legacy, HttpResponse.BodyHandlers.ofByteArray()), 200, "00000");
                var repeat = verified(client.send(legacy, HttpResponse.BodyHandlers.ofByteArray()), 200, "00000");
                assertThat(initial.path("queryToken").asText("").length()).isEqualTo(32);
                assertThat(repeat.path("replayed").asBoolean()).isTrue();
                assertThat(repeat.path("queryToken").asText("").isEmpty()).isTrue();
                assertLedger(sql, sku, 3);
                System.out.println("CHECKOUT_COLLISION attempts=3 rejected=1 retry=1 legacyProofReissued=0 stock=1 outbox=3");
            }
        }
    }

    private AnnotationConfigServletWebServerApplicationContext start(DeliveryLab lab, Path root) throws Exception {
        var context = new AnnotationConfigServletWebServerApplicationContext();
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(InetAddress.getByName(HOST));
        factory.setBaseDirectory(Files.createDirectory(root.resolve("tomcat")).toFile());
        factory.setDocumentRoot(Files.createDirectory(root.resolve("public")).toFile());
        context.registerBean("server", TomcatServletWebServerFactory.class, () -> factory);
        context.registerBean("dataSource", DataSource.class, lab::database);
        context.registerBean("runFilter", FilterRegistrationBean.class, () -> {
            Filter gate = (req, res, next) -> {
                var request = (HttpServletRequest) req;
                if (HOST.equals(request.getRemoteAddr()) && runId.equals(request.getHeader("X-Fixture-Run"))) {
                    next.doFilter(req, res);
                } else {
                    ((HttpServletResponse) res).setStatus(403);
                }
            };
            var registration = new FilterRegistrationBean<>(gate);
            registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
            return registration;
        });
        context.register(CheckoutSlice.class);
        try {
            context.refresh();
            return context;
        } catch (RuntimeException | Error failure) {
            context.close();
            throw failure;
        }
    }

    private static long seed(JdbcTemplate sql, String code) {
        return sql.queryForObject("""
                INSERT INTO t_product_sku(tenant_id,sku_code,spu_name,stock,price,status)
                VALUES (?,?,'Synthetic',4,8.50,'ON_SALE') RETURNING id""", Long.class, TENANT, code);
    }

    private static void assertLedger(JdbcTemplate sql, long sku, int count) {
        assertLedger(sql, sku, count, 4);
    }

    private static void assertLedger(JdbcTemplate sql, long sku, int count, int initialStock) {
        assertThat(sql.queryForObject("SELECT count(*) FROM t_order", Integer.class)).isEqualTo(count);
        assertThat(sql.queryForObject("SELECT count(*) FROM t_order_item", Integer.class)).isEqualTo(count);
        assertThat(sql.queryForObject("SELECT count(*) FROM t_outbox_event", Integer.class)).isEqualTo(count);
        assertThat(sql.queryForObject("""
                SELECT count(DISTINCT o.order_no) FROM t_order o
                  JOIN t_order_item i ON i.order_no=o.order_no
                  JOIN t_outbox_event e ON e.aggregate_id=o.order_no AND e.tenant_id=o.tenant_id
                WHERE o.tenant_id=? AND o.total_amount=8.50 AND o.status='STOCK_CONFIRMED'
                  AND i.sku_id=? AND i.quantity=1 AND i.subtotal=8.50
                  AND e.event_type='ORDER_CREATED' AND e.status='PENDING'""", Integer.class, TENANT, sku))
                .isEqualTo(count);
        assertThat(sql.queryForObject("SELECT stock FROM t_product_sku WHERE id=?", Integer.class, sku))
                .isEqualTo(initialStock - count);
    }

    private HttpRequest checkout(URI url, String key, OrderCheckoutRequest body) throws IOException {
        return HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json").header("X-Fixture-Run", runId)
                .header("X-Tenant-Id", TENANT).header("X-Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build();
    }

    private static JsonNode verified(HttpResponse<byte[]> response, int status, String code) throws IOException {
        assertThat(response.statusCode()).isEqualTo(status);
        var envelope = JSON.readTree(response.body());
        assertThat(envelope.path("code").asText()).isEqualTo(code);
        assertThat(envelope.path("requestId").asText("").isBlank()).isFalse();
        var data = envelope.path("data");
        if (status == 200) {
            assertThat(data.isObject() && !data.path("orderNo").asText("").isBlank()).isTrue();
        } else {
            assertThat(data.isNull() || data.isMissingNode()).isTrue();
        }
        return data;
    }

    private static void checkSameOrder(JsonNode a, JsonNode b, OrderCheckoutRequest request) {
        assertThat(a.path("orderNo").equals(b.path("orderNo"))).isTrue();
        assertThat(a.path("expireTime").isIntegralNumber() && a.path("expireTime").equals(b.path("expireTime")))
                .isTrue();
        for (var response : List.of(a, b)) {
            assertThat(request.getRecoveryToken().equals(response.path("queryToken").asText())).isTrue();
        }
    }

    private List<HttpResponse<byte[]>> overlap(DataSource source, JdbcTemplate sql, long sku, HttpRequest request)
            throws Exception {
        // Ensure both HTTP calls actually reach PostgreSQL before either can complete.
        // One may wait on the first transaction's intent instead of directly on the SKU.
        try (var connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try {
                int blocker;
                try (var lock = connection.prepareStatement("SELECT pg_backend_pid() FROM t_product_sku "
                        + "WHERE id=? FOR UPDATE")) {
                    lock.setLong(1, sku);
                    try (var rs = lock.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        blocker = rs.getInt(1);
                    }
                }
                var first = client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
                var second = client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                int blocked;
                do {
                    blocked = sql.queryForObject("""
                            WITH RECURSIVE blocked(pid) AS (
                              SELECT ?::integer
                              UNION
                              SELECT a.pid FROM pg_stat_activity a JOIN blocked b
                                ON b.pid = ANY(pg_blocking_pids(a.pid)) WHERE a.datname = current_database()
                            )
                            SELECT count(*) - 1 FROM blocked""", Integer.class, blocker);
                    if (blocked >= 2 || first.isDone() || second.isDone()) break;
                    Thread.sleep(25);
                } while (System.nanoTime() < end);
                connection.commit();
                CompletableFuture.allOf(first, second).get(22, TimeUnit.SECONDS);
                assertThat(blocked).as("two concurrent requests must have waited on the SKU").isEqualTo(2);
                return List.of(first.get(), second.get());
            } finally {
                connection.rollback();
            }
        }
    }

    private static Path local(String name) throws IOException {
        Path path = Path.of(System.getProperty("fixture." + name, ""));
        if (!path.isAbsolute()) throw new IOException("Provide an absolute path for fixture." + name);
        return path.toRealPath();
    }

    private void runBrowser(Path root, String origin, boolean mobile) throws Exception {
        Path driver = local("checkoutDriver");
        if (mobile) {
            var sibling = driver.resolveSibling("mobile-recovery.cjs").toRealPath();
            assertThat(sibling.getParent().equals(driver.getParent())).isTrue();
            driver = sibling;
        }
        String expected = mobile ? MOBILE_OK : BROWSER_OK;
        var builder = new ProcessBuilder(local("node").toString(), driver.toString(),
                local("h5Dist").toString(), local("playwright").toString(), local("chromium").toString());
        builder.directory(root.toFile()).redirectErrorStream(true);
        var env = builder.environment();
        env.keySet().removeIf(k -> !k.equalsIgnoreCase("SystemRoot") && !k.equalsIgnoreCase("WINDIR")
                && !k.equalsIgnoreCase("SystemDrive") && !k.equalsIgnoreCase("COMSPEC"));
        for (String key : List.of("TEMP", "TMP", "TMPDIR", "HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA")) {
            env.put(key, root.toString());
        }
        Path output = root.resolve("browser-status");
        builder.redirectOutput(output.toFile());
        Process child = builder.start();
        try {
            try (var input = child.getOutputStream()) {
                input.write(JSON.writeValueAsBytes(Map.of("origin", origin, "runId", runId)));
            }
            if (!child.waitFor(100, TimeUnit.SECONDS)) fail("Browser timeout");
            String result = Files.readString(output).strip();
            if (result.matches("(?:BROWSER|MOBILE)_STOP [a-z-]+")) {
                System.out.println(result);
                fail(result);
            }
            assertThat(child.exitValue()).as("browser child").isZero();
            assertThat(result.equals(expected)).as("browser completion marker").isTrue();
            System.out.println(expected);
        } finally {
            if (child.isAlive()) {
                var descendants = child.descendants().toList();
                child.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
                descendants.forEach(ProcessHandle::destroyForcibly);
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableTransactionManagement
    @Import({ProductController.class, ProductQueryServiceImpl.class, OrderController.class,
            GuestOrderController.class, GuestOrderService.class, OrderServiceImpl.class,
            OrderPaymentClosureServiceImpl.class, InventoryServiceImpl.class, GlobalExceptionHandler.class,
            TraceIdFilter.class, TenantContextFilter.class, CsrfProtectionFilter.class,
            EndpointSecurityPolicy.class, SessionAccess.class, AuthGuardInterceptor.class})
    static class CheckoutSlice {
        @Bean DispatcherServlet dispatcherServlet() {
            return new DispatcherServlet();
        }

        @Bean SessionCookieService cookies() {
            return new SessionCookieService(true, "test_session", false, "Lax", "", true, "X-CSRF-Token", "test_csrf");
        }

        @Bean WebMvcConfigurer routes(AuthGuardInterceptor guard) {
            return new WebMvcConfigurer() {
                @Override public void addInterceptors(InterceptorRegistry registry) {
                    registry.addInterceptor(guard).addPathPatterns("/api/v1/**");
                }
            };
        }

        @Bean ObjectMapper json() {
            return new ObjectMapper();
        }

        @Bean PaymentWindow clock(DataSource database) {
            return new PaymentWindow(30, false, new AppEnvironment("test", false), new JdbcTemplate(database));
        }

        @Bean DataSourceTransactionManager transactions(DataSource database) {
            return new DataSourceTransactionManager(database);
        }

        @Bean SqlSessionTemplate sql(DataSource database) {
            var config = new MybatisConfiguration(new Environment("checkout",
                    new SpringManagedTransactionFactory(), database));
            config.setMapUnderscoreToCamelCase(true);
            for (var mapper : List.of(OrderMapper.class, OrderItemMapper.class, ProductSkuMapper.class,
                    OutboxEventMapper.class, UserMapper.class)) {
                config.addMapper(mapper);
            }
            return new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        }

        @Bean UserMapper users(SqlSessionTemplate db) { return db.getMapper(UserMapper.class); }
        @Bean OrderMapper orders(SqlSessionTemplate db) { return db.getMapper(OrderMapper.class); }
        @Bean OrderItemMapper items(SqlSessionTemplate db) { return db.getMapper(OrderItemMapper.class); }
        @Bean ProductSkuMapper products(SqlSessionTemplate db) { return db.getMapper(ProductSkuMapper.class); }
        @Bean OutboxEventMapper events(SqlSessionTemplate db) { return db.getMapper(OutboxEventMapper.class); }
    }
}
