package com.yuzhuang.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yuzhuang.common.enums.ResultCode;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.inventory.service.InventoryService;
import com.yuzhuang.order.dto.PaymentSandboxPayRequest;
import com.yuzhuang.order.dto.PaymentSandboxResponse;
import com.yuzhuang.order.dto.OrderSummaryResponse;
import com.yuzhuang.order.entity.Order;
import com.yuzhuang.order.entity.OrderItem;
import com.yuzhuang.order.enums.OrderStatus;
import com.yuzhuang.order.enums.FulfillmentStatus;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import com.yuzhuang.order.mapper.OrderItemMapper;
import com.yuzhuang.order.mapper.OrderMapper;
import com.yuzhuang.order.service.OrderPaymentClosureService;
import com.yuzhuang.outbox.entity.OutboxEvent;
import com.yuzhuang.outbox.enums.OutboxStatus;
import com.yuzhuang.outbox.mapper.OutboxEventMapper;
import com.yuzhuang.order.support.PaymentWindow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 订单支付/超时关单领域服务实现。
 *
 * <p>核心一致性策略：
 * <ul>
 *   <li>关单使用「条件状态门」{@code UPDATE ... WHERE status='STOCK_CONFIRMED' AND paid_at IS NULL}，
 *       并发/多实例下<b>恰好一个</b>线程影响 1 行并负责回补库存，其余返回 0 直接跳过 → 回补幂等；</li>
 *   <li>支付同理（WHERE 限制 STOCK_CONFIRMED + 未支付），并接受渠道 tradeNo 幂等重放；
 *       重复且流水号不一致视为异常支付 409 拒绝；</li>
 *   <li>库存回补与状态流转、Outbox 事件同处一个事务（{@link Transactional}）。</li>
 * </ul>
 */
@Slf4j
@Service
public class OrderPaymentClosureServiceImpl implements OrderPaymentClosureService {

    private static final String AGGREGATE_TYPE_ORDER = "ORDER";
    private static final String EVENT_ORDER_PAID = "ORDER_PAID";
    private static final String EVENT_ORDER_CANCELLED = "ORDER_CANCELLED";
    private static final String CLOSE_REASON_PAY_TIMEOUT = "PAY_TIMEOUT";
    private static final String CLOSE_REASON_MANUAL_CANCEL = "MANUAL_CANCEL";

    private final OrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final OutboxEventMapper outboxEventMapper;
    private final InventoryService inventoryService;
    private final ObjectMapper objectMapper;

    private final PaymentWindow paymentWindow;
    private final TransactionTemplate independent;
    private static final int MAX_FAILURES = 3;

    public OrderPaymentClosureServiceImpl(OrderMapper orderMapper,
                                          OrderItemMapper orderItemMapper,
                                          OutboxEventMapper outboxEventMapper,
                                          InventoryService inventoryService,
                                          ObjectMapper objectMapper,
                                          PaymentWindow paymentWindow,
                                          PlatformTransactionManager transactions) {
        this.orderMapper = orderMapper;
        this.orderItemMapper = orderItemMapper;
        this.outboxEventMapper = outboxEventMapper;
        this.inventoryService = inventoryService;
        this.objectMapper = objectMapper;
        this.paymentWindow = paymentWindow;
        this.independent = new TransactionTemplate(transactions);
        this.independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public PaymentSandboxResponse sandboxPay(String tenantId, String orderNo, PaymentSandboxPayRequest request) {
        if (!paymentWindow.sandboxAllowed()) {
            throw new BusinessException(ResultCode.FORBIDDEN, "当前环境未启用模拟记账");
        }
        if (request == null || !"SANDBOX".equals(request.getChannel())
                || request.getTradeNo() == null || request.getTradeNo().isBlank()
                || request.getTradeNo().length() > 64) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "模拟渠道或流水号不符合要求");
        }
        String channel = "SANDBOX";
        String tradeNo = request.getTradeNo().strip();

        // Check time after acquiring the row lock, including any wait behind cancellation.
        Order order = orderMapper.selectOne(new LambdaQueryWrapper<Order>()
                .eq(Order::getTenantId, tenantId)
                .eq(Order::getOrderNo, orderNo)
                .last("FOR UPDATE"));
        if (order == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "订单不存在");
        }
        // 已支付：同渠道同流水号幂等回放成功；不同流水号视为重复支付拒绝
        if (order.getPaidAt() != null) {
            if (order.hasPaymentRecord() && channel.equals(order.getPayChannel())
                    && tradeNo.equals(order.getPayTradeNo())) {
                log.info("[order-pay] idempotent replay");
                return toResponse(order);
            }
            throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "订单已支付，重复支付被拒绝");
        }
        if (order.getStatus() != OrderStatus.STOCK_CONFIRMED) {
            if (order.getStatus() == OrderStatus.CANCELLED) {
                throw new BusinessException(ResultCode.NOT_FOUND, "订单已关闭，无法支付");
            }
            throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "当前订单状态不允许支付");
        }

        if (order.getFulfillmentStatus() != FulfillmentStatus.PENDING
                || order.getPayChannel() != null || order.getPayTradeNo() != null) {
            throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "订单记账条件不完整，请核对");
        }
        // Another order might commit the same receipt concurrently. The unique index is authoritative.
        if (orderMapper.selectCount(new LambdaQueryWrapper<Order>()
                .eq(Order::getTenantId, tenantId)
                .eq(Order::getPayChannel, channel)
                .eq(Order::getPayTradeNo, tradeNo)) > 0) {
            throw receiptConflict();
        }
        long nowMs = paymentWindow.nowMs();
        if (order.getPaymentExpiresAtMs() == null || nowMs >= order.getPaymentExpiresAtMs()) {
            throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "订单已到期或期限未核准，无法记账");
        }
        int rows;
        try {
            rows = orderMapper.update(null, unpaid(tenantId, orderNo)
                    .gt(Order::getPaymentExpiresAtMs, nowMs)
                    .set(Order::getStatus, OrderStatus.PROCESSING)
                    .set(Order::getPayChannel, channel)
                    .set(Order::getPayTradeNo, tradeNo)
                    .set(Order::getPaidAt, paymentWindow.localTime(nowMs)));
        } catch (DuplicateKeyException conflict) {
            // PostgreSQL has aborted this transaction. Never query inside the failed transaction.
            throw receiptConflict();
        }
        if (rows != 1) {
            throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "订单状态已变更，支付失败请刷新重试");
        }
        Order paid = findOrder(tenantId, orderNo);
        writeEvent(paid, EVENT_ORDER_PAID);
        log.info("[order-pay] sandbox payment recorded");
        return toResponse(paid);
    }

    private BusinessException receiptConflict() {
        return new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "该模拟记账流水已使用");
    }

    private LambdaUpdateWrapper<Order> unpaid(String tenantId, String orderNo) {
        return new LambdaUpdateWrapper<Order>()
                .eq(Order::getTenantId, tenantId)
                .eq(Order::getOrderNo, orderNo)
                .eq(Order::getStatus, OrderStatus.STOCK_CONFIRMED)
                .eq(Order::getFulfillmentStatus, FulfillmentStatus.PENDING)
                .isNull(Order::getPaidAt)
                .isNull(Order::getPayChannel)
                .isNull(Order::getPayTradeNo);
    }

    @Override
    public int closeExpiredOrders(int limit) {
        if (limit <= 0) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "关单批次上限必须大于 0");
        }
        long scanAt = paymentWindow.nowMs();
        List<Order> expired = orderMapper.selectList(new LambdaQueryWrapper<Order>()
                .select(Order::getId, Order::getTenantId, Order::getOrderNo, Order::getPaymentExpiresAtMs,
                        Order::getCloseFailureCount)
                .eq(Order::getStatus, OrderStatus.STOCK_CONFIRMED)
                .eq(Order::getFulfillmentStatus, FulfillmentStatus.PENDING)
                .isNull(Order::getPaidAt)
                .isNull(Order::getPayChannel)
                .isNull(Order::getPayTradeNo)
                .le(Order::getPaymentExpiresAtMs, scanAt)
                .lt(Order::getCloseFailureCount, MAX_FAILURES)
                .le(Order::getCloseRetryAfterMs, scanAt)
                .orderByAsc(Order::getPaymentExpiresAtMs, Order::getId)
                .last("LIMIT " + limit));

        int closed = 0;
        for (Order order : expired) {
            try {
                if (Boolean.TRUE.equals(independent.execute(status -> closeOne(order, scanAt)))) {
                    closed++;
                }
            } catch (RuntimeException failed) {
                // The row transition, all line releases and the outbox insert have rolled back.
                // A competing successful payment or closure prevents a stale worker recording a failure.
                int next = order.getCloseFailureCount() + 1;
                try {
                    independent.executeWithoutResult(status -> {
                        long retryAt = paymentWindow.nowMs() + (next == 1 ? 60_000L : 300_000L);
                        int recorded = orderMapper.update(null, sameCandidate(order, scanAt)
                                .set(Order::getCloseFailureCount, next)
                                .set(Order::getCloseRetryAfterMs, retryAt));
                        if (recorded == 1) {
                            log.warn("[order-close] compensated transaction failed type={} attempt={} review={}",
                                    failed.getClass().getSimpleName(), next, next >= MAX_FAILURES);
                        }
                    });
                } catch (RuntimeException unavailable) {
                    log.error("[order-close] retry schedule unavailable type={}", unavailable.getClass().getSimpleName());
                }
            }
        }
        return closed;
    }

    private LambdaUpdateWrapper<Order> sameCandidate(Order order, long scanAt) {
        return unpaid(order.getTenantId(), order.getOrderNo())
                .eq(Order::getId, order.getId())
                .eq(Order::getPaymentExpiresAtMs, order.getPaymentExpiresAtMs())
                .eq(Order::getCloseFailureCount, order.getCloseFailureCount())
                .le(Order::getCloseRetryAfterMs, scanAt);
    }

    private boolean closeOne(Order order, long scanAt) {
        int rows = orderMapper.update(null, sameCandidate(order, scanAt)
                .le(Order::getPaymentExpiresAtMs, scanAt)
                .set(Order::getStatus, OrderStatus.CANCELLED)
                .set(Order::getCancelledAt, paymentWindow.localTime(paymentWindow.nowMs()))
                .set(Order::getCloseReason, CLOSE_REASON_PAY_TIMEOUT));
        if (rows == 0) {
            return false;
        }
        releaseStock(order.getTenantId(), order.getOrderNo());
        writeEvent(findOrder(order.getTenantId(), order.getOrderNo()), EVENT_ORDER_CANCELLED);
        return true;
    }

    private void writeEvent(Order order, String type) {
        if (outboxEventMapper.insert(buildEvent(order, type)) != 1) {
            throw new BusinessException(ResultCode.SYSTEM_ERROR, "订单事件未保存");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderSummaryResponse cancelOrder(String tenantId, String orderNo, String reason) {
        Order order = findOrder(tenantId, orderNo);
        if (order.getPaidAt() != null || order.getStatus() != OrderStatus.STOCK_CONFIRMED) {
            throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "订单已支付或已关闭，无法取消");
        }
        String trimmedReason = (reason == null || reason.isBlank()) ? null : reason.trim();
        int rows = orderMapper.update(null, unpaid(tenantId, orderNo)
                .set(Order::getStatus, OrderStatus.CANCELLED)
                .set(Order::getCancelledAt, paymentWindow.localTime(paymentWindow.nowMs()))
                .set(Order::getCloseReason, CLOSE_REASON_MANUAL_CANCEL)
                .set(Order::getCancelReason, trimmedReason));
        if (rows == 0) {
            // 并发下已被支付/关闭：条件状态门只允许一次生效
            throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "订单状态已变更，请刷新后重试");
        }
        releaseStock(tenantId, orderNo);
        Order cancelled = findOrder(tenantId, orderNo);
        writeEvent(cancelled, EVENT_ORDER_CANCELLED);
        log.info("[order-cancel] cancellation completed");
        return OrderSummaryResponse.builder()
                .paymentRecorded(cancelled.hasPaymentRecord())
                .orderNo(cancelled.getOrderNo())
                .orderSource(cancelled.getOrderSource().name())
                .totalAmount(cancelled.getTotalAmount())
                .status(cancelled.getStatus().name())
                .fulfillmentStatus(cancelled.getFulfillmentStatus() == null
                        ? null : cancelled.getFulfillmentStatus().name())
                .recipientName(cancelled.getRecipientName())
                .createdAt(cancelled.getCreatedAt())
                .carrier(cancelled.getCarrier())
                .trackingNo(cancelled.getTrackingNo())
                .shippedAt(cancelled.getShippedAt())
                .build();
    }

    /** 按明细行原子回补 SKU 库存（必须在关单同一事务内）。 */
    private void releaseStock(String tenantId, String orderNo) {
        List<OrderItem> items = orderItemMapper.selectList(new LambdaQueryWrapper<OrderItem>()
                .eq(OrderItem::getOrderNo, orderNo).orderByAsc(OrderItem::getId));
        if (items.isEmpty()) {
            throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "缺少订单明细，已中止关单");
        }
        for (OrderItem item : items) {
            if (item.getSkuId() == null || item.getQuantity() == null || item.getQuantity() < 1) {
                throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "订单明细无效，已中止关单");
            }
            inventoryService.restoreStock(tenantId, item.getSkuId(), item.getQuantity());
        }
    }

    private Order findOrder(String tenantId, String orderNo) {
        Order order = orderMapper.selectOne(new LambdaQueryWrapper<Order>()
                .eq(Order::getTenantId, tenantId)
                .eq(Order::getOrderNo, orderNo));
        if (order == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "订单不存在");
        }
        return order;
    }

    private PaymentSandboxResponse toResponse(Order order) {
        LocalDateTime paidAt = order.getPaidAt();
        return PaymentSandboxResponse.builder()
                .orderNo(order.getOrderNo())
                .status(order.getStatus().name())
                .channel(order.getPayChannel())
                .tradeNo(order.getPayTradeNo())
                .paidAt(paidAt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
                .build();
    }

    /** 构建 Outbox 事件（与状态流转同事务，PENDING 待可靠投递）。 */
    private OutboxEvent buildEvent(Order order, String eventType) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventType", eventType);
        payload.put("orderNo", order.getOrderNo());
        payload.put("tenantId", order.getTenantId());
        payload.put("orderSource", order.getOrderSource().name());
        payload.put("totalAmount", order.getTotalAmount());
        payload.put("status", order.getStatus().name());
        if (order.getPayChannel() != null) {
            payload.put("payChannel", order.getPayChannel());
            payload.put("payTradeNo", order.getPayTradeNo());
            payload.put("paidAt", String.valueOf(order.getPaidAt()));
        }
        if (order.getCloseReason() != null) {
            payload.put("closeReason", order.getCloseReason());
            payload.put("cancelledAt", String.valueOf(order.getCancelledAt()));
        }

        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ResultCode.SYSTEM_ERROR, "订单事件序列化失败");
        }
        return OutboxEvent.builder()
                .tenantId(order.getTenantId())
                .aggregateType(AGGREGATE_TYPE_ORDER)
                .aggregateId(order.getOrderNo())
                .eventType(eventType)
                .payload(payloadJson)
                .status(OutboxStatus.PENDING.name())
                .retryCount(0)
                .createdAt(LocalDateTime.now())
                .build();
    }
}
