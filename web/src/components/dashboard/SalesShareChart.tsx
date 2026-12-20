'use client';

import { useEffect, useMemo, useState } from 'react';
import ReactEChartsCore from 'echarts-for-react/lib/core';
import type { EChartsOption } from 'echarts';
import type { SalesShareItem } from '@/lib/demo';
import { formatCNY, formatInt, formatYuan } from '@/lib/format';
import echarts from '@/lib/charts';

export type ProductShare = SalesShareItem & { skuId: number; quantity: number };

/** 图表 B：榜内订单金额占比（ECharts 环形图 + 右侧明细） */
export function SalesShareChart({ data, height = 220 }: { data: ProductShare[]; height?: number }) {
  const [mounted, setMounted] = useState(false);
  useEffect(() => setMounted(true), []);

  const total = useMemo(() => data.reduce((s, d) => s + d.amount, 0), [data]);

  const option = useMemo<EChartsOption>(
    () => ({
      animationDuration: 700,
      tooltip: {
        trigger: 'item',
        renderMode: 'richText',
        backgroundColor: 'rgba(15,23,42,0.92)',
        borderWidth: 0,
        textStyle: { color: '#f8fafc', fontSize: 12 },
        formatter: (params: unknown) => {
          const p = params as { name: string; percent: number };
          return p.name + '\n' + Number(p.percent).toFixed(1) + '%';
        },
      },
      series: [
        {
          name: '榜内金额占比',
          type: 'pie',
          radius: ['56%', '78%'],
          center: ['50%', '52%'],
          avoidLabelOverlap: true,
          padAngle: 2,
          itemStyle: { borderRadius: 8, borderColor: '#fff', borderWidth: 2 },
          label: { show: false },
          emphasis: { label: { show: false }, scaleSize: 6 },
          data: data.map((d) => ({ name: d.name + ' #' + d.skuId, value: d.amount, itemStyle: { color: d.color } })),
        },
      ],
    }),
    [data],
  );

  if (!data.length) {
    return <p className="py-8 text-center text-sm text-slate-600">暂无可排名商品。</p>;
  }

  return (
    <div className="flex flex-col items-center gap-2 sm:flex-row sm:gap-4">
      <div className="relative w-full shrink-0 sm:w-[46%]">
        {total <= 0 ? (
          <p className="py-8 text-center text-sm text-slate-600">榜内金额为零，暂无占比。</p>
        ) : mounted ? (
          <ReactEChartsCore echarts={echarts} option={option} notMerge lazyUpdate style={{ height }} />
        ) : (
          <div style={{ height }} className="animate-pulse rounded-xl bg-slate-100" />
        )}
        {total > 0 && <div className="pointer-events-none absolute inset-0 flex flex-col items-center justify-center pb-2 text-center">
          <span className="text-[10px] text-slate-400">榜内订单金额</span>
          <span className="num text-sm font-bold text-slate-800">{formatYuan(total)}</span>
        </div>}
      </div>
      <ul className="w-full min-w-0 flex-1 space-y-3">
        {data.map((d) => (
          <li key={d.skuId}>
            <div className="flex items-center justify-between gap-2 text-xs">
              <span className="flex min-w-0 items-center gap-1.5 text-slate-600">
                <span className="h-2.5 w-2.5 shrink-0 rounded-full" style={{ background: d.color }} />
                <span className="truncate" title={d.name}>{d.name}</span>
                <span className="shrink-0 text-[11px]">#{d.skuId}</span>
              </span>
              <span className="num font-semibold text-slate-800">{total > 0 ? d.value + '%' : '—'}</span>
            </div>
            <div className="mt-1.5 h-1.5 overflow-hidden rounded-full bg-slate-100">
              <div
                className="h-full rounded-full transition-all"
                style={{ width: d.value + '%', background: d.color }}
              />
            </div>
            <p className="num mt-1 text-right text-[11px] text-slate-600">
              {formatInt(d.quantity)} 件 · {formatCNY(d.amount)}
            </p>
          </li>
        ))}
      </ul>
    </div>
  );
}
