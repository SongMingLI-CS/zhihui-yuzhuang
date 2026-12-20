package com.yuzhuang.order.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yuzhuang.common.context.TenantContext;
import com.yuzhuang.common.enums.ResultCode;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.order.dto.OrderSummaryResponse;
import com.yuzhuang.order.entity.Order;
import com.yuzhuang.order.enums.FulfillmentStatus;
import com.yuzhuang.order.enums.OrderStatus;
import com.yuzhuang.order.mapper.OrderMapper;
import com.yuzhuang.order.service.OrderFulfillmentService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 订单履约写服务实现。
 *
 * <p>只允许已入账的 PROCESSING 订单履约。
 * <pre>
 *   startPicking : PENDING -> PICKING
 *   ship         : READY -> SHIPPED
 *   markReady  : PICKING  -> READY     （拣货完成，进入待出库队列）
 *   recover    : ABNORMAL -> PICKING   （异常单恢复拣货）
 * </pre>
 * 全部采用条件 {@code UPDATE ... WHERE tenant_id=? AND order_no=? AND fulfillment_status=?}，
 * 影响行数为 0 说明单已被并发展开或处于非期望状态，统一抛 {@code B2003}，防止并发重复推进。
 * 租户隔离：订单不跨租户共享，定位失败一律 {@code A1004}。
 */
@Slf4j
@Service
public class OrderFulfillmentServiceImpl implements OrderFulfillmentService {

    private final OrderMapper orderMapper;

    public OrderFulfillmentServiceImpl(OrderMapper orderMapper) {
        this.orderMapper = orderMapper;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderSummaryResponse startPicking(String tenantId, String orderNo) {
        return transition(tenantId, orderNo, FulfillmentStatus.PENDING, FulfillmentStatus.PICKING,
                "开始拣货", null, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderSummaryResponse shipOrder(String tenantId, String orderNo) {
        return shipOrder(tenantId, orderNo, null, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderSummaryResponse shipOrder(String tenantId, String orderNo, String carrier, String trackingNo) {
        return transition(tenantId, orderNo, FulfillmentStatus.READY, FulfillmentStatus.SHIPPED,
                "出库", carrier, trackingNo);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderSummaryResponse markReady(String tenantId, String orderNo) {
        return transition(tenantId, orderNo, FulfillmentStatus.PICKING, FulfillmentStatus.READY,
                "标记待出库", null, null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderSummaryResponse recoverFromAbnormal(String tenantId, String orderNo) {
        return transition(tenantId, orderNo, FulfillmentStatus.ABNORMAL, FulfillmentStatus.PICKING,
                "恢复拣货", null, null);
    }

    /** 通用推进：仅允许 {@code from → to}，条件更新影响行数为 0 时判定并发/状态不符。 */
    private OrderSummaryResponse transition(String tenantId, String orderNo,
                                            FulfillmentStatus from, FulfillmentStatus to,
                                            String action, String carrier, String trackingNo) {
        String tenant = TenantContext.normalizeTenantId(tenantId);
        String no = (orderNo == null || orderNo.isBlank()) ? null : orderNo.trim();
        if (no == null) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "订单号不能为空");
        }
        Order order = orderMapper.selectOne(new LambdaQueryWrapper<Order>()
                .eq(Order::getTenantId, tenant)
                .eq(Order::getOrderNo, no));
        if (order == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "订单不存在");
        }
        if (!order.hasPaymentRecord()) {
            throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "当前订单无有效入账记录，不能履约");
        }
        var update = new LambdaUpdateWrapper<Order>()
                .eq(Order::getTenantId, tenant)
                .eq(Order::getOrderNo, no)
                .eq(Order::getStatus, OrderStatus.PROCESSING)
                .eq(Order::getPaidAt, order.getPaidAt())
                .eq(Order::getPayChannel, order.getPayChannel())
                .eq(Order::getPayTradeNo, order.getPayTradeNo())
                .eq(Order::getFulfillmentStatus, from)
                .set(Order::getFulfillmentStatus, to);
        if (to == FulfillmentStatus.SHIPPED) {
            order.setShippedAt(LocalDateTime.now());
            order.setCarrier(normalize(carrier));
            order.setTrackingNo(normalize(trackingNo));
            update.set(Order::getShippedAt, order.getShippedAt())
                    .set(Order::getCarrier, order.getCarrier())
                    .set(Order::getTrackingNo, order.getTrackingNo());
        }
        if (orderMapper.update(null, update) != 1) {
            throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, action + "失败，订单已变更，请刷新");
        }
        order.setFulfillmentStatus(to);
        log.info("[order] {} success", action);
        return toSummary(order);
    }

    private String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
    private OrderSummaryResponse toSummary(Order order) {
        return OrderSummaryResponse.builder()
                .paymentRecorded(order.hasPaymentRecord())
                .orderNo(order.getOrderNo())
                .orderSource(order.getOrderSource().name())
                .totalAmount(order.getTotalAmount())
                .status(order.getStatus().name())
                .fulfillmentStatus(order.getFulfillmentStatus().name())
                .recipientName(order.getRecipientName())
                .createdAt(order.getCreatedAt())
                .carrier(order.getCarrier())
                .trackingNo(order.getTrackingNo())
                .shippedAt(order.getShippedAt())
                .build();
    }
}
