package com.yuzhuang.gov.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yuzhuang.gov.dto.GovSummaryResponse;
import com.yuzhuang.gov.entity.GovScope;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

/**
 * 政府/平台授权范围 Mapper。
 */
@Mapper
public interface GovScopeMapper extends BaseMapper<GovScope> {
    /**
     * 一次读取本批租户。先按订单还原明细件数与小计，再按租户汇总。
     * 无订单租户仍返回一行。明细不能增加主单数量或重复计算主单金额。
     */
    @Select("""
            <script>
            SELECT tenant_id, tenant_name, region,
                   COUNT(order_no) AS total_orders,
                   SUM(CASE WHEN status = 'CANCELLED' THEN 1 ELSE 0 END) AS cancelled_count,
                   SUM(CASE WHEN status != 'CANCELLED' THEN total_amount ELSE 0 END) AS total_sales,
                   SUM(CASE WHEN status != 'CANCELLED' THEN units ELSE 0 END) AS total_units,
                   SUM(CASE WHEN created_at >= #{start} THEN 1 ELSE 0 END) AS today_orders,
                   SUM(CASE WHEN created_at >= #{start} AND status != 'CANCELLED'
                            THEN total_amount ELSE 0 END) AS today_sales,
                   SUM(CASE WHEN created_at >= #{start} AND status != 'CANCELLED'
                            THEN units ELSE 0 END) AS today_units,
                   SUM(CASE WHEN status = 'STOCK_CONFIRMED' AND paid_at IS NULL
                            THEN 1 ELSE 0 END) AS pending_pay_orders,
                   SUM(CASE WHEN status = 'PROCESSING' AND fulfillment_status = 'READY'
                             AND paid_at IS NOT NULL AND LENGTH(TRIM(pay_channel)) > 0
                             AND LENGTH(TRIM(pay_trade_no)) > 0 THEN 1 ELSE 0 END) AS ready_ship_orders,
                   SUM(CASE WHEN status != 'CANCELLED' AND (units IS NULL OR broken > 0
                             OR line_amount != total_amount) THEN 1 ELSE 0 END) AS inconsistent_orders
            FROM (
                SELECT t.id AS tenant_key, t.tenant_id, t.name AS tenant_name, t.region,
                       o.order_no, o.status, o.fulfillment_status, o.created_at, o.total_amount,
                       o.paid_at, o.pay_channel, o.pay_trade_no,
                       SUM(i.quantity) AS units, SUM(i.subtotal) AS line_amount,
                       SUM(CASE WHEN i.quantity &lt;= 0 OR i.unit_price &lt; 0
                                 OR i.subtotal != i.quantity * i.unit_price THEN 1 ELSE 0 END) AS broken
                FROM t_tenant t
                LEFT JOIN t_order o ON o.tenant_id = t.tenant_id AND o.created_at &lt; #{until}
                LEFT JOIN t_order_item i ON i.order_no = o.order_no
                WHERE t.status = 'ACTIVE' AND t.tenant_type != 'PLATFORM' AND t.tenant_id != 'global'
                  AND t.tenant_id IN
                  <foreach collection="ids" item="id" open="(" close=")" separator=",">#{id}</foreach>
                GROUP BY t.id, t.tenant_id, t.name, t.region, o.order_no, o.status, o.fulfillment_status,
                         o.created_at, o.total_amount, o.paid_at, o.pay_channel, o.pay_trade_no
            ) orders_by_tenant
            GROUP BY tenant_key, tenant_id, tenant_name, region
            ORDER BY tenant_key
            </script>
            """)
    List<GovSummaryResponse.TenantBreakdown> reportRows(@Param("ids") Set<String> ids,
                                                        @Param("start") LocalDateTime start,
                                                        @Param("until") LocalDateTime until);
}
