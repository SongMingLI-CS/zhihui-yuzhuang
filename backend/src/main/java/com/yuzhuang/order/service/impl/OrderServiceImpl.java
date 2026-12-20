package com.yuzhuang.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.common.context.TenantContext;
import com.yuzhuang.common.enums.ResultCode;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.inventory.entity.ProductSku;
import com.yuzhuang.inventory.service.InventoryService;
import com.yuzhuang.order.dto.OrderCheckoutRequest;
import com.yuzhuang.order.dto.OrderCheckoutResponse;
import com.yuzhuang.order.dto.OrderItemRequest;
import com.yuzhuang.order.entity.Order;
import com.yuzhuang.order.entity.OrderItem;
import com.yuzhuang.order.enums.FulfillmentStatus;
import com.yuzhuang.order.enums.OrderSource;
import com.yuzhuang.order.enums.OrderStatus;
import com.yuzhuang.order.mapper.OrderItemMapper;
import com.yuzhuang.order.mapper.OrderMapper;
import com.yuzhuang.order.support.QueryTokens;
import com.yuzhuang.order.support.PaymentWindow;
import com.yuzhuang.order.service.OrderService;
import com.yuzhuang.outbox.entity.OutboxEvent;
import com.yuzhuang.outbox.mapper.OutboxEventMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 特产下单交易编排实现。
 *
 * <p>事务边界：{@code checkout} 全程处于一个 {@code @Transactional} 中，
 * 依次完成意图占位 → CAS 扣库存 → 订单确认与明细落库 → Outbox 事件落库，
 * 任一步失败整体回滚（rollbackFor = Exception.class）。
 */
@Slf4j
@Service
public class OrderServiceImpl implements OrderService {

    /** Outbox 事件常量 */
    private static final int MAX_ORDER_NUMBER_ATTEMPTS = 3;
    private static final String AGGREGATE_TYPE_ORDER = "ORDER";
    private static final String EVENT_TYPE_ORDER_CREATED = "ORDER_CREATED";
    private static final String OUTBOX_STATUS_PENDING = "PENDING";

    /** 订单号序列（进程内自增，配合毫秒时间戳保证唯一） */
    private static final AtomicLong ORDER_SEQ =
            new AtomicLong(ThreadLocalRandom.current().nextInt(1000, 9000));

    private static final DateTimeFormatter ORDER_NO_TS =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");

    private final OrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final OutboxEventMapper outboxEventMapper;
    private final InventoryService inventoryService;
    private final ObjectMapper objectMapper;
    private final PaymentWindow paymentWindow;

    public OrderServiceImpl(OrderMapper orderMapper,
                            OrderItemMapper orderItemMapper,
                            OutboxEventMapper outboxEventMapper,
                            InventoryService inventoryService,
                            ObjectMapper objectMapper,
                            PaymentWindow paymentWindow) {
        this.orderMapper = orderMapper;
        this.orderItemMapper = orderItemMapper;
        this.outboxEventMapper = outboxEventMapper;
        this.inventoryService = inventoryService;
        this.objectMapper = objectMapper;
        this.paymentWindow = paymentWindow;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderCheckoutResponse checkout(OrderCheckoutRequest request, String idempotencyKey) {
        String tenantId = TenantContext.getTenantId();
        String recovery = request.getRecoveryToken();
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128
                || !idempotencyKey.equals(idempotencyKey.strip())
                || (recovery != null && !recovery.matches("[A-Za-z0-9_-]{32}"))
                || (idempotencyKey.startsWith("h5r-") != (recovery != null))
                || (recovery != null && (!idempotencyKey.matches("h5r-[A-Za-z0-9_-]+")
                    || idempotencyKey.contains(recovery)))) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "购买标识或恢复凭证格式错误");
        }
        Order existing = findIntent(tenantId, idempotencyKey);
        if (existing != null) {
            return replay(request, existing);
        }

        String queryToken = recovery == null ? QueryTokens.generate() : recovery;
        Order order = Order.builder()
                .tenantId(tenantId)
                .idempotencyKey(idempotencyKey)
                .orderSource(request.getOrderSource())
                .status(OrderStatus.STOCK_CONFIRMED)
                .fulfillmentStatus(FulfillmentStatus.PENDING)
                .recipientName(request.getReceiverAddress().getRecipientName().strip())
                .recipientPhone(request.getReceiverAddress().getPhone())
                .detailedAddress(request.getReceiverAddress().getDetailedAddress().strip())
                .remark(normalizeRemark(request.getRemark()))
                .queryTokenHash(QueryTokens.hash(queryToken))
                .build();
        // Reserve before touching SKU stock. A competing buyer with the same key may
        // own the final unit. A second stock check must never hide that buyer's receipt.
        for (int attempt = 1; ; attempt++) {
            order.setOrderNo(generateOrderNo());
            if (orderMapper.reserveCheckout(order) == 1) {
                break;
            }
            Order winner = findIntent(tenantId, idempotencyKey);
            if (winner != null) {
                return replay(request, winner);
            }
            // No winning intent. Retry a generated number collision with the SAME key.
            if (attempt == MAX_ORDER_NUMBER_ATTEMPTS) {
                throw new BusinessException(ResultCode.ORDER_ALLOCATION_CONFLICT);
            }
        }
        String orderNo = order.getOrderNo();

        // 3. 逐项 CAS 扣库存 + 计价（以数据库 SKU 实时价为唯一计价依据）
        List<OrderItem> items = new ArrayList<>(request.getItems().size());
        BigDecimal totalAmount = BigDecimal.ZERO;
        for (OrderItemRequest itemReq : request.getItems()) {
            ProductSku sku = inventoryService.getSku(tenantId, itemReq.getSkuId());
            if (sku == null) {
                throw new BusinessException(ResultCode.NOT_FOUND, "商品已不可用");
            }
            if (itemReq.getExpectedUnitPrice() == null
                    || sku.getPrice().compareTo(itemReq.getExpectedUnitPrice()) != 0) {
                throw new BusinessException(ResultCode.PRICE_CHANGED);
            }
            inventoryService.deductStock(tenantId, sku.getId(), itemReq.getQuantity(), sku.getPrice());

            BigDecimal unitPrice = sku.getPrice();
            BigDecimal subtotal = unitPrice.multiply(BigDecimal.valueOf(itemReq.getQuantity()));
            totalAmount = totalAmount.add(subtotal);

            items.add(OrderItem.builder()
                    .orderNo(orderNo)
                    .skuId(sku.getId())
                    .quantity(itemReq.getQuantity())
                    .unitPrice(unitPrice)
                    .subtotal(subtotal)
                    .build());
        }

        long startedAtMs = paymentWindow.nowMs();
        order.setCreatedAt(paymentWindow.localTime(startedAtMs));
        order.setPaymentExpiresAtMs(paymentWindow.expiresAt(startedAtMs));
        order.setTotalAmount(totalAmount);
        requireOne(orderMapper.update(null, new LambdaUpdateWrapper<Order>()
                .eq(Order::getTenantId, tenantId)
                .eq(Order::getOrderNo, orderNo)
                .eq(Order::getIdempotencyKey, idempotencyKey)
                .eq(Order::getStatus, OrderStatus.PENDING_PAY)
                .set(Order::getStatus, OrderStatus.STOCK_CONFIRMED)
                .set(Order::getTotalAmount, totalAmount)
                .set(Order::getCreatedAt, order.getCreatedAt())
                .set(Order::getPaymentExpiresAtMs, order.getPaymentExpiresAtMs())));

        // 5. 明细落库
        for (OrderItem item : items) {
            requireOne(orderItemMapper.insert(item));
        }

        // 6. 构建并写入 Outbox 事件（与订单同事务，状态 PENDING）
        requireOne(outboxEventMapper.insert(buildOutboxEvent(order, items)));

        log.info("[order] checkout success");
        return toResponse(order, queryToken, false);
    }

    private static void requireOne(int affected) {
        if (affected != 1) {
            throw new BusinessException(ResultCode.SYSTEM_ERROR, "订单写入未完成");
        }
    }

    private Order findIntent(String tenantId, String key) {
        return orderMapper.selectOne(new LambdaQueryWrapper<Order>()
                .eq(Order::getTenantId, tenantId)
                .eq(Order::getIdempotencyKey, key));
    }

    private OrderCheckoutResponse replay(OrderCheckoutRequest request, Order existing) {
        String recovery = request.getRecoveryToken();
        if ((recovery != null && !QueryTokens.matches(recovery, existing.getQueryTokenHash()))
                || !sameIntent(request, existing)) {
            throw new BusinessException(ResultCode.INTENT_MISMATCH);
        }
        if (!isReplayable(existing.getStatus())) {
            throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "原订单已关闭，请核对订单");
        }
        return toResponse(existing, recovery, true);
    }

    private static String normalizeRemark(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private boolean sameIntent(OrderCheckoutRequest request, Order order) {
        var address = request.getReceiverAddress();
        if (request.getOrderSource() != order.getOrderSource()
                || !Objects.equals(normalizeRemark(request.getRemark()), normalizeRemark(order.getRemark()))
                || !Objects.equals(address.getRecipientName().strip(), order.getRecipientName().strip())
                || !Objects.equals(address.getPhone(), order.getRecipientPhone())
                || !Objects.equals(address.getDetailedAddress().strip(), order.getDetailedAddress().strip())) {
            return false;
        }
        // Preserve line order, repeated SKUs and quantities. Decimal scale is not part of a price.
        var lines = orderItemMapper.selectList(new LambdaQueryWrapper<OrderItem>()
                .eq(OrderItem::getOrderNo, order.getOrderNo()).orderByAsc(OrderItem::getId));
        if (lines.size() != request.getItems().size()) {
            return false;
        }
        for (int i = 0; i < lines.size(); i++) {
            var stored = lines.get(i);
            var input = request.getItems().get(i);
            if (!Objects.equals(input.getSkuId(), stored.getSkuId())
                    || !Objects.equals(input.getQuantity(), stored.getQuantity())
                    || stored.getUnitPrice().compareTo(input.getExpectedUnitPrice()) != 0) {
                return false;
            }
        }
        return true;
    }
    private boolean isReplayable(OrderStatus status) {
        return status != null && status != OrderStatus.CANCELLED;
    }

    /** 组装响应：下单成功 status=STOCK_CONFIRMED，expireTime = 创建时刻 + 支付超时。 */
    private OrderCheckoutResponse toResponse(Order order, String queryToken, boolean replayed) {
        return OrderCheckoutResponse.builder()
                .orderNo(order.getOrderNo())
                .totalAmount(order.getTotalAmount())
                .status(order.getStatus().name())
                .expireTime(order.getPaymentExpiresAtMs())
                .replayed(replayed)
                .queryToken(queryToken)
                .build();
    }

    /** 构建 Outbox 事件（聚合 ORDER / 事件 ORDER_CREATED / PENDING）。 */
    private OutboxEvent buildOutboxEvent(Order order, List<OrderItem> items) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventType", EVENT_TYPE_ORDER_CREATED);
        payload.put("orderNo", order.getOrderNo());
        payload.put("tenantId", order.getTenantId());
        payload.put("orderSource", order.getOrderSource().name());
        payload.put("totalAmount", order.getTotalAmount());
        payload.put("status", order.getStatus().name());

        List<Map<String, Object>> itemPayloads = new ArrayList<>(items.size());
        for (OrderItem item : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("skuId", item.getSkuId());
            m.put("quantity", item.getQuantity());
            m.put("unitPrice", item.getUnitPrice());
            m.put("subtotal", item.getSubtotal());
            itemPayloads.add(m);
        }
        payload.put("items", itemPayloads);
        payload.put("createdAt", order.getCreatedAt().toString());

        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            log.error("[order] serialize outbox payload failed");
            throw new BusinessException(ResultCode.SYSTEM_ERROR, "订单事件序列化失败");
        }

        return OutboxEvent.builder()
                .tenantId(order.getTenantId())
                .aggregateType(AGGREGATE_TYPE_ORDER)
                .aggregateId(order.getOrderNo())
                .eventType(EVENT_TYPE_ORDER_CREATED)
                .payload(payloadJson)
                .status(OUTBOX_STATUS_PENDING)
                .retryCount(0)
                .createdAt(order.getCreatedAt())
                .build();
    }

    /**
     * 生成业务订单号：ORD + yyyyMMddHHmmssSSS + 4 位进程内自增序号。
     * 进程内由 AtomicLong 保证并发唯一；跨实例极端碰撞由 order_no 唯一索引兜底。
     */
    private String generateOrderNo() {
        long seq = ORDER_SEQ.incrementAndGet() % 10_000L;
        return "ORD" + ORDER_NO_TS.format(LocalDateTime.now()) + String.format("%04d", seq);
    }
}
