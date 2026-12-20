package com.yuzhuang.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.common.context.TenantContext;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.config.AppEnvironment;
import com.yuzhuang.inventory.entity.ProductSku;
import com.yuzhuang.inventory.mapper.ProductSkuMapper;
import com.yuzhuang.inventory.service.impl.InventoryServiceImpl;
import com.yuzhuang.order.dto.OrderCheckoutRequest;
import com.yuzhuang.order.dto.GuestOrderRecoveryRequest;
import com.yuzhuang.order.service.GuestOrderService;
import com.yuzhuang.order.dto.OrderItemRequest;
import com.yuzhuang.order.dto.PaymentSandboxPayRequest;
import com.yuzhuang.order.dto.ReceiverAddress;
import com.yuzhuang.order.entity.Order;
import com.yuzhuang.order.enums.FulfillmentStatus;
import com.yuzhuang.order.enums.OrderSource;
import com.yuzhuang.order.enums.OrderStatus;
import com.yuzhuang.order.mapper.OrderItemMapper;
import com.yuzhuang.order.mapper.OrderMapper;
import com.yuzhuang.order.service.impl.OrderFulfillmentServiceImpl;
import com.yuzhuang.order.service.impl.OrderPaymentClosureServiceImpl;
import com.yuzhuang.order.service.impl.OrderServiceImpl;
import com.yuzhuang.order.support.PaymentWindow;
import com.yuzhuang.order.support.QueryTokens;
import com.yuzhuang.outbox.mapper.OutboxEventMapper;
import com.yuzhuang.product.dto.ProductStatusRequest;
import com.yuzhuang.product.dto.ProductUpsertRequest;
import com.yuzhuang.product.service.impl.ProductAdminServiceImpl;
import com.yuzhuang.product.service.impl.ProductQueryServiceImpl;
import com.yuzhuang.web.security.EndpointSecurityPolicy;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Default tests use in-memory H2. A separate opt-in IT supplies its own isolated datasource. */
class OfflineCommerceTest {
    static final String TENANT = "shop-a";
    static final BigDecimal PRICE = new BigDecimal("8.50");
    static final PaymentWindow WINDOW = new PaymentWindow(7, true, new AppEnvironment("test", true), System::currentTimeMillis);
    static final PaymentSandboxPayRequest PAY = new PaymentSandboxPayRequest("SANDBOX", "fixture");
    SqlSessionFactory factory;
    SqlSession db;
    ProductSkuMapper products;
    OrderMapper orders;
    OrderItemMapper items;
    OutboxEventMapper events;
    InventoryServiceImpl inventory;
    OrderServiceImpl checkout;
    OrderPaymentClosureServiceImpl payment;
    OrderFulfillmentServiceImpl fulfillment;
    Long id;

    @BeforeEach
    void setup() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:isolated_" + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        new ResourceDatabasePopulator(new ClassPathResource("schema-test.sql")).execute(ds);
        setupWith(ds);
    }

    void setupWith(DriverManagerDataSource ds) {
        var config = new MybatisConfiguration(new Environment("fixture", new JdbcTransactionFactory(), ds));
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(ProductSkuMapper.class);
        config.addMapper(OrderMapper.class);
        config.addMapper(OrderItemMapper.class);
        config.addMapper(OutboxEventMapper.class);
        factory = new MybatisSqlSessionFactoryBuilder().build(config);
        db = factory.openSession(false);
        products = db.getMapper(ProductSkuMapper.class);
        orders = db.getMapper(OrderMapper.class);
        items = db.getMapper(OrderItemMapper.class);
        events = db.getMapper(OutboxEventMapper.class);
        inventory = new InventoryServiceImpl(products);
        checkout = new OrderServiceImpl(orders, items, events, inventory, new ObjectMapper(), WINDOW);
        payment = payment(WINDOW);
        fulfillment = new OrderFulfillmentServiceImpl(orders);
        TenantContext.setTenantId(TENANT);
        id = seed(TENANT, "ON_SALE");
        db.commit();
    }

    OrderPaymentClosureServiceImpl payment(PaymentWindow window) {
        return new OrderPaymentClosureServiceImpl(orders, items, events, inventory, new ObjectMapper(), window, txManager());
    }

    org.springframework.jdbc.datasource.DataSourceTransactionManager txManager() {
        return new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                factory.getConfiguration().getEnvironment().getDataSource());
    }

    OrderPaymentClosureServiceImpl isolatedPayment(PaymentWindow window) {
        var data = factory.getConfiguration().getEnvironment().getDataSource();
        var config = new MybatisConfiguration(new Environment("closure",
                new org.mybatis.spring.transaction.SpringManagedTransactionFactory(), data));
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(ProductSkuMapper.class);
        config.addMapper(OrderMapper.class);
        config.addMapper(OrderItemMapper.class);
        config.addMapper(OutboxEventMapper.class);
        var sessions = new org.mybatis.spring.SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        return new OrderPaymentClosureServiceImpl(sessions.getMapper(OrderMapper.class),
                sessions.getMapper(OrderItemMapper.class), sessions.getMapper(OutboxEventMapper.class),
                new InventoryServiceImpl(sessions.getMapper(ProductSkuMapper.class)),
                new ObjectMapper(), window, txManager());
    }

    @AfterEach
    void close() throws Exception {
        TenantContext.clear();
        if (db != null) {
            try (var session = db) {
                db.rollback(true);
                if ("H2".equals(db.getConnection().getMetaData().getDatabaseProductName())) {
                    try (var statement = db.getConnection().createStatement()) {
                        statement.execute("SET DB_CLOSE_DELAY 0");
                    }
                }
            }
        }
    }

    Long seed(String tenant, String status) {
        ProductSku s = ProductSku.builder().tenantId(tenant).stock(4).price(PRICE)
                .skuCode(UUID.randomUUID().toString()).spuName("Fixture").version(0)
                .status(status).createdAt(LocalDateTime.now()).build();
        products.insert(s);
        return s.getId();
    }

    static OrderCheckoutRequest request(Long id) {
        return new OrderCheckoutRequest(OrderSource.H5_PRIVATE, "sample",
                List.of(new OrderItemRequest(id, 1, PRICE)),
                new ReceiverAddress("Fixture", "synthetic", "test only"));
    }

    private Order stored() {
        return orders.selectOne(null);
    }

    private static void rejected(String code, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(code));
    }

    @Test
    void detailAndStockUseTheSameScopeAndCompareTheSubmittedPrice() {
        var query = new ProductQueryServiceImpl(products);
        var unavailable = List.of(seed("shop-b", "ON_SALE"), seed(TENANT, "OFF_SHELF"));
        db.commit(true);
        for (Long blocked : unavailable) {
            rejected("A1004", () -> query.getProductDetail(blocked));
            rejected("A1004", () -> checkout.checkout(request(blocked), "foreign"));
            // A direct SqlSession has no Spring proxy. Mirror rollbackFor on each failure.
            db.rollback(true);
            assertThat(orders.selectCount(null)).isZero();
            assertThat(products.decreaseStockCas(TENANT, blocked, 1, PRICE)).isZero();
            assertThat(products.selectById(blocked).getStock()).isEqualTo(4);
        }
        Long global = seed("global", "ON_SALE");
        assertThat(query.getProductDetail(global).getId()).isEqualTo(global);
        assertThat(products.decreaseStockCas(TENANT, global, 1, PRICE)).isOne();
        assertThat(products.decreaseStockCas(TENANT, id, 1, BigDecimal.ONE)).isZero();
        assertThat(products.decreaseStockCas(TENANT, id, -1, PRICE)).isZero();
        var bad = request(id);
        bad.getItems().get(0).setExpectedUnitPrice(BigDecimal.ONE);
        rejected("B2005", () -> checkout.checkout(bad, "price"));
        db.rollback(true);
        rejected("A1001", () -> checkout.checkout(request(id), " "));
        assertThat(products.selectById(id).getStock()).isEqualTo(4);
        assertThat(orders.selectCount(null)).isZero();
        assertThat(events.selectCount(null)).isZero();
    }

    @Test
    void proofBoundRecoveryNeedsBothSameRequestAndSameProof() {
        var req = request(id);
        var proof = QueryTokens.generate();
        req.setRecoveryToken(proof);
        var first = checkout.checkout(req, "h5r-intent");
        assertThat(first.isReplayed()).isFalse();
        assertThat(QueryTokens.matches(first.getQueryToken(), stored().getQueryTokenHash())).isTrue();
        assertThat(stored().getQueryTokenHash()).isNotEqualTo(proof);
        req.getItems().get(0).setExpectedUnitPrice(new BigDecimal("8.500"));
        var again = checkout.checkout(req, "h5r-intent");
        assertThat(again.getOrderNo()).isEqualTo(first.getOrderNo());
        assertThat(again.getQueryToken()).isEqualTo(proof);
        assertThat(again.isReplayed()).isTrue();
        var guest = new GuestOrderService(orders, payment);
        var lookup = new com.yuzhuang.order.dto.GuestOrderLookupRequest(first.getOrderNo(), proof);
        var batch = new com.yuzhuang.order.dto.GuestOrderListRequest(java.util.List.of(lookup));
        var cancel = new com.yuzhuang.order.dto.GuestOrderCancelRequest(first.getOrderNo(), proof, "fixture");
        assertThat(guest.lookup(TENANT, lookup).getOrderNo()).isEqualTo(first.getOrderNo());
        rejected("A1004", () -> guest.lookup("shop-b", lookup));
        rejected("A1004", () -> guest.cancel("shop-b", cancel));
        assertThat(guest.list("shop-b", batch).get(0).getOrder()).isNull();
        assertThat(guest.list(TENANT, batch).get(0).getOrder().getOrderNo()).isEqualTo(first.getOrderNo());
        var recovery = new GuestOrderRecoveryRequest("h5r-intent", proof);
        assertThat(guest.recover(TENANT, recovery).getOrderNo()).isEqualTo(first.getOrderNo());
        rejected("A1004", () -> guest.recover("shop-b", recovery));
        rejected("A1004", () -> guest.recover(TENANT,
                new GuestOrderRecoveryRequest("h5r-intent", QueryTokens.generate())));
        req.setRemark("other");
        rejected("B2006", () -> checkout.checkout(req, "h5r-intent"));
        req.setRemark("sample");
        req.setRecoveryToken(QueryTokens.generate());
        rejected("B2006", () -> checkout.checkout(req, "h5r-intent"));
        rejected("A1001", () -> checkout.checkout(request(id), "h5r-intent"));
        assertThat(products.selectById(id).getStock()).isEqualTo(3);
        assertThat(events.selectCount(null)).isOne();
        assertThat(orders.selectCount(null)).isOne();
    }

    @Test
    void legacyReplayDoesNotIssueAnotherProofAndCannotChangeTheOrder() {
        var first = checkout.checkout(request(id), "legacy");
        assertThat(first.getQueryToken()).isNotBlank();
        assertThat(checkout.checkout(request(id), "legacy").getQueryToken()).isNull();
        var changed = request(id);
        changed.getItems().get(0).setQuantity(2);
        rejected("B2006", () -> checkout.checkout(changed, "legacy"));
        var alternate = request(id);
        alternate.getReceiverAddress().setDetailedAddress("changed");
        rejected("B2006", () -> checkout.checkout(alternate, "legacy"));
    }

    @Test
    void sandboxIsClosedByDefaultAndLatePaymentCannotBeatTheCloser() {
        var order = checkout.checkout(request(id), "expire");
        var no = order.getOrderNo();
        for (var window : List.of(
                new PaymentWindow(7, true, new AppEnvironment("prod", true), System::currentTimeMillis),
                new PaymentWindow(7, true, new AppEnvironment("other", true), System::currentTimeMillis),
                new PaymentWindow(7, true, new AppEnvironment("demo", false), System::currentTimeMillis),
                new PaymentWindow(7, false, new AppEnvironment("test", true), System::currentTimeMillis))) {
            rejected("A1003", () -> payment(window).sandboxPay(TENANT, no, PAY));
        }
        var created = stored();
        assertThat(order.getExpireTime()).isEqualTo(created.getCreatedAt().plusMinutes(7)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
        created.setPaymentExpiresAtMs(System.currentTimeMillis() - 1);
        orders.updateById(created);
        rejected("B2003", () -> payment.sandboxPay(TENANT, no, PAY));
        db.commit(true);
        var closer = isolatedPayment(WINDOW);
        assertThat(closer.closeExpiredOrders(3)).isOne();
        assertThat(closer.closeExpiredOrders(3)).isZero();
        db.clearCache();
        assertThat(products.selectById(id).getStock()).isEqualTo(4);
        assertThat(events.selectCount(null)).isEqualTo(2);
    }

    @Test
    void paidPendingOrderCanShipExactlyOnceWithoutCarrier() {
        var no = checkout.checkout(request(id), "ship").getOrderNo();
        rejected("B2003", () -> fulfillment.startPicking(TENANT, no));
        payment.sandboxPay(TENANT, no, PAY);
        payment.sandboxPay(TENANT, no, PAY);
        assertThat(events.selectCount(null)).isEqualTo(2);
        rejected("A1004", () -> fulfillment.startPicking("shop-b", no));
        assertThat(fulfillment.startPicking(TENANT, no).getFulfillmentStatus()).isEqualTo("PICKING");
        rejected("B2003", () -> fulfillment.startPicking(TENANT, no));
        fulfillment.markReady(TENANT, no);
        assertThat(fulfillment.shipOrder(TENANT, no).getShippedAt()).isNotNull();
        assertThat(stored().getShippedAt()).isNotNull();
        rejected("B2003", () -> fulfillment.shipOrder(TENANT, no));
        rejected("B2003", () -> payment.cancelOrder(TENANT, no, null));
    }

    @Test
    void partialOrCancelledRowsCannotBypassFulfillment() {
        String no = checkout.checkout(request(id), "bad-state").getOrderNo();
        var row = stored();
        row.setFulfillmentStatus(FulfillmentStatus.READY);
        orders.updateById(row);
        rejected("B2003", () -> fulfillment.shipOrder(TENANT, no));
        row.setStatus(OrderStatus.PROCESSING);
        row.setPaidAt(LocalDateTime.now());
        orders.updateById(row);
        rejected("B2003", () -> fulfillment.shipOrder(TENANT, no));
        row.setPayChannel("SANDBOX");
        row.setPayTradeNo("reference");
        row.setStatus(OrderStatus.CANCELLED);
        orders.updateById(row);
        rejected("B2003", () -> fulfillment.shipOrder(TENANT, no));
        assertThat(stored().getShippedAt()).isNull();
    }

    @Test
    void failedRestoreRollsBackCancellationAndDoesNotEmitAnEvent() {
        var no = checkout.checkout(request(id), "cancel").getOrderNo();
        db.commit();
        rejected("B2003", () -> inventory.restoreStock("shop-b", id, 1));
        products.deleteById(id);
        rejected("B2003", () -> payment.cancelOrder(TENANT, no, null));
        db.rollback(true);
        assertThat(stored().getStatus()).isEqualTo(OrderStatus.STOCK_CONFIRMED);
        assertThat(events.selectCount(null)).isOne();
        payment.cancelOrder(TENANT, no, null);
        rejected("B2003", () -> payment.cancelOrder(TENANT, no, null));
        assertThat(products.selectById(id).getStock()).isEqualTo(4);
    }

    @Test
    void previouslyLoadedProductCannotOverwriteConcurrentCheckout() {
        var admin = new ProductAdminServiceImpl(products, org.mockito.Mockito.mock(com.yuzhuang.audit.service.AuditService.class));
        var edit = new ProductUpsertRequest("fixture", "changed", PRICE, 99, "ON_SALE");
        edit.setVersion(0);
        checkout.checkout(request(id), "stock");
        rejected("B2007", () -> admin.updateProduct(id, edit, TENANT));
        var updated = admin.updateStatus(id, new ProductStatusRequest("OFF_SHELF"), TENANT);
        assertThat(updated.getStock()).isEqualTo(3);
        assertThat(updated.getVersion()).isEqualTo(2);
        assertThat(products.selectById(id).getStock()).isEqualTo(3);
        edit.setVersion(2);
        assertThat(admin.updateProduct(id, edit, TENANT).getVersion()).isEqualTo(3);
    }

    @Test
    void checkoutFailureAfterFirstDeductionRollsBackAllLines() {
        var req = request(id);
        var missing = new OrderItemRequest(123456L, 1, PRICE);
        req.setItems(List.of(req.getItems().get(0),missing));
        rejected("A1004", () -> checkout.checkout(req, "partial"));
        db.rollback(true);
        assertThat(products.selectById(id).getStock()).isEqualTo(4);
        assertThat(orders.selectCount(null)).isZero();
        assertThat(events.selectCount(null)).isZero();
    }

    @Test
    void profileAndStartPickingHaveExplicitRoleRules() {
        var policy = new EndpointSecurityPolicy();
        for (var rule : List.of(policy.resolve("PUT", "/api/v1/products/1/profile"),
                policy.resolve("POST", "/api/v1/orders/fixture/start-picking"))) {
            assertThat(rule.access()).isEqualTo(EndpointSecurityPolicy.Access.ROLES);
            assertThat(rule.roles()).containsExactlyInAnyOrder("COOPERATIVE","PLATFORM_ADMIN","VILLAGE");
        }
    }


    @Test
    void competingTransactionsCannotOversellOrDuplicateAnOrder() throws Exception {
        // Each worker gets a separate JDBC connection and transaction.
        var pool = Executors.newFixedThreadPool(8);
        try {
            var start = new CountDownLatch(1);
            var work = IntStream.range(0, 8).mapToObj(i -> pool.submit(() -> {
                TenantContext.setTenantId(TENANT);
                try (var session = factory.openSession(false)) {
                    var service = new OrderServiceImpl(session.getMapper(OrderMapper.class),
                            session.getMapper(OrderItemMapper.class), session.getMapper(OutboxEventMapper.class),
                            new InventoryServiceImpl(session.getMapper(ProductSkuMapper.class)),
                            new ObjectMapper(), WINDOW);
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("start timeout");
                    }
                    try {
                        service.checkout(request(id), "checkout-" + i);
                        session.commit();
                        return 1;
                    } catch (BusinessException e) {
                        assertThat(e.getCode()).isEqualTo("B2001");
                        session.rollback(true);
                        return 0;
                    }
                } finally {
                    TenantContext.clear();
                }
            })).toList();
            start.countDown();
            int accepted = 0;
            for (var job : work) {
                accepted += job.get(25, TimeUnit.SECONDS);
            }
            db.clearCache();
            assertThat(accepted).isEqualTo(4);
            assertThat(products.selectById(id).getStock()).isZero();
            assertThat(orders.selectCount(null)).isEqualTo(4);
            assertThat(items.selectCount(null)).isEqualTo(4);
            assertThat(events.selectCount(null)).isEqualTo(4);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void paymentAndCancellationRaceHasOneWinnerAndMatchingStock() throws Exception {
        var no = checkout.checkout(request(id), "race").getOrderNo();
        db.commit();
        var pool = Executors.newFixedThreadPool(2);
        try {
            var start = new CountDownLatch(1);
            var work = IntStream.range(0, 2).mapToObj(i -> pool.submit(() -> {
                try (var session = factory.openSession(false)) {
                    var service = new OrderPaymentClosureServiceImpl(session.getMapper(OrderMapper.class),
                            session.getMapper(OrderItemMapper.class), session.getMapper(OutboxEventMapper.class),
                            new InventoryServiceImpl(session.getMapper(ProductSkuMapper.class)),
                            new ObjectMapper(), WINDOW, txManager());
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("start timeout");
                    }
                    try {
                        if (i == 0) {
                            service.sandboxPay(TENANT, no, PAY);
                        } else {
                            service.cancelOrder(TENANT, no, null);
                        }
                        session.commit();
                        return 1;
                    } catch (BusinessException e) {
                        assertThat(e.getCode()).isIn("B2003", "A1004");
                        session.rollback(true);
                        return 0;
                    }
                }
            })).toList();
            start.countDown();
            assertThat(work.get(0).get(25, TimeUnit.SECONDS) + work.get(1).get(25, TimeUnit.SECONDS)).isOne();
            db.clearCache();
            var order = stored();
            assertThat(order.getStatus()).isIn(OrderStatus.CANCELLED, OrderStatus.PROCESSING);
            assertThat(products.selectById(id).getStock()).isEqualTo(order.hasPaymentRecord() ? 3 : 4);
            assertThat(events.selectCount(null)).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sandboxRejectsUnknownChannelEvenIfEnabled() {
        var no = checkout.checkout(request(id), "channel-guard").getOrderNo();
        rejected("A1001", () -> payment.sandboxPay(TENANT, no,
                new PaymentSandboxPayRequest("OTHER", "fixture-channel")));
        assertThat(stored().getPaidAt()).isNull();
        assertThat(events.selectCount(null)).isOne();
    }

    @Test
    void sandboxReceiptCannotAuthorizeTwoOrders() {
        var one = checkout.checkout(request(id), "receipt-first").getOrderNo();
        var two = checkout.checkout(request(id), "receipt-second").getOrderNo();
        payment.sandboxPay(TENANT, one, PAY);
        db.commit();
        rejected("B2003", () -> payment.sandboxPay(TENANT, two, PAY));
        db.rollback(true);
        assertThat(events.selectCount(null)).isEqualTo(3);
        assertThat(orders.selectList(null)).filteredOn(Order::hasPaymentRecord).hasSize(1);
    }

    @Test
    void aReplayMustKeepTheOriginalDeadline() {
        var first = checkout.checkout(request(id), "stored-timeout");
        var reconfigured = new OrderServiceImpl(orders, items, events, inventory, new ObjectMapper(),
                new PaymentWindow(1, true, new AppEnvironment("test", true), System::currentTimeMillis));
        assertThat(reconfigured.checkout(request(id), "stored-timeout").getExpireTime())
                .isEqualTo(first.getExpireTime());
    }

    @Test
    void anExactDeadlineClosesOnceAndUnresolvedLegacyRowsAreNeverAutoCharged() {
        var checkoutRow = checkout.checkout(request(id), "exact-clock");
        long end = checkoutRow.getExpireTime();
        var exact = new PaymentWindow(90, true, new AppEnvironment("test", true), () -> end);
        db.commit(true);
        rejected("B2003", () -> payment(exact).sandboxPay(TENANT, checkoutRow.getOrderNo(), PAY));
        db.rollback(true);
        var closer = isolatedPayment(exact);
        assertThat(closer.closeExpiredOrders(1)).isOne();
        assertThat(closer.closeExpiredOrders(1)).isZero();
        db.clearCache();
        assertThat(products.selectById(id).getStock()).isEqualTo(4);
        assertThat(events.selectCount(null)).isEqualTo(2);

        var old = checkout.checkout(request(id), "legacy-time");
        orders.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                .eq(Order::getOrderNo, old.getOrderNo())
                .set(Order::getPaymentExpiresAtMs, null));
        db.commit(true);
        assertThat(checkout.checkout(request(id), "legacy-time").getExpireTime()).isNull();
        rejected("B2003", () -> payment.sandboxPay(TENANT, old.getOrderNo(), PAY));
        db.rollback(true);
        assertThat(closer.closeExpiredOrders(2)).isZero();
        assertThat(products.selectById(id).getStock()).isEqualTo(3);
    }

    @Test
    void timeoutIsolatesBrokenLinesAndBacksOffWithoutRepeatedStockCredit() {
        var bad = checkout.checkout(request(id), "broken");
        var good = checkout.checkout(request(id), "healthy");
        long boundary = Math.max(good.getExpireTime(), bad.getExpireTime());
        var now = new java.util.concurrent.atomic.AtomicLong(boundary);
        var clock = new PaymentWindow(1, true, new AppEnvironment("test", true), now::get);
        // One valid item is credited before a failing restore. Both changes must roll back.
        var line = items.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<
                com.yuzhuang.order.entity.OrderItem>().eq(com.yuzhuang.order.entity.OrderItem::getOrderNo,
                bad.getOrderNo())).get(0);
        line.setId(null);
        line.setSkuId(-7L);
        items.insert(line);
        db.commit(true);
        var closer = isolatedPayment(clock);
        assertThat(closer.closeExpiredOrders(2)).isOne();
        assertThat(closer.closeExpiredOrders(2)).isZero();
        db.clearCache();
        var order = orders.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Order>()
                .eq(Order::getOrderNo, bad.getOrderNo()));
        assertThat(order.getCloseFailureCount()).isOne();
        assertThat(order.getCloseRetryAfterMs()).isEqualTo(boundary + 60_000L);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.STOCK_CONFIRMED);
        for (int attempt = 2; attempt <= 4; attempt++) {
            now.addAndGet(301_000L);
            assertThat(closer.closeExpiredOrders(2)).isZero();
            db.clearCache();
            assertThat(orders.selectById(order.getId()).getCloseFailureCount()).isEqualTo(Math.min(attempt, 3));
        }
        assertThat(products.selectById(id).getStock()).isEqualTo(3);
        assertThat(events.selectCount(null)).isEqualTo(3);
    }

    @Test
    void incompletePaymentOrAdvancedFulfillmentCannotBeReusedOrCancelled() {
        var no = checkout.checkout(request(id), "partial-receipt").getOrderNo();
        var row = stored();
        row.setPayChannel("SANDBOX");
        orders.updateById(row);
        rejected("B2003", () -> payment.sandboxPay(TENANT, no, PAY));
        rejected("B2003", () -> payment.cancelOrder(TENANT, no, null));
        orders.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Order>()
                .eq(Order::getOrderNo, no).set(Order::getPayChannel, null)
                .set(Order::getFulfillmentStatus, FulfillmentStatus.PICKING));
        rejected("B2003", () -> payment.sandboxPay(TENANT, no, PAY));
        rejected("B2003", () -> payment.cancelOrder(TENANT, no, null));
        assertThat(products.selectById(id).getStock()).isEqualTo(3);
        assertThat(events.selectCount(null)).isOne();
    }
}
