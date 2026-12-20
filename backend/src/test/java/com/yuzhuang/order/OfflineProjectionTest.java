package com.yuzhuang.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.audit.mapper.AuditLogMapper;
import com.yuzhuang.audit.service.AuditService;
import com.yuzhuang.audit.service.impl.AuditServiceImpl;
import com.yuzhuang.auth.context.AuthContext;
import com.yuzhuang.auth.context.AuthPrincipal;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.dashboard.dto.DashboardSummaryResponse;
import com.yuzhuang.dashboard.service.DashboardService;
import com.yuzhuang.event.dto.EventItem;
import com.yuzhuang.event.service.EventStreamService;
import com.yuzhuang.gov.controller.GovController;
import com.yuzhuang.gov.entity.GovScope;
import com.yuzhuang.gov.mapper.GovScopeMapper;
import com.yuzhuang.gov.service.GovScopeService;
import com.yuzhuang.gov.service.GovSummaryService;
import com.yuzhuang.outbox.entity.OutboxEvent;
import com.yuzhuang.tenant.entity.Tenant;
import com.yuzhuang.tenant.mapper.TenantMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** In-memory verification of the event and governance read models. */
class OfflineProjectionTest {
    private final OfflineCommerceTest fixture = new OfflineCommerceTest();
    private final ObjectMapper json = new ObjectMapper();
    private final DashboardService dashboard = mock(DashboardService.class);
    private final AuthPrincipal gov = principal("GOVERNMENT");
    private final AuthPrincipal platform = principal("PLATFORM_ADMIN");
    private TenantMapper tenants;
    private GovScopeMapper grants;
    private GovScopeService scopes;
    private EventStreamService events;
    private AuditService audit;
    private GovSummaryService summary;
    private GovController controller;

    private static AuthPrincipal principal(String role) {
        return AuthPrincipal.builder().userId(17L).tenantId("shop-a").role(role).username("fixture").build();
    }

    @BeforeEach
    void setup() {
        fixture.setup();
        var config = fixture.factory.getConfiguration();
        config.addMapper(TenantMapper.class);
        config.addMapper(GovScopeMapper.class);
        config.addMapper(AuditLogMapper.class);
        tenants = fixture.db.getMapper(TenantMapper.class);
        grants = fixture.db.getMapper(GovScopeMapper.class);
        scopes = new GovScopeService(grants, tenants);
        events = new EventStreamService(fixture.events, scopes, json);
        audit = new AuditServiceImpl(fixture.db.getMapper(AuditLogMapper.class));
        summary = new GovSummaryService(scopes, dashboard, tenants, audit);
        controller = new GovController(summary, scopes, audit);
        AuthContext.set(platform);
        when(dashboard.summary(anyString())).thenReturn(DashboardSummaryResponse.builder()
                .totalOrders(3L).totalSales(BigDecimal.TEN).todaySales(BigDecimal.ONE).build());
    }

    @AfterEach
    void close() throws Exception {
        AuthContext.clear();
        fixture.close();
    }

    private void tenant(String id, String region, String parent, String kind) {
        tenants.insert(Tenant.builder().tenantId(id).name("=Fixture, " + id).region(region)
                .parentRegion(parent).tenantType(kind).status("ACTIVE").createdAt(LocalDateTime.now()).build());
    }

    private Long event(String tenantId, String amount) {
        var row = OutboxEvent.builder().tenantId(tenantId).aggregateType("ORDER").aggregateId("ORD-TEST")
                .eventType("ORDER_PAID").status("PENDING").retryCount(0).createdAt(LocalDateTime.now())
                .payload("{\"totalAmount\":" + amount + ",\"internal\":\"private-marker\"}").build();
        fixture.events.insert(row);
        return row.getId();
    }

    @Test
    void initialWindowIsRecentWhileExplicitZeroStartsFromBeginning() {
        var first = event("shop-a", "8.75");
        var second = event("shop-a", "9.00");
        var third = event("shop-a", "10.00");
        event("shop-b", "1.00");
        var village = principal("VILLAGE");
        assertThat(events.recent(village, null, 2)).extracting(EventItem::getId).containsExactly(second, third);
        assertThat(events.recent(village, 0L, 2)).extracting(EventItem::getId).containsExactly(first, second);
        assertThat(events.recent(village, second, 2)).extracting(EventItem::getId).containsExactly(third);
        assertThatThrownBy(() -> events.recent(village, -1L, 1)).isInstanceOf(BusinessException.class);
    }

    @Test
    void summaryNeverSerializesPayloadOrArbitraryAmountText() throws Exception {
        event("shop-a", "8.75");
        event("shop-a", "\"untrusted-text\"");
        event("shop-a", "1.001");
        event("shop-a", "-80");
        var rows = events.recent(platform, null, 10);
        assertThat(rows.get(0).getSummary()).contains("8.75");
        assertThat(json.writeValueAsString(rows)).doesNotContain("payload", "private-marker", "untrusted-text", "1.001", "-80");
    }

    @Test
    void scopeIsDenyByDefaultAndRegionMatchIsExact() {
        tenant("shop-a", "R1", null, "VILLAGE");
        tenant("shop-b", "R10", null, "VILLAGE");
        tenant("shop-c", "part", "R1", "COOPERATIVE");
        tenant("global", "R1", null, "VILLAGE");
        tenant("admin", "R1", null, "PLATFORM");
        assertThat(events.resolveScope(principal("FARMER"))).isEmpty();
        assertThat(events.resolveScope(gov)).isEmpty();
        var grant = GovScope.builder().userId(17L).scopeType("REGION").scopeValue("R1")
                .grantedBy("fixture").createdAt(LocalDateTime.now()).build();
        grants.insert(grant);
        assertThat(events.resolveScope(gov)).containsExactlyInAnyOrder("shop-a","shop-c");
        grants.deleteById(grant.getId());
        assertThat(events.resolveScope(gov)).isEmpty();
    }

    @Test
    void partialReportMustNotBeReturnedAsCompleteOrExported() {
        tenant("shop-a", "R1", null, "VILLAGE");
        tenant("shop-b", "R2", null, "VILLAGE");
        when(dashboard.summary("shop-b")).thenThrow(new IllegalStateException("internal-marker"));
        assertThatThrownBy(() -> summary.summary(platform)).isInstanceOf(BusinessException.class)
                .hasMessageNotContaining("internal-marker");
        assertThatThrownBy(() -> controller.exportCsv("all")).isInstanceOf(BusinessException.class);
        assertThat(fixture.db.getMapper(AuditLogMapper.class).selectList(null)).noneMatch(row ->
                row.getResult().equals("SUCCESS"));
    }

    @Test
    void supportedCsvScopeIsExplicitAndCellsArePlainText() {
        tenant("shop-a", "R1", null, "VILLAGE");
        tenant("admin", "R1", null, "PLATFORM");
        tenant("global", "R1", null, "VILLAGE");
        assertThatThrownBy(() -> controller.exportCsv("shop-a")).isInstanceOf(BusinessException.class);
        var body = new String(controller.exportCsv("all").getBody(), StandardCharsets.UTF_8);
        assertThat(body).contains("'=Fixture, shop-a", "含待支付").doesNotContain("global", "admin");
        assertThat(summary.summary(platform).getScope().getTenantCount()).isEqualTo(1);
        assertThat(fixture.db.getMapper(AuditLogMapper.class).selectList(null)).anyMatch(row ->
                row.getAction().equals("GOV_EXPORT") && row.getResult().equals("SUCCESS"));
    }

    @Test
    void missingAuditReceiptBlocksDownload() {
        var noReceipt = mock(AuditLogMapper.class);
        var locked = new GovController(summary, scopes, new AuditServiceImpl(noReceipt));
        assertThatThrownBy(() -> locked.exportCsv("all")).isInstanceOf(BusinessException.class);
    }

    @Test
    void tenantAndAllGrantsExcludeInactivePlatformAndSharedTenants() {
        tenant("shop-a", "R", null, "VILLAGE");
        tenant("global", "R", null, "VILLAGE");
        tenant("internal", "R", null, "PLATFORM");
        tenant("sleep", "R", null, "VILLAGE");
        var off = tenants.selectList(null).stream().filter(t -> "sleep".equals(t.getTenantId())).findFirst().orElseThrow();
        off.setStatus("DISABLED");
        tenants.updateById(off);
        for (String name : java.util.List.of("shop-a", "global", "internal", "sleep", "unknown")) {
            grants.insert(GovScope.builder().userId(17L).scopeType("TENANT").scopeValue(name)
                    .grantedBy("fixture").createdAt(LocalDateTime.now()).build());
        }
        assertThat(events.resolveScope(gov)).containsExactly("shop-a");
        grants.insert(GovScope.builder().userId(17L).scopeType("ALL").scopeValue("*")
                .grantedBy("fixture").createdAt(LocalDateTime.now()).build());
        assertThat(events.resolveScope(gov)).containsExactly("shop-a");
        for (String name : java.util.List.of("shop-a", "global", "internal", "sleep", "unknown")) event(name, "1.00");
        assertThat(events.recent(gov, null, 20)).extracting(EventItem::getTenantId).containsExactly("shop-a");
        assertThat(events.recent(platform, null, 20)).hasSize(5);
    }

    @Test
    void dashboardRejectsUnpaidReadyRowsAndDoesNotResolveForeignProductNames() {
        var type = com.yuzhuang.dashboard.mapper.DashboardReportMapper.class;
        fixture.factory.getConfiguration().addMapper(type);
        var mapper = fixture.db.getMapper(type);
        fixture.checkout.checkout(OfflineCommerceTest.request(fixture.id), "projection");
        var order = fixture.orders.selectList(null).get(0);
        order.setFulfillmentStatus(com.yuzhuang.order.enums.FulfillmentStatus.READY);
        fixture.orders.updateById(order);
        var start = LocalDateTime.now().minusHours(1);
        assertThat(mapper.loadTotals("shop-a", start).getReadyShipOrders()).isZero();
        order.setStatus(com.yuzhuang.order.enums.OrderStatus.PROCESSING);
        order.setPaidAt(LocalDateTime.now());
        fixture.orders.updateById(order);
        assertThat(mapper.loadTotals("shop-a", start).getReadyShipOrders()).isZero();
        order.setPayChannel("SANDBOX");
        order.setPayTradeNo("fixture-order");
        fixture.orders.updateById(order);
        assertThat(mapper.loadTotals("shop-a", start).getReadyShipOrders()).isOne();
        var item = fixture.products.selectById(fixture.id);
        item.setTenantId("shop-b");
        item.setSpuName("not-visible");
        fixture.products.updateById(item);
        assertThat(mapper.selectTopProducts("shop-a", 3)).extracting("spuName")
                .containsExactly("SKU#" + fixture.id);
    }
}
