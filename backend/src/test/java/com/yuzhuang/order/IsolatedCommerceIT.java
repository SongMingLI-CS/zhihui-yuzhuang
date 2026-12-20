package com.yuzhuang.order;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.common.context.TenantContext;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.config.AppEnvironment;
import com.yuzhuang.inventory.service.impl.InventoryServiceImpl;
import com.yuzhuang.order.dto.GuestOrderRecoveryRequest;
import com.yuzhuang.order.dto.OrderItemRequest;
import com.yuzhuang.order.dto.PaymentSandboxPayRequest;
import com.yuzhuang.order.entity.Order;
import com.yuzhuang.order.enums.OrderStatus;
import com.yuzhuang.order.service.GuestOrderService;
import com.yuzhuang.order.service.impl.OrderServiceImpl;
import com.yuzhuang.order.support.PaymentWindow;
import com.yuzhuang.order.support.QueryTokens;
import com.yuzhuang.product.service.impl.ProductQueryServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.yuzhuang.order.OfflineCommerceTest.PRICE;
import static com.yuzhuang.order.OfflineCommerceTest.TENANT;
import static com.yuzhuang.order.OfflineCommerceTest.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Opt in with the same private PostgreSQL and Redis fixture as IsolatedDeliveryIT. */
class IsolatedCommerceIT {
    @Test
    void writeTimeScopeReceiptAndClockUseActualDatabaseBoundaries(@TempDir Path root) throws Exception {
        try (var lab = new DeliveryLab(root)) {
            lab.start();
            var f = new OfflineCommerceTest();
            try {
                f.setupWith(lab.database());
                var sql = new JdbcTemplate(lab.database());
                var window = new PaymentWindow(7, true, new AppEnvironment("test", true), sql);
                writeTimeScope(f, sql, window);
                recoverAfterLostResponse(f);
                crossOrderReceipt(f, sql, window);
                waitAcrossDeadline(f, sql, window);
                simultaneousClosePaymentAndCancel(f, sql, window);
                brokenLineDoesNotStarveOtherOrders(f, sql, window);
                tiedOrderTimesHaveStablePages(f, sql);
            } finally {
                f.close();
            }
        }
    }

    private void writeTimeScope(OfflineCommerceTest f, JdbcTemplate sql, PaymentWindow clock) {
        var query = new ProductQueryServiceImpl(f.products);
        var first = f.seed(TENANT, "ON_SALE");
        var second = f.seed(TENANT, "ON_SALE");
        var shared = f.seed("global", "ON_SALE");
        var foreign = f.seed("shop-b", "ON_SALE");
        var delisted = f.seed(TENANT, "OFF_SHELF");
        var blank = f.seed("", "ON_SALE");
        f.db.commit(true);
        assertThat(query.listAvailableProducts(TENANT)).extracting(item -> item.getId())
                .containsExactlyInAnyOrder(f.id, first, second, shared);
        assertThat(query.listAvailableProducts(" ")).extracting(item -> item.getId()).containsExactly(shared);
        assertThat(query.getProductDetail(shared).getId()).isEqualTo(shared);
        assertThat(query.listAvailableProducts("shop-b")).extracting(item -> item.getId())
                .containsExactlyInAnyOrder(foreign, shared);
        try {
            TenantContext.setTenantId("shop-b");
            assertThat(query.getProductDetail(foreign).getId()).isEqualTo(foreign);
            expect("A1004", () -> query.getProductDetail(first));
            var mixed = request(foreign);
            mixed.setItems(List.of(mixed.getItems().get(0), new OrderItemRequest(first, 1, PRICE)));
            expect("A1004", () -> f.checkout.checkout(mixed, "mixed-tenant"));
            f.db.rollback(true);
            TenantContext.setTenantId(null);
            assertThat(query.listAvailableProducts(null)).extracting(item -> item.getId()).containsExactly(shared);
            assertThat(query.getProductDetail(shared).getId()).isEqualTo(shared);
            expect("A1004", () -> query.getProductDetail(foreign));
            expect("A1004", () -> f.checkout.checkout(request(first), "anonymous"));
            f.db.rollback(true);
            f.checkout.checkout(request(shared), "shared");
            assertThat(f.products.selectById(shared).getStock()).isEqualTo(3);
            f.db.rollback(true);
        } finally {
            TenantContext.setTenantId(TENANT);
        }
        assertThat(sql.queryForList("SELECT stock FROM t_product_sku ORDER BY id", Integer.class))
                .hasSize(7).containsOnly(4);
        assertThat(sql.queryForObject("SELECT count(*) FROM t_order", Integer.class)).isZero();
        assertThat(sql.queryForObject("SELECT count(*) FROM t_outbox_event", Integer.class)).isZero();
        assertThat(sql.queryForObject("SELECT is_nullable FROM information_schema.columns "
                + "WHERE table_schema='public' AND table_name='t_product_sku' AND column_name='tenant_id'",
                String.class)).isEqualTo("NO");
        for (var key : List.of(foreign, delisted, blank)) {
            expect("A1004", () -> query.getProductDetail(key));
            expect("A1004", () -> f.checkout.checkout(request(key), "deny-" + key));
            f.db.rollback(true);
        }
        for (String mutation : List.of("status", "tenant", "price")) {
            var item = request(first);
            item.setItems(List.of(item.getItems().get(0), new OrderItemRequest(second, 1, PRICE)));
            var inventory = new InventoryServiceImpl(f.products) {
                @Override
                public void deductStock(String tenantId, Long id, Integer quantity, BigDecimal price) {
                    if (id.equals(second)) {
                        // The other connection commits between the read and the compare-and-set update.
                        int changed = switch (mutation) {
                            case "status" -> sql.update("UPDATE t_product_sku SET status='OFF_SHELF' WHERE id=?", id);
                            case "tenant" -> sql.update("UPDATE t_product_sku SET tenant_id='shop-b' WHERE id=?", id);
                            default -> sql.update("UPDATE t_product_sku SET price=price+0.01 WHERE id=?", id);
                        };
                        assertThat(changed).isOne();
                    }
                    super.deductStock(tenantId, id, quantity, price);
                }
            };
            var service = new OrderServiceImpl(f.orders, f.items, f.events, inventory, new ObjectMapper(), clock);
            expect("price".equals(mutation) ? "B2005" : "A1004",
                    () -> service.checkout(item, "scope-" + mutation));
            f.db.rollback(true);
            assertThat(f.products.selectById(first).getStock()).isEqualTo(4);
            assertThat(f.products.selectById(second).getStock()).isEqualTo(4);
            assertThat(f.orders.selectCount(null)).isZero();
            assertThat(f.items.selectCount(null)).isZero();
            assertThat(f.events.selectCount(null)).isZero();
            sql.update("UPDATE t_product_sku SET status='ON_SALE',tenant_id=?,price=? WHERE id=?",
                    TENANT, PRICE, second);
            f.db.clearCache();
        }
    }

    private void recoverAfterLostResponse(OfflineCommerceTest f) {
        String proof = QueryTokens.generate();
        var intent = request(f.id);
        intent.setRecoveryToken(proof);
        String key = "h5r-disconnected";
        f.checkout.checkout(intent, key);
        f.db.commit(true);
        var lookup = new GuestOrderService(f.orders, f.payment);
        var receipt = new GuestOrderRecoveryRequest(key, proof);
        String no = lookup.recover(TENANT, receipt).getOrderNo();
        var repeated = f.checkout.checkout(intent, key);
        assertThat(repeated.isReplayed()).isTrue();
        assertThat(repeated.getOrderNo()).isEqualTo(no);
        expect("A1004", () -> lookup.recover("shop-b", receipt));
        assertThat(f.orders.selectCount(null)).isOne();
        assertThat(f.events.selectCount(null)).isOne();
        assertThat(f.products.selectById(f.id).getStock()).isEqualTo(3);
        f.db.rollback(true);
    }

    private void crossOrderReceipt(OfflineCommerceTest f, JdbcTemplate sql, PaymentWindow window) throws Exception {
        var sku = f.seed(TENANT, "ON_SALE");
        String a = f.checkout.checkout(request(sku), "order-a").getOrderNo();
        String b = f.checkout.checkout(request(sku), "order-b").getOrderNo();
        f.db.commit(true);
        var pay = f.isolatedPayment(window);
        var tx = new TransactionTemplate(f.txManager());
        var pool = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var attempts = List.of(a, b).stream().map(no -> pool.submit(() -> {
                assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                try {
                    tx.executeWithoutResult(status -> pay.sandboxPay(TENANT, no,
                            new PaymentSandboxPayRequest("SANDBOX", "one-receipt")));
                    return 1;
                } catch (BusinessException conflict) {
                    assertThat(conflict.getCode()).isEqualTo("B2003");
                    return 0;
                }
            })).toList();
            start.countDown();
            assertThat(attempts.get(0).get(15, TimeUnit.SECONDS)
                    + attempts.get(1).get(15, TimeUnit.SECONDS)).isOne();
            assertThat(sql.queryForObject("SELECT count(*) FROM t_order WHERE paid_at IS NOT NULL "
                    + "AND pay_trade_no='one-receipt'", Integer.class)).isOne();
            assertThat(sql.queryForObject("SELECT count(*) FROM t_outbox_event WHERE event_type='ORDER_PAID'",
                    Integer.class)).isOne();
        } finally {
            pool.shutdownNow();
        }
    }

    private void waitAcrossDeadline(OfflineCommerceTest f, JdbcTemplate sql, PaymentWindow clock) throws Exception {
        String no = f.checkout.checkout(request(f.id), "waiting").getOrderNo();
        f.db.commit(true);
        var pay = f.isolatedPayment(clock);
        var tx = new TransactionTemplate(f.txManager());
        var worker = Executors.newSingleThreadExecutor();
        // Use a session-owned row lock and confirm the second backend is blocked before expiry.
        try {
            long end = clock.nowMs() + 4_000;
            assertThat(sql.update("UPDATE t_order SET payment_expires_at_ms=? WHERE order_no=?", end, no)).isOne();
            int blocker;
            try (var locked = f.db.getConnection().prepareStatement(
                    "SELECT pg_backend_pid() FROM t_order WHERE order_no=? FOR UPDATE")) {
                locked.setString(1, no);
                try (var rs = locked.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    blocker = rs.getInt(1);
                }
            }
            var result = worker.submit(() -> {
                try {
                    tx.executeWithoutResult(status -> pay.sandboxPay(TENANT, no,
                            new PaymentSandboxPayRequest("SANDBOX", "waited")));
                    return "unexpected payment";
                } catch (BusinessException rejected) {
                    return rejected.getCode();
                }
            });
            boolean blocked = false;
            while (clock.nowMs() < end) {
                if (Boolean.TRUE.equals(sql.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_stat_activity "
                        + "WHERE ?=ANY(pg_blocking_pids(pid)))", Boolean.class, blocker))) {
                    blocked = true;
                    break;
                }
                Thread.sleep(20);
            }
            assertThat(blocked).isTrue();
            long remaining = end - clock.nowMs();
            if (remaining > 0) Thread.sleep(remaining + 10);
            assertThat(clock.nowMs()).isGreaterThanOrEqualTo(end);
            f.db.commit(true);
            assertThat(result.get(15, TimeUnit.SECONDS)).isEqualTo("B2003");
            assertThat(pay.closeExpiredOrders(5)).isOne();
            assertThat(pay.closeExpiredOrders(5)).isZero();
            f.db.clearCache();
            Order stored = f.orders.selectOne(new LambdaQueryWrapper<Order>().eq(Order::getOrderNo, no));
            assertThat(stored.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(stored.getPaidAt()).isNull();
            assertThat(f.products.selectById(f.id).getStock()).isEqualTo(3);
        } finally {
            f.db.rollback(true);
            worker.shutdownNow();
        }
    }

    private void simultaneousClosePaymentAndCancel(OfflineCommerceTest f, JdbcTemplate sql,
                                                   PaymentWindow window) throws Exception {
        var pool = Executors.newFixedThreadPool(3);
        var tx = new TransactionTemplate(f.txManager());
        var service = f.isolatedPayment(window);
        try {
            for (boolean expired : List.of(false, true)) {
                var sku = f.seed(TENANT, "ON_SALE");
                String intent = "race-" + expired;
                String no = f.checkout.checkout(request(sku), intent).getOrderNo();
                f.db.commit(true);
                if (expired) {
                    assertThat(sql.update("UPDATE t_order SET payment_expires_at_ms=1 WHERE order_no=?", no)).isOne();
                }
                var ready = new java.util.concurrent.CyclicBarrier(3);
                var workers = List.of("pay", "cancel", "timeout").stream().map(action -> pool.submit(() -> {
                    ready.await(10, TimeUnit.SECONDS);
                    try {
                        if ("timeout".equals(action)) return service.closeExpiredOrders(1);
                        tx.executeWithoutResult(status -> {
                            if ("pay".equals(action)) {
                                service.sandboxPay(TENANT, no, new PaymentSandboxPayRequest("SANDBOX", intent));
                            } else {
                                service.cancelOrder(TENANT, no, null);
                            }
                        });
                        return 1;
                    } catch (BusinessException conflict) {
                        assertThat(conflict.getCode()).isIn("B2003", "A1004");
                        return 0;
                    }
                })).toList();
                int paid = workers.get(0).get(15, TimeUnit.SECONDS);
                int cancelled = workers.get(1).get(15, TimeUnit.SECONDS);
                int timedOut = workers.get(2).get(15, TimeUnit.SECONDS);
                assertThat(paid + cancelled + timedOut).isOne();
                if (expired) assertThat(paid).isZero();
                else assertThat(timedOut).isZero();
                assertThat(service.closeExpiredOrders(10)).isZero();
                assertThat(sql.queryForObject("SELECT stock FROM t_product_sku WHERE id=?", Integer.class, sku))
                        .isEqualTo(paid == 1 ? 3 : 4);
                assertThat(sql.queryForObject("SELECT status FROM t_order WHERE order_no=?", String.class, no))
                        .isEqualTo(paid == 1 ? "PROCESSING" : "CANCELLED");
                assertThat(sql.queryForList("SELECT event_type FROM t_outbox_event WHERE aggregate_id=? "
                        + "ORDER BY id", String.class, no))
                        .containsExactly("ORDER_CREATED", paid == 1 ? "ORDER_PAID" : "ORDER_CANCELLED");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private void brokenLineDoesNotStarveOtherOrders(OfflineCommerceTest f, JdbcTemplate sql, PaymentWindow window) {
        var sku = f.seed(TENANT, "ON_SALE");
        String bad = f.checkout.checkout(request(sku), "fault").getOrderNo();
        String good = f.checkout.checkout(request(sku), "available").getOrderNo();
        f.db.commit(true);
        assertThat(sql.update("UPDATE t_order SET payment_expires_at_ms=1 WHERE order_no IN (?,?)",
                bad, good)).isEqualTo(2);
        assertThat(sql.update("UPDATE t_order_item SET sku_id=-7 WHERE order_no=?", bad)).isOne();
        var closer = f.isolatedPayment(window);
        assertThat(closer.closeExpiredOrders(1)).isZero();
        assertThat(closer.closeExpiredOrders(1)).isOne();
        assertThat(closer.closeExpiredOrders(1)).isZero();
        assertThat(sql.queryForObject("SELECT close_failure_count FROM t_order WHERE order_no=?", Integer.class, bad))
                .isOne();
        assertThat(sql.queryForObject("SELECT status FROM t_order WHERE order_no=?", String.class, bad))
                .isEqualTo("STOCK_CONFIRMED");
        assertThat(sql.queryForObject("SELECT status FROM t_order WHERE order_no=?", String.class, good))
                .isEqualTo("CANCELLED");
        assertThat(sql.queryForObject("SELECT stock FROM t_product_sku WHERE id=?", Integer.class, sku))
                .isEqualTo(3);
    }

    private void tiedOrderTimesHaveStablePages(OfflineCommerceTest f, JdbcTemplate sql) {
        String first = f.checkout.checkout(request(f.id), "page-first").getOrderNo();
        String second = f.checkout.checkout(request(f.id), "page-second").getOrderNo();
        f.db.commit(true);
        assertThat(sql.update("UPDATE t_order SET created_at=TIMESTAMP '2099-01-01 00:00:00' "
                + "WHERE order_no IN (?,?)", first, second)).isEqualTo(2);
        var query = new com.yuzhuang.order.service.impl.OrderQueryServiceImpl(f.orders, f.items);
        assertThat(query.listOrders(TENANT, null, null, 1, 1).getItems())
                .extracting(row -> row.getOrderNo()).containsExactly(second);
        assertThat(query.listOrders(TENANT, null, null, 2, 1).getItems())
                .extracting(row -> row.getOrderNo()).containsExactly(first);
    }

    private static void expect(String code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                ex -> assertThat(ex.getCode()).isEqualTo(code));
    }
}
