'use client';

import { useState } from 'react';
import { useQuery } from '@tanstack/react-query';
import { Landmark, Loader2, ShieldCheck } from 'lucide-react';
import { getCurrentUser } from '@/lib/auth';
import { formatCNY, formatInt } from '@/lib/format';
import { readGovernance, type GovernanceReport } from '@/lib/governance';
import { fetchGovSummary } from '@/lib/http';

const PAGE_SIZE = 20;

export default function GovDashboardPage() {
  const actor = getCurrentUser();
  const query = useQuery({
    queryKey: ['gov-summary', actor?.userId, actor?.tenantId, actor?.role],
    queryFn: async () => {
      const data = readGovernance(await fetchGovSummary());
      if (!data) throw new Error('治理汇总核对未通过');
      return data;
    },
    gcTime: 0,
    refetchOnMount: 'always',
    refetchInterval: 60_000,
    retry: false,
  });
  const data = query.isError ? undefined : query.data;

  return (
    <div className="min-w-0 space-y-4">
      <header className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h2 className="flex items-center gap-2 text-lg font-bold text-slate-900">
            <Landmark size={20} className="text-brand-600" />
            区域产业治理（只读）
          </h2>
          <p className="mt-1 text-xs leading-5 text-slate-600">
            合计覆盖全部已授权业务租户，翻页只切换下方明细。订单金额包含待支付订单和模拟记账。
          </p>
        </div>
        {data && (
          <div className="rounded-xl border border-slate-200 bg-white px-3 py-2 text-xs leading-5 text-slate-600">
            <p className="flex flex-wrap items-center gap-1">
              <ShieldCheck size={12} className="text-brand-600" />
              数据更新时间　{new Date(data.snapshotAt).toLocaleString('zh-CN', {
                hour12: false, timeZone: data.timeZone,
              })}（{data.timeZone ?? '浏览器时区'}）
            </p>
            <p>{data.scope.description}</p>
            <p>统计口径 {data.metrics.version}　{data.businessDate ? '业务日 ' + data.businessDate : '旧版未提供业务日和件数'}</p>
          </div>
        )}
      </header>

      {query.isLoading ? (
        <div role="status" className="flex items-center justify-center gap-2 py-16 text-slate-600">
          <Loader2 size={18} className="animate-spin" />
          <span className="text-sm">正在核对授权范围和经营数据…</span>
        </div>
      ) : query.isError ? (
        <div role="alert" className="rounded-2xl border border-red-100 bg-red-50 p-6 text-center text-sm text-red-800">
          <p>未能获取完整的授权汇总，已隐藏上次数据。</p>
          <button type="button" className="mt-3 rounded-lg border border-red-300 bg-white px-4 py-2"
            disabled={query.isFetching} onClick={() => void query.refetch()}>
            重新获取
          </button>
        </div>
      ) : data ? (
        <>
          <div className="grid grid-cols-2 gap-2 md:gap-3 lg:grid-cols-4">
            <Metric label="累计订单量" value={formatInt(data.totals.totalOrders)} />
            <Metric label="累计非取消订单金额" value={formatCNY(data.totals.totalSales)} />
            <Metric label="今日订单量" value={formatInt(data.totals.todayOrders)} />
            <Metric label="今日非取消订单金额" value={formatCNY(data.totals.todaySales)} />
            {data.totals.totalUnits !== undefined && (
              <Metric label="累计非取消件数" value={formatInt(data.totals.totalUnits)} />
            )}
            {data.totals.todayUnits !== undefined && (
              <Metric label="今日非取消件数" value={formatInt(data.totals.todayUnits)} />
            )}
            {data.totals.cancelledCount !== undefined && (
              <Metric label="累计取消订单" value={formatInt(data.totals.cancelledCount)} />
            )}
            <Metric label="待支付锁定" value={formatInt(data.totals.pendingPayOrders)} />
            <Metric label="待出库订单" value={formatInt(data.totals.readyShipOrders)} />
            <Metric label="授权租户数" value={String(data.scope.tenantCount)} />
            <Metric label="范围类型" value={data.scope.all ? '全域授权' : '指定范围'} />
          </div>

          <TenantTable key={[actor?.userId, actor?.tenantId, actor?.role].join('/')} data={data} />
          <div className="rounded-2xl border border-dashed border-slate-300 bg-white px-4 py-3 text-xs leading-6 text-slate-600">
            <p className="font-semibold text-slate-800">统计口径</p>
            {data.metrics.timeRange && <p>{data.metrics.timeRange}</p>}
            <p>{data.metrics.salesAmount}</p>
            <p>{data.metrics.orderCount}</p>
            {data.metrics.units && <p>{data.metrics.units}</p>}
            <p>{data.metrics.cancelledOrders}</p>
          </div>
        </>
      ) : null}
    </div>
  );
}

function TenantTable({ data }: { data: GovernanceReport }) {
  const [requested, setRequested] = useState(1);
  const count = data.breakdown.length;
  const pages = Math.ceil(count / PAGE_SIZE);
  const page = Math.min(pages, requested);
  const start = (page - 1) * PAGE_SIZE;
  const rows = data.breakdown.slice(start, start + PAGE_SIZE);
  const hasUnits = data.totals.totalUnits !== undefined;
  if (count === 0) {
    return (
      <p className="rounded-2xl bg-white px-4 py-10 text-center text-sm text-slate-600">
        当前授权范围内暂无可汇总租户，请联系平台管理员核对。
      </p>
    );
  }
  return (
    <section className="min-w-0 overflow-hidden rounded-2xl border border-slate-200 bg-white">
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-slate-100 px-4 py-3 text-xs font-semibold text-slate-700">
        <h3>租户明细（共 {count} 个）</h3>
        <span aria-live="polite">本页第 {start + 1} 至 {start + rows.length} 个租户</span>
      </div>
      <ul className="divide-y divide-slate-100 md:hidden" aria-label="按租户查看分项">
        {rows.map(row => (
          <li key={row.tenantId} className="space-y-2 px-4 py-3 text-xs text-slate-700">
            <p className="break-all text-sm font-medium text-slate-900">{row.tenantName}</p>
            <p className="break-all text-slate-600">{row.tenantId} · {row.region || '未填写属地'}</p>
            <dl className="grid grid-cols-2 gap-2 tabular-nums">
              <div><dt>累计订单</dt><dd>{formatInt(row.totalOrders)}</dd></div>
              <div><dt>今日订单</dt><dd>{formatInt(row.todayOrders)}</dd></div>
              <div><dt>非取消订单金额</dt><dd className="break-all">{formatCNY(row.totalSales)}</dd></div>
              {hasUnits && <div><dt>非取消件数</dt><dd>{row.totalUnits?.toLocaleString('zh-CN')}</dd></div>}
            </dl>
          </li>
        ))}
      </ul>
      <div className="hidden overflow-x-auto md:block" tabIndex={0} role="region" aria-label="按租户查看分项">
        <table className="w-full min-w-[670px] text-left text-sm">
          <thead className="bg-slate-50 text-xs text-slate-600">
            <tr>
              <th className="px-4 py-3" scope="col">租户及编号</th>
              <th className="px-3 py-3" scope="col">属地</th>
              <th className="px-3 py-3" scope="col">累计订单</th>
              <th className="px-3 py-3" scope="col">非取消订单金额</th>
              {hasUnits && <th className="px-3 py-3" scope="col">非取消件数</th>}
              <th className="px-3 py-3" scope="col">今日订单</th>
            </tr>
          </thead>
          <tbody>
            {rows.map(row => (
              <tr key={row.tenantId} className="border-t border-slate-100 tabular-nums text-slate-700">
                <th className="max-w-[18rem] break-all px-4 py-3 font-medium" scope="row">
                  {row.tenantName}<span className="block text-xs font-normal text-slate-600">{row.tenantId}</span>
                </th>
                <td className="max-w-[12rem] break-all px-3 py-3">{row.region || '—'}</td>
                <td className="px-3 py-3">{formatInt(row.totalOrders)}</td>
                <td className="px-3 py-3">{formatCNY(row.totalSales)}</td>
                {hasUnits && <td className="px-3 py-3">{row.totalUnits?.toLocaleString('zh-CN')}</td>}
                <td className="px-3 py-3">{formatInt(row.todayOrders)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {pages > 1 && (
        <nav aria-label="租户翻页" className="flex flex-wrap items-center justify-end gap-3 border-t border-slate-200 p-3 text-xs">
          <button type="button" className="rounded-md border px-3 py-2 disabled:text-slate-400"
            disabled={page === 1} onClick={() => setRequested(page - 1)}>上一页</button>
          <span>第 {page} / {pages} 页</span>
          <button type="button" className="rounded-md border px-3 py-2 disabled:text-slate-400"
            disabled={page === pages} onClick={() => setRequested(page + 1)}>下一页</button>
        </nav>
      )}
    </section>
  );
}

function Metric({ label, value }: { label: string; value: string }) {
  return (
    <div className="min-w-0 rounded-2xl border border-slate-200 bg-white px-3 py-3 sm:px-4">
      <p className="text-xs text-slate-600">{label}</p>
      <p className="mt-1 break-all text-base font-bold tabular-nums text-slate-900 sm:text-xl">{value}</p>
    </div>
  );
}
