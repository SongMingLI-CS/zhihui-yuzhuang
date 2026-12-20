package com.yuzhuang.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yuzhuang.order.entity.Order;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

/**
 * 主订单 Mapper。
 */
@Mapper
public interface OrderMapper extends BaseMapper<Order> {

    /**
     * Reserve both unique keys inside the checkout transaction. The uncommitted
     * draft cannot escape. A conflict leaves PostgreSQL usable for a fresh
     * READ COMMITTED lookup of the winning intent, including the last unit.
     */
    @Insert("""
            INSERT INTO t_order
                (tenant_id, order_no, idempotency_key, order_source, total_amount, status,
                 fulfillment_status, recipient_name, recipient_phone, detailed_address, remark,
                 query_token_hash)
            VALUES (#{tenantId}, #{orderNo}, #{idempotencyKey}, #{orderSource}, 0, 'PENDING_PAY',
                    'PENDING', #{recipientName}, #{recipientPhone}, #{detailedAddress}, #{remark},
                    #{queryTokenHash})
            ON CONFLICT DO NOTHING
            """)
    int reserveCheckout(Order order);
}
