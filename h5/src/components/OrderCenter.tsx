import { useCallback, useEffect, useRef, useState } from 'react';
import { ClipboardList, Loader2, PackageSearch, RefreshCw } from 'lucide-react';
import {
  cancelGuestOrder,
  listGuestOrders,
  legacyProof,
  listOrderCredentials,
  lookupGuestOrder,
  removeOrderCredential,
  recoverGuestOrder,
  saveOrderCredential,
  toApiError,
} from '../lib/http';
import type { GuestOrderListEntry, GuestOrderLookupResponse } from '../types/api';
import { ORDER_CREDENTIALS_KEY, TENANT_ID } from '../config';
import { clearIntent, clearStoreRecords, credentialKey, isIntentKey, ownsIntent, scanPendingIntents, type PurchaseIntent } from '../lib/intent';

/**
 * 订单中心（阶段 E）：本人订单查询 / 物流状态 / 取消。
 *
 * <p>隐私与安全：查询与取消都必须同时提供「订单号 + 下单时下发的查询凭证」，
 * 服务端做 PBKDF2 校验并返回脱敏信息（手机号/地址打码），仅凭订单号无法读取。
 * 凭证是本机查询和取消依据。清除后请妥善保管自己的备份。
 */
export const STATUS_LABELS: Record<string, string> = {
  STOCK_CONFIRMED: '待支付（库存已锁定）',
  PROCESSING: '已入账 / 履约中',
  CANCELLED: '已取消',
  COMPLETED: '已完成',
  PENDING_PAY: '待支付',
};

export const FULFILLMENT_LABELS: Record<string, string> = {
  PENDING: '待履约',
  PICKING: '拣货中',
  READY: '待出库',
  SHIPPED: '已发货',
  ABNORMAL: '异常',
};

export function fmtTime(ms?: number | null): string {
  if (!ms) return '—';
  const d = new Date(ms);
  return Number.isNaN(d.getTime()) ? '—' : d.toLocaleString('zh-CN', { hour12: false });
}

export default function OrderCenter() {
  const [showProof, setShowProof] = useState(false);
  const [oldRecords, setOldRecords] = useState(false);
  const [stored, setStored] = useState(listOrderCredentials);
  const [storageNotice, setStorageNotice] = useState<string | null>(null);
  const [pending, setPending] = useState<PurchaseIntent[]>([]);
  const [verified, setVerified] = useState<{ orderNo: string; queryToken: string } | null>(null);
  const revision = useRef(0);
  const listRevision = useRef(0);
  const [orderNo, setOrderNo] = useState(stored[0]?.orderNo ?? '');
  const [queryToken, setQueryToken] = useState(stored[0]?.queryToken ?? '');
  const [result, setResult] = useState<GuestOrderLookupResponse | null>(null);
  const [entries, setEntries] = useState<GuestOrderListEntry[]>([]);
  const [listBusy, setListBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  /** 批量查询本机已保存凭证对应的订单（仅返回凭证校验通过者）。 */
  const refreshList = useCallback(async () => {
    const seq = ++listRevision.current;
    const local = listOrderCredentials();
    setStored(local);
    setEntries([]);
    try {
      setOldRecords(window.localStorage.getItem(ORDER_CREDENTIALS_KEY) !== null);
      const { records, unreadable } = scanPendingIntents(window.localStorage, TENANT_ID);
      setPending(records);
      setStorageNotice(unreadable
        ? `有 ${unreadable} 条待核对记录无法读取。请检查浏览器存储，其他原订单仍可恢复。请勿重复购买。`
        : null);
    } catch {
      setOldRecords(false);
      setPending([]);
      setStorageNotice('无法读取本机待核对记录，请检查浏览器存储。请勿重复购买。');
    }
    if (local.length === 0) {
      setListBusy(false);
      return;
    }
    setListBusy(true);
    try {
      const rows = await listGuestOrders(local);
      if (seq === listRevision.current) setEntries(rows);
    } catch {
      if (seq === listRevision.current) setError('暂时无法刷新订单，请稍后再试');
    } finally {
      if (seq === listRevision.current) setListBusy(false);
    }
  }, []);

  useEffect(() => {
    if (!showProof) return;
    const hide = () => setShowProof(false);
    const timeout = window.setTimeout(hide, 15000);
    window.addEventListener('blur', hide);
    document.addEventListener('visibilitychange', hide);
    return () => {
      window.clearTimeout(timeout);
      window.removeEventListener('blur', hide);
      document.removeEventListener('visibilitychange', hide);
    };
  }, [showProof]);

  const clearDetail = useCallback(() => {
    setShowProof(false);
    revision.current += 1;
    setBusy(false);
    setVerified(null);
    setResult(null);
    setError(null);
  }, []);

  // Invalidate both request sequences on unmount, including a newer manual refresh.
  const invalidateRequests = useCallback(() => {
    revision.current += 1;
    listRevision.current += 1;
  }, []);

  useEffect(() => {
    const refresh = (event: Event) => {
      if (event.type === 'storage') {
        const key = (event as StorageEvent).key;
        if (key !== null && key !== ORDER_CREDENTIALS_KEY && key !== credentialKey(ORDER_CREDENTIALS_KEY, TENANT_ID) && !isIntentKey(key, TENANT_ID)) return;
      }
      clearDetail();
      setOrderNo('');
      setQueryToken('');
      void refreshList();
    };
    void refreshList();
    window.addEventListener('storage', refresh);
    window.addEventListener('orders:changed', refresh);
    return () => {
      invalidateRequests();
      window.removeEventListener('storage', refresh);
      window.removeEventListener('orders:changed', refresh);
    };
  }, [clearDetail, refreshList, invalidateRequests]);

  const run = async (
    fn: () => Promise<GuestOrderLookupResponse>, proof: string, expected?: string, recovering?: PurchaseIntent, legacy = false,
  ) => {
    const seq = ++revision.current;
    setShowProof(false);
    setBusy(true);
    setError(null);
    setVerified(null);
    setResult(null);
    try {
      const order = await fn();
      if (seq !== revision.current) return;
      if (!order.orderNo || (expected && expected !== order.orderNo)) throw new Error('订单号核对失败');
      if (legacy) {
        if (legacyProof(order.orderNo) !== proof) {
          setError('旧版记录已变化，请重新核对。');
          return;
        }
        if (!saveOrderCredential(order.orderNo, proof) || !removeOrderCredential(order.orderNo, true)) {
          setError('已查到订单，旧记录尚未完成转存，请妥善保存凭证。');
        }
      }
      if (recovering) {
        try {
          if (!ownsIntent(window.localStorage, TENANT_ID, recovering)) {
            setError('本机记录已变更，请重新核对。');
            void refreshList();
            return;
          }
          if (!saveOrderCredential(order.orderNo, proof)) throw new Error('storage');
          try {
            clearIntent(window.localStorage, TENANT_ID, recovering);
          } catch {
            setError('订单凭证已保存，待核对记录未清除。请检查浏览器存储后再次恢复，勿重复购买。');
          }
        } catch {
          setError('已查到订单，但本机恢复记录尚未完成转存，请保留凭证。');
        }
      }
      setOrderNo(order.orderNo);
      setQueryToken(proof);
      setResult(order);
      setVerified({ orderNo: order.orderNo, queryToken: proof });
      void refreshList();
    } catch (err) {
      if (seq !== revision.current) return;
      const failure = toApiError(err);
      if (recovering && (failure.httpStatus === 0 || failure.httpStatus >= 500)) {
        setError('暂时无法恢复订单。请检查网络后重试，原记录已保留，勿重复购买。');
      } else {
        setError(failure.message);
      }
    } finally {
      if (seq === revision.current) setBusy(false);
    }
  };

  const resetLocal = (legacy: boolean) => {
    const message = legacy
      ? '清除所有店铺尚未转存的旧版记录？请先核对历史订单并备份凭证。'
      : '清除此店的查单凭证和待确认记录？此操作不会取消订单。若有提交中断，请先恢复并备份凭证，避免重复购买。';
    if (busy || !window.confirm(message)) return;
    clearDetail();
    setOrderNo('');
    setQueryToken('');
    setPending([]);
    setStored([]);
    setEntries([]);
    try {
      if (legacy) {
        window.localStorage.removeItem(ORDER_CREDENTIALS_KEY);
        if (window.localStorage.getItem(ORDER_CREDENTIALS_KEY) !== null) throw new Error('storage');
      } else {
        clearStoreRecords(window.localStorage, ORDER_CREDENTIALS_KEY, TENANT_ID);
      }
    } catch {
      setError('无法确认记录已清除，请检查浏览器存储设置。');
    }
    void refreshList();
  };

  const recoverOld = () => {
    const number = orderNo.trim();
    const proof = legacyProof(number);
    if (!proof) {
      setError('本机未找到对应的旧版凭证，请核对订单号。');
      return;
    }
    void run(() => lookupGuestOrder({ orderNo: number, queryToken: proof }), proof, number, undefined, true);
  };

  const onLookup = () =>
    run(() => lookupGuestOrder({ orderNo: orderNo.trim(), queryToken: queryToken.trim() }),
      queryToken.trim(), orderNo.trim());

  const recover = (intent: PurchaseIntent) => run(
    () => recoverGuestOrder(intent), intent.recoveryToken, undefined, intent,
  );

  const cancellable = result?.status === 'STOCK_CONFIRMED' && verified?.orderNo === result.orderNo
    && verified.orderNo === orderNo.trim() && verified.queryToken === queryToken.trim();

  const onCancel = () => {
    if (!cancellable || !verified || busy) return;
    if (!window.confirm(`确认取消订单 ${verified.orderNo}？成功取消后库存会自动回补。`)) return;
    void run(() => cancelGuestOrder({ ...verified, reason: '用户在本页取消' }),
      verified.queryToken, verified.orderNo);
  };

  return (
    <section id="order-center" tabIndex={-1} className="px-4 pt-6" aria-label="订单中心">
      <div className="flex items-center gap-2">
        <ClipboardList size={16} className="text-green-600" />
        <h2 className="text-[15px] font-bold text-slate-800">订单中心</h2>
        <span className="text-[11px] text-slate-400">订单号 + 查询凭证</span>
      </div>

      <div className="mt-3 rounded-2xl border border-slate-200 bg-white p-3">
        <div className="mb-3 text-xs leading-5 text-slate-600">
          <p>共用设备上请先备份查询凭证。清除记录不会取消订单。</p>
          <button type="button" disabled={busy} onClick={() => resetLocal(false)}
            className="mt-1 rounded-lg border px-3 py-2">清除此店全部本机记录</button>
          {oldRecords && (
            <details className="mt-2">
              <summary>本机有旧版记录</summary>
              <p>请在下方输入原订单号。核对成功后，该单凭证会转存到本店。</p>
              <button type="button" disabled={busy || !orderNo.trim()} onClick={recoverOld}
                className="my-1 rounded-lg border px-3 py-2 disabled:opacity-50">核对并转存旧订单</button>
              <button type="button" disabled={busy} onClick={() => resetLocal(true)}
                className="block rounded-lg border px-3 py-2 text-red-700">清除所有店铺旧版记录</button>
            </details>
          )}
        </div>
        {storageNotice && (
          <div role="alert" className="mb-2 rounded-xl bg-amber-50 p-3 text-xs leading-5 text-amber-900">
            <p>{storageNotice}</p>
            <button type="button" disabled={busy || listBusy} onClick={() => void refreshList()}
              className="mt-2 rounded-lg border bg-white px-3 py-2">重新读取本机记录</button>
          </div>
        )}
      {pending.map((intent) => (
        <div key={intent.idempotencyKey} className="mb-2 rounded-xl bg-amber-50 p-3 text-xs text-amber-900">
          <p>商品 #{intent.skuId} 的下单结果待核对。查询不会新建订单。暂未查到时，请稍后再查或使用相同信息重试。</p>
          <button type="button" disabled={busy} onClick={() => void recover(intent)}
            className="mt-2 rounded-lg bg-white px-3 py-2 font-semibold">恢复原订单</button>
        </div>
      ))}
      {(entries.length > 0 || stored.length > 0) && (
          <div className="mb-3">
            <div className="mb-1.5 flex items-center gap-2">
              <span className="text-[11px] font-medium text-slate-600">我的订单（本机记录）</span>
              <button
                type="button"
                onClick={() => void refreshList()}
                disabled={listBusy}
                className="ml-auto inline-flex h-6 items-center gap-1 rounded-md border border-slate-200 px-2 text-[10px] text-slate-600 disabled:opacity-50"
              >
                {listBusy ? <Loader2 size={10} className="animate-spin" /> : <RefreshCw size={10} />}
                刷新
              </button>
            </div>
            <ul className="space-y-1">
              {(entries.length > 0 ? entries : stored.map((c) => ({
                orderNo: c.orderNo,
                valid: true,
                order: null,
                error: null,
              }))).map((entry) => (
                <li key={entry.orderNo}>
                  <button
                    type="button"
                    disabled={busy}
                    onClick={() => {
                      clearDetail();
                      const local = stored.find((c) => c.orderNo === entry.orderNo);
                      setOrderNo(entry.orderNo);
                      setQueryToken(local?.queryToken ?? '');
                      if (local && entry.valid && entry.order?.orderNo === local.orderNo) {
                        setVerified(local);
                        setResult(entry.order);
                      }
                      setError(null);
                    }}
                    className={`flex w-full items-center gap-2 rounded-lg border px-2 py-1.5 text-left transition ${
                      orderNo === entry.orderNo
                        ? 'border-green-300 bg-green-50'
                        : 'border-slate-200 bg-white'
                    }`}
                  >
                    <span className="min-w-0 flex-1 truncate text-[11px] text-slate-700">
                      {entry.orderNo}
                    </span>
                    <span className="shrink-0 text-[10px] text-slate-500">
                      {entry.valid
                        ? STATUS_LABELS[entry.order?.status ?? ''] ?? entry.order?.status ?? '—'
                        : (entry.error ?? '凭证无效')}
                    </span>
                  </button>
                </li>
              ))}
            </ul>
          </div>
        )}

        <label className="block">
          <span className="mb-1 block text-[11px] text-slate-500">订单号</span>
          <input
            value={orderNo}
              disabled={busy}
              onChange={(e) => { clearDetail(); setOrderNo(e.target.value); }}
            placeholder="如 ORD20260912..."
            className="h-9 w-full rounded-xl border border-slate-200 px-3 text-[12px] outline-none focus:border-green-400"
          />
        </label>
        <label className="mt-2 block">
          <span className="mb-1 block text-[11px] text-slate-500">
            查询凭证（请妥善保管，勿转发）
          </span>
          <input
            type={showProof ? "text" : "password"}
            autoComplete="off"
            spellCheck={false}
            value={queryToken}
              disabled={busy}
              onChange={(e) => { clearDetail(); setQueryToken(e.target.value); }}
              placeholder="本机记录可自动填入凭证"
            className="h-9 w-full rounded-xl border border-slate-200 px-3 text-[12px] outline-none focus:border-green-400"
          />
        </label>

        <button
          type="button"
          disabled={busy || !orderNo.trim() || !queryToken.trim()}
          onClick={onLookup}
          className="mt-3 flex h-9 w-full items-center justify-center gap-1.5 rounded-xl bg-green-600 text-[13px] font-semibold text-white disabled:opacity-50"
        >
          {busy ? <Loader2 size={14} className="animate-spin" /> : <PackageSearch size={14} />}
          {busy ? '查询中…' : '查询我的订单'}
        </button>

        {verified && queryToken && (
          <div className="mt-2 text-[11px] leading-5 text-slate-600">
            <button type="button" aria-pressed={showProof} disabled={busy}
              onClick={() => setShowProof((visible) => !visible)}
              className="rounded-lg border px-3 py-2 font-medium">
              {showProof ? '立即隐藏凭证' : '查看凭证 15 秒'}
            </button>
            <p>请在私密环境自行记录订单号和凭证。凭证可取消未入账订单，勿截图或转发。</p>
          </div>
        )}
        {error && (
          <p className="mt-2 rounded-lg bg-red-50 px-2.5 py-2 text-[11px] text-red-600">{error}</p>
        )}

        {result && (
          <div className="mt-3 rounded-xl border border-dashed border-green-200 bg-green-50/40 p-3">
            <p className="text-[12px] font-semibold text-slate-800">{result.orderNo}</p>
            <p className="mt-1 text-[12px] text-slate-700">
              状态：{STATUS_LABELS[result.status ?? ''] ?? result.status ?? '—'}
              {result.fulfillmentStatus
                ? ` · ${FULFILLMENT_LABELS[result.fulfillmentStatus] ?? result.fulfillmentStatus}`
                : ''}
            </p>
            <p className="mt-1 text-[11px] text-slate-500">
              金额 ¥{Number(result.totalAmount).toFixed(2)} · 收货人 {result.recipientNameMasked}{' '}
              {result.recipientPhoneMasked} · {result.addressMasked}
            </p>
            {result.carrier || result.trackingNo ? (
              <p className="mt-1 text-[11px] text-slate-600">
                物流：{result.carrier ?? '—'} {result.trackingNo ?? ''}（发货{' '}
                {fmtTime(result.shippedAt)}）
              </p>
            ) : null}
            {result.cancelReason ? (
              <p className="mt-1 text-[11px] text-red-500">取消原因：{result.cancelReason}</p>
            ) : null}

            {cancellable && (
              <button
                type="button"
                disabled={busy}
                onClick={onCancel}
                className="mt-2 inline-flex h-8 items-center gap-1 rounded-lg border border-red-200 bg-white px-2.5 text-[11px] font-medium text-red-600 disabled:opacity-50"
              >
                取消订单
              </button>
            )}
            <button
              type="button"
              onClick={() => {
                if (!removeOrderCredential(result.orderNo)) {
                  setError('本机记录清除失败，请检查浏览器存储设置。');
                  return;
                }
                clearDetail();
                void refreshList();
                setOrderNo('');
                setQueryToken('');
              }}
              className="mt-2 ml-2 inline-flex h-8 items-center rounded-lg border border-slate-200 bg-white px-2.5 text-[11px] text-slate-500"
            >
              清除本机记录
            </button>
          </div>
        )}
      </div>
    </section>
  );
}
