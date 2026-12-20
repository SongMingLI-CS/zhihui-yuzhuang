'use client';

import { useCallback, useEffect, useState } from 'react';
import { Radio, RefreshCw, Wifi, WifiOff } from 'lucide-react';
import { EVENT_STREAM_URL, fetchRecentEvents, toApiError } from '@/lib/http';
import type { EventItem } from '@/lib/types';
import { eventWindow, EventReconciler, isEventItem, readEventSnapshot } from '@/lib/eventWindow';

/**
 * 真实业务事件流（阶段 D：替换客户端模拟流水）。
 *
 * <p>数据来源为后端 Outbox 真实事件（订单创建/支付/取消，与订单同事务落库），
 * 优先使用 SSE（`GET /api/v1/events/stream`，同源 Cookie 会话），
 * 断线时由 EventSource 自动重连，并同时以 `GET /api/v1/events/recent` 轮询兜底。
 *
 * <p>服务端按已验证主体推导可见租户范围（村委=本租户、政府=授权范围、平台=全域），
 * 前端不做任何数据范围判断。
 */
const STATUS_META: Record<string, { label: string; cls: string }> = {
  PENDING: { label: '待投递', cls: 'text-amber-800' },
  PUBLISHED: { label: '已投递', cls: 'text-emerald-800' },
  PROCESSED: { label: '已消费', cls: 'text-slate-600' },
  FAILED: { label: '投递失败', cls: 'text-red-800' },
};

const MAX_ROWS = 60;

export function LiveEventFeed() {
  const [events, setEvents] = useState<EventItem[]>([]);
  const [connected, setConnected] = useState(false);
  const [confirmed, setConfirmed] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [feed] = useState(() => new EventReconciler());
  const [checked, setChecked] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  // Always refresh the whole visible window. Older ids can commit late or change status.
  const poll = useCallback(async () => {
    const request = feed.start();
    try {
      const items = readEventSnapshot(await fetchRecentEvents(null, MAX_ROWS));
      const merged = feed.finish(request, items);
      if (!merged) return;
      setConfirmed(true);
      setEvents(merged);
      setChecked(new Date().toLocaleString('zh-CN', { hour12: false }));
      setError(null);
    } catch (err) {
      if (feed.finish(request, []) === null) return;
      setConfirmed(false);
      setEvents([]);
      setError(toApiError(err).message);
    }
  }, [feed]);

  useEffect(() => {
    let active = true;
    let openedOnce = false;
    let justReset = false;
    void poll();
    const timer = window.setInterval(() => void poll(), 15_000);
    const source = typeof EventSource === 'undefined' ? null
      : new EventSource(EVENT_STREAM_URL, { withCredentials: true });
    source?.addEventListener('open', () => {
      if (!active) return;
      setConnected(true);
      justReset = false;
      // The account's visible tenants can change while offline even if the old cursor still exists.
      if (openedOnce) {
        feed.reset();
        setConfirmed(false);
        setChecked(null);
        setEvents([]);
        void poll();
      }
      openedOnce = true;
    });
    source?.addEventListener('event', (frame) => {
      if (!active) return;
      try {
        const item: unknown = JSON.parse((frame as MessageEvent<string>).data);
        if (!isEventItem(item)) return;
        feed.frame(item);
        setEvents((rows) => eventWindow(rows, [item]));
      } catch {
        // A malformed frame cannot replace the last complete snapshot.
      }
    });
    source?.addEventListener('reset', (frame) => {
      if (!active) return;
      setConnected(false);
      justReset = true;
      setNotice((frame as MessageEvent<string>).data === 'scope'
        ? '授权范围已变化，已清空原列表。'
        : '游标已失效或事件超出续传范围，已重置列表。');
      feed.reset();
      setConfirmed(false);
      setChecked(null);
      setEvents([]);
      void poll();
    });
    if (source) source.onerror = () => {
      if (!active) return;
      setConnected(false);
      if (justReset) {
        justReset = false;
        return;
      }
      feed.reset();
      setConfirmed(false);
      setChecked(null);
      setEvents([]);
      void poll();
    };
    return () => {
      active = false;
      feed.reset();
      window.clearInterval(timer);
      source?.close();
    };
  }, [feed, poll]);
  const recent = confirmed ? events.slice(0, 20) : [];

  return (
    <section aria-label="业务事件流" className="flex h-full min-h-[220px] flex-col">
      <div className="flex items-center gap-2 border-b border-slate-100 px-3 py-2 text-[11px] text-slate-500">
        {connected ? (
          <>
            <Wifi size={12} className="text-emerald-500" />
            <span className="text-emerald-800">SSE 已连接（真实事件）</span>
          </>
        ) : (
          <>
            <WifiOff size={12} className="text-amber-800" />
            <span>SSE 未连接，使用 15s 轮询兜底</span>
          </>
        )}
        <button
          type="button"
          aria-label="刷新业务事件"
          onClick={() => void poll()}
          className="ml-auto inline-flex h-6 items-center gap-1 rounded-md border border-slate-200 px-2 text-[10px] text-slate-600 hover:border-brand-300"
        >
          <RefreshCw size={10} /> 刷新
        </button>
      </div>

      <div className="px-3 pt-2 text-[11px] leading-5 text-slate-600">
        <p>{notice}仅展示当前授权范围内最近 20 条事件。</p>
        <p>{checked && confirmed ? '最近核对 ' + checked + '（本机时间）' : '尚未核对最新快照'}</p>
      </div>
      {error && <p role="alert" className="px-3 pt-2 text-[11px] text-red-800">{error}</p>}

      {recent.length === 0 ? !error && (
        <div className="flex flex-1 items-center justify-center gap-1.5 py-8 text-[11px] text-slate-600">
          <Radio size={12} />
          {confirmed ? '暂无业务事件（下单/支付/取消后此处会出现真实事件）' : '正在核对业务事件…'}
        </div>
      ) : (
        <ul className="flex-1 divide-y divide-slate-100 overflow-y-auto">
          {recent.map((e) => {
            const meta = STATUS_META[e.status] ?? { label: e.status, cls: 'text-slate-600' };
            return (
              <li key={e.id} className="flex items-start gap-2 px-3 py-2">
                <span className="mt-1 h-1.5 w-1.5 shrink-0 rounded-full bg-brand-400" />
                <span className="min-w-0 flex-1">
                  <span className="block truncate text-[12px] text-slate-700">{e.summary}</span>
                  <span className="mt-0.5 block break-all text-[10px] text-slate-600">
                    #{e.id} · {e.tenantId} · {e.createdAt ? e.createdAt.replace('T', ' ').slice(0, 19) : '—'}
                  </span>
                </span>
                <span className={`shrink-0 text-[10px] ${meta.cls}`}>{meta.label}</span>
              </li>
            );
          })}
        </ul>
      )}
    </section>
  );
}
