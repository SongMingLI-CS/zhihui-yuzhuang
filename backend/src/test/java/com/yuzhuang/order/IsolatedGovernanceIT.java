package com.yuzhuang.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.admin.dto.AdminDtos;
import com.yuzhuang.admin.service.impl.PlatformAdminServiceImpl;
import com.yuzhuang.audit.mapper.AuditLogMapper;
import com.yuzhuang.audit.service.impl.AuditServiceImpl;
import com.yuzhuang.auth.context.AuthContext;
import com.yuzhuang.auth.context.AuthPrincipal;
import com.yuzhuang.auth.filter.JwtAuthenticationFilter;
import com.yuzhuang.auth.mapper.UserMapper;
import com.yuzhuang.auth.security.JwtService;
import com.yuzhuang.auth.security.SessionAccess;
import com.yuzhuang.auth.security.SessionCookieService;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.config.AppEnvironment;
import com.yuzhuang.dashboard.mapper.DashboardReportMapper;
import com.yuzhuang.gov.controller.GovController;
import com.yuzhuang.gov.mapper.GovScopeMapper;
import com.yuzhuang.gov.service.GovScopeService;
import com.yuzhuang.gov.service.GovSummaryService;
import com.yuzhuang.order.mapper.OrderItemMapper;
import com.yuzhuang.order.mapper.OrderMapper;
import com.yuzhuang.order.service.impl.OrderQueryServiceImpl;
import com.yuzhuang.tenant.mapper.TenantMapper;
import com.yuzhuang.web.exception.GlobalExceptionHandler;
import com.yuzhuang.web.filter.TenantContextFilter;
import com.yuzhuang.web.security.AuthGuardInterceptor;
import com.yuzhuang.web.security.EndpointSecurityPolicy;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.ZoneId;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** Opt-in. No application datasource or pre-existing cluster is ever accepted. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IsolatedGovernanceIT {
    private final AuthPrincipal gov = actor("GOVERNMENT");
    private final ObjectMapper json = new ObjectMapper();
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDateTime CUTOFF = LocalDateTime.of(2026, 12, 15, 12, 0);
    private static final Clock CLOCK = Clock.fixed(CUTOFF.atZone(ZONE).toInstant(), ZONE);
    private DeliveryLab lab;
    private JdbcTemplate sql;
    private SqlSessionTemplate sessions;
    private GovScopeService scope;
    private GovSummaryService report;
    private GovController controller;
    private DashboardReportMapper dashboard;

    @BeforeAll
    void open(@TempDir Path root) throws Exception {
        lab = new DeliveryLab(root);
        lab.start();
        sql = new JdbcTemplate(lab.database());
        var config = new MybatisConfiguration(new Environment("governance",
                new SpringManagedTransactionFactory(), lab.database()));
        config.setMapUnderscoreToCamelCase(true);
        for (var type : List.of(GovScopeMapper.class, AuditLogMapper.class, TenantMapper.class,
                DashboardReportMapper.class, OrderMapper.class, OrderItemMapper.class, UserMapper.class)) {
            config.addMapper(type);
        }
        sessions = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        var tenants = sessions.getMapper(TenantMapper.class);
        dashboard = sessions.getMapper(DashboardReportMapper.class);
        scope = new GovScopeService(sessions.getMapper(GovScopeMapper.class), tenants);
        var audit = new AuditServiceImpl(sessions.getMapper(AuditLogMapper.class));
        report = new GovSummaryService(scope, sessions.getMapper(GovScopeMapper.class),
                new DataSourceTransactionManager(lab.database()), audit, CLOCK);
        controller = new GovController(report, scope, audit);
    }

    @BeforeEach
    void resetSyntheticTables() {
        sql.execute("TRUNCATE t_user, t_tenant, t_gov_scope, t_audit_log, t_order_item, t_order, t_product_sku");
        AuthContext.set(gov);
        tenant("east", "同名镇", "甲区");
        tenant("west", "同名镇", "乙区");
        tenant("north", "新村", "丙区");
    }

    @AfterEach
    void clear() {
        AuthContext.clear();
    }

    @AfterAll
    void close() throws Exception {
        if (lab != null) lab.close();
    }

    private static AuthPrincipal actor(String role) {
        return AuthPrincipal.builder().role(role).userId(81L).username("fixture").tenantId("platform")
                .securityRevision(0L).build();
    }

    private void tenant(String id, String region, String parent) {
        sql.update("INSERT INTO t_tenant (tenant_id,name,region,parent_region) VALUES (?,?,?,?)",
                id, "fixture-" + id, region, parent);
    }

    private void grant(String kind, String value) {
        sql.update("INSERT INTO t_gov_scope (user_id,scope_type,scope_value) VALUES (81,?,?)", kind, value);
    }

    private void order(String shop, String key, String status, String amount, LocalDateTime createdAt) {
        sql.update("""
                INSERT INTO t_order (tenant_id,order_no,idempotency_key,order_source,total_amount,status,
                    recipient_name,recipient_phone,detailed_address,created_at)
                VALUES (?,?,?,'H5_PRIVATE',?,?,'fixture','fixture','private-marker',?)
                """, shop, key, key, new BigDecimal(amount), status, createdAt);
    }

    private void line(String key, long sku, int count, String price) {
        var unit = new BigDecimal(price);
        sql.update("INSERT INTO t_order_item (order_no,sku_id,quantity,unit_price,subtotal) VALUES (?,?,?,?,?)",
                key, sku, count, unit, unit.multiply(BigDecimal.valueOf(count)));
    }

    private void rejected(String code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(code));
    }

    private int exports() {
        return sql.queryForObject("SELECT count(*) FROM t_audit_log WHERE action='GOV_EXPORT' AND result='SUCCESS'",
                Integer.class);
    }

    @Test
    void ambiguousPlaceNamesDoNotExtendAnExplicitTenantGrant() {
        grant("TENANT", "east");
        grant("REGION", "同名镇");
        assertThat(scope.resolve(gov).tenantIds()).containsExactly("east");
        assertThat(report.summary(gov).getBreakdown()).extracting("tenantId").containsExactly("east");
        sql.update("DELETE FROM t_gov_scope WHERE scope_type='TENANT'");
        assertThat(scope.resolve(gov).tenantIds()).isEmpty();
        rejected("A1003", () -> controller.exportCsv("all"));
    }

    @Test
    void noScopeAllowsEmptySummaryButDoesNotIssueAFile() {
        assertThat(report.summary(gov).getScope().getTenantCount()).isZero();
        rejected("A1003", () -> controller.exportCsv("all"));
        AuthContext.set(actor("VILLAGE"));
        rejected("A1003", () -> controller.exportCsv("all"));
        assertThat(exports()).isZero();
    }

    @Test
    void futureOrdersCannotInflateTheSnapshotOrItsDay() {
        grant("TENANT", "east");
        var start = CUTOFF.toLocalDate().atStartOfDay();
        order("east", "future", "STOCK_CONFIRMED", "400.00", start.plusDays(1));
        line("future", 1, 1, "400.00");
        order("east", "boundary", "STOCK_CONFIRMED", "800.00", CUTOFF);
        line("boundary", 2, 1, "800.00");
        var result = report.summary(gov);
        assertThat(result.getTotals().getTotalOrders()).isZero();
        assertThat(result.getTotals().getTodayOrders()).isZero();
        assertThat(result.getTotals().getTotalSales()).isZero();
    }

    @Test
    void partialLineAccountingBlocksTheEntireFile() {
        grant("TENANT", "east");
        grant("TENANT", "north");
        order("east", "good", "STOCK_CONFIRMED", "3.00", CUTOFF.minusDays(1));
        line("good", 3, 1, "3.00");
        order("north", "incomplete", "STOCK_CONFIRMED", "7.00", CUTOFF.minusDays(1));
        line("incomplete", 4, 2, "2.00");
        rejected("C5002", () -> controller.exportCsv("all"));
        assertThat(exports()).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM t_audit_log WHERE result='FAILED'", Integer.class))
                .isPositive();
    }

    @Test
    void deniedAuditInsertStopsDownload() {
        grant("TENANT", "east");
        sql.execute("ALTER TABLE t_audit_log ADD CONSTRAINT fixture_reject CHECK (action <> 'GOV_EXPORT')");
        try {
            rejected("C5002", () -> controller.exportCsv("all"));
            assertThat(exports()).isZero();
        } finally {
            sql.execute("ALTER TABLE t_audit_log DROP CONSTRAINT fixture_reject");
        }
    }

    @Test
    void twoOrderPagesReconcileToTheFullAuthorizedReportAndCsv() throws Exception {
        grant("TENANT", "east");
        grant("TENANT", "north");
        var dayStart = CUTOFF.toLocalDate().atStartOfDay();
        sql.update("""
                INSERT INTO t_order (tenant_id,order_no,idempotency_key,order_source,total_amount,status,
                                     recipient_name,recipient_phone,detailed_address,created_at)
                SELECT 'east','old-'||seq,'intent-'||seq,'H5_PRIVATE',1.00,'STOCK_CONFIRMED',
                       'fixture','fixture','private-marker',CAST(? AS timestamp) - seq * interval '1 second'
                FROM generate_series(1,101) AS seq
                """, dayStart);
        sql.execute("""
                INSERT INTO t_order_item (order_no,sku_id,quantity,unit_price,subtotal)
                SELECT order_no,12,1,1.00,1.00 FROM t_order WHERE tenant_id='east'
                """);
        order("east", "high", "PROCESSING", "1000.09", dayStart);
        line("high", 11, 1, "999.99");
        line("high", 13, 10, "0.01");
        sql.update("""
                UPDATE t_order SET fulfillment_status='READY',paid_at=?,pay_channel='SANDBOX',
                       pay_trade_no='fixture' WHERE order_no='high'
                """, dayStart.plusMinutes(2));
        order("east", "closed", "CANCELLED", "500.00", dayStart.plusHours(1));
        line("closed", 14, 500, "1.00");
        order("north", "last", "STOCK_CONFIRMED", "8.00", CUTOFF.minusNanos(1000));
        line("last", 15, 4, "2.00");
        order("west", "foreign", "STOCK_CONFIRMED", "900000.00", dayStart);
        line("foreign", 16, 1, "900000.00");

        var orderPages = new OrderQueryServiceImpl(sessions.getMapper(OrderMapper.class),
                sessions.getMapper(OrderItemMapper.class));
        var first = orderPages.listOrders("east", null, null, 1, 100);
        var second = orderPages.listOrders("east", null, null, 2, 100);
        assertThat(first.getTotal()).isEqualTo(103);
        assertThat(first.getItems()).hasSize(100);
        assertThat(second.getItems()).hasSize(3);
        var seen = List.of(first, second).stream().flatMap(p -> p.getItems().stream())
                .map(row -> row.getOrderNo()).collect(Collectors.toSet());
        assertThat(seen).hasSize(103).doesNotContain("foreign", "last");
        var ranked = dashboard.selectTopProducts("east", 5);
        assertThat(ranked).extracting("skuId").containsExactly(11L, 12L, 13L);
        assertThat(ranked).extracting("quantity").containsExactly(1L, 101L, 10L);
        assertThat(ranked.get(0).getSalesAmount()).isEqualByComparingTo("999.99");
        assertThat(ranked.get(1).getSalesAmount()).isEqualByComparingTo("101.00");
        assertThat(ranked.get(2).getSalesAmount()).isEqualByComparingTo("0.10");

        var data = controller.summary().getData();
        assertThat(data.getBreakdown()).extracting("tenantId").containsExactly("east", "north");
        assertThat(data.getBusinessDate()).isEqualTo("2026-12-15");
        assertThat(data.getTimeZone()).isEqualTo(ZONE.getId());
        assertThat(data.getSnapshotAt()).isEqualTo(CLOCK.millis());
        assertThat(data.getScope().getAuthorizedCount()).isEqualTo(2);
        assertThat(data.getScope().getIncludedCount()).isEqualTo(2);
        assertThat(data.getScope().getMissingCount()).isZero();
        assertThat(data.getScope().isPartial()).isFalse();
        var total = data.getTotals();
        assertThat(total.getTotalOrders()).isEqualTo(104);
        assertThat(total.getTotalSales()).isEqualByComparingTo("1109.09");
        assertThat(total.getTotalUnits()).isEqualTo(116);
        assertThat(total.getTodayOrders()).isEqualTo(3);
        assertThat(total.getTodaySales()).isEqualByComparingTo("1008.09");
        assertThat(total.getTodayUnits()).isEqualTo(15);
        assertThat(total.getCancelledCount()).isEqualTo(1);
        assertThat(total.getReadyShipOrders()).isEqualTo(1);
        assertThat(total.getPendingPayOrders()).isEqualTo(102);
        assertThat(data.getBreakdown().get(0).getTotalOrders()).isEqualTo(first.getTotal());
        assertThat(data.getBreakdown().get(0).getTotalSales()).isEqualByComparingTo("1101.09");
        assertThat(json.writeValueAsString(data)).doesNotContain("private-marker", "west", "900000",
                "inconsistentOrders", "payTradeNo", "recipientName", "orderNo");

        var download = controller.exportCsv("all");
        assertThat(download.getHeaders().getCacheControl()).isEqualTo("no-store");
        String csv = new String(download.getBody(), StandardCharsets.UTF_8);
        assertThat(csv).startsWith("\uFEFF").contains("2026-12-15T04:00:00Z", "业务时区,Asia/Shanghai",
                "累计订单量,104\n", "累计非取消订单金额(元),1109.09\n", "累计非取消件数,116\n",
                "east,fixture-east,同名镇,103,1101.09,112,2,1000.09,11,1,101,1\n",
                "north,fixture-north,新村,1,8.00,4,1,8.00,4,0,1,0\n")
                .doesNotContain("west", "900000", "private-marker");
        assertThat(exports()).isOne();
        assertThat(sql.queryForObject("SELECT detail FROM t_audit_log WHERE action='GOV_EXPORT'", String.class))
                .contains(data.getMetrics().getVersion(), Long.toString(CLOCK.millis()))
                .doesNotContain("private-marker", "west", "fixture-east");
    }

    @Test
    void allBatchesReadOneVersionEvenIfAnotherConnectionCommits() {
        grant("ALL", "*");
        sql.execute("""
                INSERT INTO t_tenant(tenant_id,name)
                SELECT 't-'||lpad(seq::text,3,'0'), 'fixture' FROM generate_series(1,260) AS seq
                """);
        var members = sessions.getMapper(GovScopeMapper.class);
        var scoped = new GovScopeService(members, sessions.getMapper(TenantMapper.class)) {
            @Override
            public ScopeResolution resolve(AuthPrincipal actor) {
                var authorized = super.resolve(actor);
                assertThat(sql.queryForObject("SHOW transaction_isolation", String.class)).isEqualTo("repeatable read");
                assertThat(sql.queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("on");
                try (var other = lab.database().getConnection(); var change = other.createStatement()) {
                    assertThat(other.getAutoCommit()).isTrue();
                    assertThat(change.executeUpdate("UPDATE t_tenant SET name='changed' WHERE tenant_id='t-260'"))
                            .isOne();
                } catch (java.sql.SQLException failure) {
                    throw new AssertionError("Concurrent fixture update failed", failure);
                }
                return authorized;
            }
        };
        var service = new GovSummaryService(scoped, members, new DataSourceTransactionManager(lab.database()),
                new AuditServiceImpl(sessions.getMapper(AuditLogMapper.class)), CLOCK);
        var rows = service.summary(gov).getBreakdown();
        assertThat(rows).hasSize(263).extracting("tenantId").doesNotHaveDuplicates();
        assertThat(rows).extracting("tenantName").doesNotContain("changed");
        assertThat(report.summary(gov).getBreakdown()).extracting("tenantName").contains("changed");
    }

    @Test
    void regionBecomesAmbiguousAfterGrantAndStaysBlockedAfterDeactivation() {
        tenant("one", "R31", null);
        tenant("child", "R32", "R31");
        grant("REGION", "R31");
        assertThat(scope.resolve(gov).tenantIds()).containsExactlyInAnyOrder("one", "child");
        tenant("two", "R31", "another");
        assertThat(scope.resolve(gov).tenantIds()).isEmpty();
        sql.execute("UPDATE t_tenant SET status='DISABLED' WHERE tenant_id='two'");
        assertThat(scope.resolve(gov).tenantIds()).isEmpty();
        grant("REGION", "丙区");
        assertThat(scope.resolve(gov).tenantIds()).isEmpty();
        grant("TENANT", "north");
        assertThat(scope.resolve(gov).tenantIds()).containsExactly("north");
    }

    @Test
    void httpGuardsCheckRoleScopeRevisionAndAuditBeforeReleasingBytes() throws Exception {
        AuthContext.clear();
        sql.execute("INSERT INTO t_tenant (tenant_id,name,tenant_type) VALUES ('platform','fixture','PLATFORM')");
        sql.execute("""
                INSERT INTO t_user (id,tenant_id,username,password_hash,display_name,role,must_change_password)
                VALUES (81,'platform','fixture','unused','fixture','GOVERNMENT',FALSE)
                """);
        var accounts = sessions.getMapper(UserMapper.class);
        var admin = new PlatformAdminServiceImpl(sessions.getMapper(TenantMapper.class), accounts,
                sessions.getMapper(GovScopeMapper.class), new AuditServiceImpl(sessions.getMapper(AuditLogMapper.class)));
        rejected("A1001", () -> admin.grantScope(81L, new AdminDtos.GovScopeGrantRequest("REGION", "同名镇")));
        rejected("A1001", () -> admin.grantScope(81L, new AdminDtos.GovScopeGrantRequest("REGION", "丙区")));
        assertThat(sql.queryForObject("SELECT count(*) FROM t_gov_scope", Integer.class)).isZero();
        var jwt = new JwtService(UUID.randomUUID().toString(), 30, new AppEnvironment("test", false), json);
        var cookies = new SessionCookieService(true, "yz_session", false, "Lax", "", true, "X-CSRF-Token", "yz_csrf");
        var api = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new TenantContextFilter(), new JwtAuthenticationFilter(jwt, cookies))
                .addInterceptors(new AuthGuardInterceptor(new EndpointSecurityPolicy(), new SessionAccess(accounts)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        String url = "/api/v1/gov/export";
        String session = "Bearer " + jwt.generateToken(gov);
        var unauthorized = api.perform(get(url)).andReturn().getResponse();
        assertThat(unauthorized.getStatus()).isEqualTo(401);
        assertThat(unauthorized.getHeader("Content-Disposition")).isNull();
        var denied = api.perform(get(url).header("Authorization", session)).andReturn().getResponse();
        assertThat(denied.getStatus()).isEqualTo(403);
        assertThat(denied.getHeader("Content-Disposition")).isNull();
        assertThat(exports()).isZero();
        grant("TENANT", "east");
        var accepted = api.perform(get(url).header("Authorization", session).header("X-Tenant-Id", "west"))
                .andReturn().getResponse();
        assertThat(accepted.getStatus()).isEqualTo(200);
        assertThat(accepted.getHeader("Content-Disposition")).contains("gov-summary-");
        assertThat(new String(accepted.getContentAsByteArray(), StandardCharsets.UTF_8))
                .contains("fixture-east").doesNotContain("fixture-west", "fixture-north");
        assertThat(exports()).isOne();
        sql.execute("ALTER TABLE t_audit_log ADD CONSTRAINT fixture_http CHECK (action <> 'GOV_EXPORT') NOT VALID");
        try {
            var blocked = api.perform(get(url).header("Authorization", session)).andReturn().getResponse();
            assertThat(blocked.getStatus()).isEqualTo(503);
            assertThat(blocked.getHeader("Content-Disposition")).isNull();
            assertThat(json.readTree(blocked.getContentAsByteArray()).path("code").asText()).isEqualTo("C5002");
            assertThat(new String(blocked.getContentAsByteArray(), StandardCharsets.UTF_8))
                    .doesNotContain("fixture", "tenant", "t_audit_log");
        } finally {
            sql.execute("ALTER TABLE t_audit_log DROP CONSTRAINT fixture_http");
        }
        sql.execute("UPDATE t_user SET role='VILLAGE',security_revision=1 WHERE id=81");
        assertThat(api.perform(get(url).header("Authorization", session)).andReturn().getResponse().getStatus())
                .isEqualTo(401);
        var village = actor("VILLAGE");
        village.setSecurityRevision(1L);
        var forbidden = api.perform(get(url).header("Authorization", "Bearer " + jwt.generateToken(village)))
                .andReturn().getResponse();
        assertThat(forbidden.getStatus()).isEqualTo(403);
        assertThat(forbidden.getHeader("Content-Disposition")).isNull();
        assertThat(exports()).isOne();
        assertThat(AuthContext.get()).isNull();
    }
}
