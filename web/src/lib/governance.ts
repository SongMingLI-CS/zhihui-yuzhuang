import type { GovSummary, GovTenantBreakdown, GovTotals } from './types';

type Units = { totalUnits?: number; todayUnits?: number; cancelledCount?: number };

export type GovernanceReport = Omit<GovSummary, 'breakdown'> & {
  businessDate?: string;
  timeZone?: string;
  scope: {
    authorizedCount?: number;
    includedCount?: number;
    missingCount?: number;
    partial?: boolean;
  };
  metrics: { units?: string; timeRange?: string };
  totals: GovTotals & Units;
  breakdown: Array<GovTenantBreakdown & Partial<GovTotals> & Units>;
};

function text(value: unknown): value is string {
  return typeof value === 'string' && value.trim().length > 0;
}

function validDate(report: GovernanceReport): boolean {
  if (!text(report.timeZone) || !text(report.businessDate)) return false;
  try {
    const parts = new Intl.DateTimeFormat('en-CA', {
      year: 'numeric', month: '2-digit', day: '2-digit', timeZone: report.timeZone,
    }).formatToParts(report.snapshotAt);
    return ['year', 'month', 'day'].map(key => parts.find(p => p.type === key)?.value).join('-')
      === report.businessDate;
  } catch {
    return false;
  }
}

const legacyFields = ['totalOrders', 'totalSales', 'todayOrders'] as const;
const totalsFields = [...legacyFields, 'todaySales', 'pendingPayOrders', 'readyShipOrders'] as const;
const reportFields = [...totalsFields, 'totalUnits', 'todayUnits', 'cancelledCount'] as const;

function counter(value: unknown, key: typeof reportFields[number]): number | undefined {
  if (typeof value !== 'number' || value < 0) return;
  const scale = key === 'totalSales' || key === 'todaySales' ? 100 : 1;
  const count = Math.round(value * scale);
  if (Number.isSafeInteger(count) && count / scale === value) return count;
}

/** 核对完整性后才允许展示。按分加总金额，旧版仅核对旧接口提供的分项。 */
export function readGovernance(input: unknown): GovernanceReport | undefined {
  const data = input as GovernanceReport;
  if (!data?.scope || !data.metrics || !data.totals || !Array.isArray(data.breakdown)
      || !Number.isSafeInteger(data.snapshotAt) || !Number.isFinite(new Date(data.snapshotAt).getTime())) return;
  const { scope, metrics, totals, breakdown } = data;
  const current = metrics.version === '2026.12-v3';
  if (!current && !['2026.09-v1', '2026.12-v2'].includes(metrics.version)) return;
  if (![scope.description, metrics.salesAmount, metrics.orderCount, metrics.cancelledOrders].every(text)
      || typeof scope.all !== 'boolean' || scope.tenantCount !== breakdown.length
      || (scope.partial !== undefined && scope.partial !== false)
      || (scope.missingCount !== undefined && scope.missingCount !== 0)) return;
  if (current && (scope.authorizedCount !== breakdown.length || scope.includedCount !== breakdown.length
      || scope.missingCount !== 0 || scope.partial !== false || !text(metrics.units)
      || !text(metrics.timeRange) || !validDate(data))) return;
  if (!current && (data.timeZone !== undefined || data.businessDate !== undefined
      || metrics.units !== undefined || metrics.timeRange !== undefined || totals.totalUnits !== undefined
      || totals.todayUnits !== undefined || totals.cancelledCount !== undefined)) return;
  const ids = new Set<string>();
  for (const row of breakdown) {
    if (!text(row?.tenantId) || row.tenantId === 'global' || ids.has(row.tenantId) || !text(row.tenantName)
        || (row.region != null && typeof row.region !== 'string')) return;
    ids.add(row.tenantId);
  }
  for (const key of current ? reportFields : totalsFields) {
    const target = counter(totals[key], key);
    if (target === undefined) return;
    if (!current && !legacyFields.some(field => field === key)) continue;
    let sum = 0;
    for (const row of breakdown) {
      const n = counter(row[key], key);
      if (n === undefined) return;
      sum += n;
    }
    if (target !== sum) return;
  }
  return data;
}
