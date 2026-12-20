package com.yuzhuang.gov.service;

import com.yuzhuang.audit.service.AuditService;
import com.yuzhuang.auth.context.AuthPrincipal;
import com.yuzhuang.auth.enums.UserRole;
import com.yuzhuang.common.enums.ResultCode;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.gov.dto.GovSummaryResponse;
import com.yuzhuang.gov.mapper.GovScopeMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 治理报告只接受完整的授权范围快照。审计在只读事务结束后单独写入。 */
@Service
public class GovSummaryService {
    private static final int BATCH_SIZE = 256;
    private static final String METRIC_VERSION = "2026.12-v3";

    private final GovScopeService scopes;
    private final GovScopeMapper mapper;
    private final TransactionTemplate snapshot;
    private final AuditService audit;
    private final Clock clock;

    @Autowired
    public GovSummaryService(GovScopeService scopes, GovScopeMapper mapper,
                             PlatformTransactionManager transactions, AuditService audit) {
        this(scopes, mapper, transactions, audit, Clock.systemDefaultZone());
    }

    public GovSummaryService(GovScopeService scopes, GovScopeMapper mapper, PlatformTransactionManager transactions,
                             AuditService audit, Clock clock) {
        this.scopes = scopes;
        this.mapper = mapper;
        this.snapshot = new TransactionTemplate(transactions);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshot.setReadOnly(true);
        this.audit = audit;
        this.clock = clock;
    }

    public GovSummaryResponse summary(AuthPrincipal principal) {
        if (principal == null || principal.getUserId() == null) {
            throw new BusinessException(ResultCode.UNAUTHORIZED);
        }
        if (!UserRole.PLATFORM_ADMIN.name().equals(principal.getRole())
                && !UserRole.GOVERNMENT.name().equals(principal.getRole())) {
            throw new BusinessException(ResultCode.FORBIDDEN);
        }
        GovSummaryResponse report;
        try {
            report = snapshot.execute(status -> aggregate(principal));
            if (report == null) throw new IllegalStateException("Missing report");
        } catch (RuntimeException failure) {
            audit.record("GOV_SUMMARY_VIEW", "SCOPE", null, "授权范围汇总或对账未完成", false);
            throw new BusinessException(ResultCode.DEPENDENT_SERVICE_ERROR, "租户数据不完整或暂不可用，汇总已中止");
        }
        audit.record("GOV_SUMMARY_VIEW", "SCOPE", String.valueOf(report.getScope().getIncludedCount()),
                report.getScope().getDescription(), true);
        return report;
    }

    private GovSummaryResponse aggregate(AuthPrincipal principal) {
        GovScopeService.ScopeResolution scope = scopes.resolve(principal);
        long asOf = clock.millis();
        var until = LocalDateTime.ofInstant(Instant.ofEpochMilli(asOf), clock.getZone());
        var day = until.toLocalDate();
        List<String> ids = scope.tenantIds().stream().sorted().toList();
        List<GovSummaryResponse.TenantBreakdown> rows = new ArrayList<>(ids.size());
        for (int i = 0; i < ids.size(); i += BATCH_SIZE) {
            Set<String> batch = new HashSet<>(ids.subList(i, Math.min(i + BATCH_SIZE, ids.size())));
            var result = mapper.reportRows(batch, day.atStartOfDay(), until);
            Set<String> remaining = new HashSet<>(batch);
            for (var row : result) {
                if (!remaining.remove(row.getTenantId()) || row.getInconsistentOrders() != 0
                        || row.getTotalSales() == null || row.getTodaySales() == null) {
                    throw new IllegalStateException("Inconsistent report row");
                }
                rows.add(row);
            }
            if (!remaining.isEmpty()) throw new IllegalStateException("Missing report row");
        }
        rows.sort(Comparator.comparing(GovSummaryResponse.TenantBreakdown::getTenantId));
        var totals = GovSummaryResponse.Totals.builder().totalSales(BigDecimal.ZERO).todaySales(BigDecimal.ZERO).build();
        for (var row : rows) {
            totals.setTotalOrders(Math.addExact(totals.getTotalOrders(), row.getTotalOrders()));
            totals.setTotalSales(totals.getTotalSales().add(row.getTotalSales()));
            totals.setTotalUnits(Math.addExact(totals.getTotalUnits(), row.getTotalUnits()));
            totals.setTodayOrders(Math.addExact(totals.getTodayOrders(), row.getTodayOrders()));
            totals.setTodaySales(totals.getTodaySales().add(row.getTodaySales()));
            totals.setTodayUnits(Math.addExact(totals.getTodayUnits(), row.getTodayUnits()));
            totals.setCancelledCount(Math.addExact(totals.getCancelledCount(), row.getCancelledCount()));
            totals.setPendingPayOrders(Math.addExact(totals.getPendingPayOrders(), row.getPendingPayOrders()));
            totals.setReadyShipOrders(Math.addExact(totals.getReadyShipOrders(), row.getReadyShipOrders()));
        }
        return GovSummaryResponse.builder()
                .snapshotAt(asOf)
                .businessDate(day.toString())
                .timeZone(clock.getZone().getId())
                .scope(GovSummaryResponse.ScopeMeta.builder()
                        .all(scope.all()).tenantCount(rows.size())
                        .authorizedCount(ids.size()).includedCount(rows.size()).missingCount(0).partial(false)
                        .description(scope.description() + "（已汇总 " + rows.size() + " 个租户）")
                        .build())
                .metrics(GovSummaryResponse.MetricDefinition.builder()
                        .salesAmount("非取消订单金额合计，含待支付和模拟记账，未接入实际收款")
                        .orderCount("按创建时间统计所有订单，含已取消，每笔只计一次")
                        .cancelledOrders("取消及超时关闭计入订单量，排除其金额与件数")
                        .units("非取消订单明细中的商品数量合计")
                        .timeRange("累计统计快照时刻以前的订单，今日从业务日零点起算，不含快照时刻")
                        .version(METRIC_VERSION)
                        .build())
                .totals(totals)
                .breakdown(List.copyOf(rows))
                .build();
    }
}
