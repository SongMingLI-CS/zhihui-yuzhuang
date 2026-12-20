import { describe, expect, it } from 'vitest';
import { readGovernance } from './governance';

function report() {
  const totals = { totalOrders: 2, totalSales: 0.30, totalUnits: 3, todayOrders: 1, todaySales: 0.10,
    todayUnits: 1, cancelledCount: 0, pendingPayOrders: 1, readyShipOrders: 1 };
  return {
    snapshotAt: Date.parse('2026-12-15T04:00:00Z'), businessDate: '2026-12-15', timeZone: 'Asia/Shanghai',
    scope: { tenantCount: 2, authorizedCount: 2, includedCount: 2, missingCount: 0,
      partial: false, all: false, description: '已授权两个租户' },
    metrics: { version: '2026.12-v3', units: '件数', timeRange: '时间', salesAmount: '金额',
      orderCount: '订单', cancelledOrders: '取消' },
    totals,
    breakdown: [
      { ...totals, tenantId: 'a', tenantName: '甲', region: '同名镇', totalOrders: 1, totalSales: 0.1,
        totalUnits: 1, pendingPayOrders: 0 },
      { ...totals, tenantId: 'b', tenantName: '乙', region: '同名镇', totalOrders: 1, totalSales: 0.2,
        totalUnits: 2, todayOrders: 0, todaySales: 0, todayUnits: 0, readyShipOrders: 0 },
    ],
  };
}

describe('治理报告展示前核对', () => {
  it('同名地点按租户编号区分，用分核对 0.10 + 0.20', () => {
    expect(readGovernance(report())?.totals.totalSales).toBe(0.30);
  });
  it('缺租户、重复租户或显式标记不完整均不能展示', () => {
    const data = report();
    for (const delta of [{ partial: true }, { missingCount: 1 }, { authorizedCount: 3 }, { includedCount: 1 }]) {
      expect(readGovernance({ ...data, scope: { ...data.scope, ...delta } })).toBeUndefined();
    }
    data.breakdown[1].tenantId = 'a';
    expect(readGovernance(data)).toBeUndefined();
    data.breakdown.pop();
    expect(readGovernance(data)).toBeUndefined();
  });
  it('拒绝合计不平、负数、分以下精度、缺字段和失效时钟', () => {
    const data = report();
    for (const delta of [{ totalSales: 0.301 }, { todaySales: NaN }, { totalOrders: -1 }, { totalUnits: 2 },
      { todayUnits: undefined }, { readyShipOrders: 0 }, { totalOrders: Number.MAX_SAFE_INTEGER + 1 }]) {
      expect(readGovernance({ ...data, totals: { ...data.totals, ...delta } })).toBeUndefined();
    }
    for (const delta of [{ timeZone: '无效' }, { businessDate: '2026-12-16' }, { snapshotAt: null },
      { breakdown: [null, null] }, { metrics: {} }, { scope: {} }]) {
      expect(readGovernance({ ...data, ...delta })).toBeUndefined();
    }
    expect(readGovernance(null)).toBeUndefined();
  });
  it('旧版仍可看原指标，缺失件数保持未知', () => {
    const legacy = {
      snapshotAt: Date.now(), scope: { all: false, tenantCount: 1, description: '甲' },
      metrics: { salesAmount: '金额', orderCount: '订单', cancelledOrders: '取消', version: '2026.09-v1' },
      totals: { totalOrders: 3, totalSales: 0, todayOrders: 0, todaySales: 0, pendingPayOrders: 0, readyShipOrders: 0 },
      breakdown: [{ tenantId: 'a', tenantName: '甲', totalOrders: 3, totalSales: 0, todayOrders: 0 }],
    };
    const data = readGovernance(legacy);
    expect(data?.totals.totalOrders).toBe(3);
    expect(data?.totals.totalUnits).toBeUndefined();
    expect(readGovernance({ ...legacy, scope: { ...legacy.scope, partial: true } })).toBeUndefined();
  });
});
